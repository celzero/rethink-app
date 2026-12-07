/*
 * Copyright 2026 RethinkDNS and its authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.celzero.bravedns.service

import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.database.RemoteServiceLog
import com.celzero.bravedns.database.RemoteServiceLogRepository
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.util.Daemons
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.Protocol
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.ServerSummary
import com.celzero.firestack.backend.Tab
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

object RemoteServiceFlowManager : KoinComponent {
    private const val TAG = "RemoteServiceFlowManager"
    private const val ORPHANED_SESSION_MSG = "session ended"

    private val svcConnCounter = AtomicLong(0L)

    // Single-threaded looper ensures svcRoute commits before onSvcComplete.
    private val logLooper = Daemons.make("svcl")
    private val logScope = CoroutineScope(SupervisorJob() + logLooper)

    private inline fun <reified T : Any> koinGetOrNull(): T? =
        runCatching { getKoin().get<T>() }.getOrNull()

    internal suspend fun awaitIdleForTest() {
        withContext(logLooper) {}
    }

    private fun isLoggingEnabled(): Boolean =
        koinGetOrNull<PersistentState>()?.logsEnabled ?: false

    fun markOrphanedActiveClosed() {
        logScope.launch(CoroutineName("svcMarkOrphaned")) {
            val repo = koinGetOrNull<RemoteServiceLogRepository>() ?: return@launch
            try {
                val updated = repo.markOrphanedActiveClosed(ORPHANED_SESSION_MSG)
                if (updated > 0) {
                    Logger.i(LOG_TAG_VPN, "$TAG marked $updated orphaned active remote service rows closed")
                }
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "$TAG err marking orphaned active rows closed: ${e.message}", e)
            }
        }
    }

    fun handleSvcRoute(
        sid: String,
        pid: String,
        cid: String,
        network: String,
        sipport: String,
        dipport: String,
    ): Tab {
        val connId = cid.ifEmpty { "svc-${svcConnCounter.incrementAndGet()}" }
        val (clientIp, clientPort) = TunFlowManager.parseIpAndPort(sipport)
        val (targetHost, targetPort) = TunFlowManager.parseIpAndPort(dipport)
        val protocol = parseNetworkProtocol(network)
        val serviceType = resolveServiceType(sid)

        if (DEBUG) {
            Logger.d(
                LOG_TAG_VPN,
                "$TAG svcRoute: cid=$connId, sid=$sid, pid=$pid, nw=$network, $sipport -> $dipport",
            )
        }

        if (isLoggingEnabled()) {
            val entry = RemoteServiceLog(
                connId = connId,
                serviceId = sid,
                serviceType = serviceType,
                proxyId = pid,
                network = network.lowercase(Locale.ROOT),
                protocol = protocol,
                clientIp = clientIp,
                clientPort = clientPort,
                targetHost = targetHost,
                targetPort = targetPort,
                isBlocked = false,
                timeStamp = System.currentTimeMillis(),
                downloadBytes = 0L,
                uploadBytes = 0L,
                durationMs = 0L,
                message = "",
                isCompleted = false,
            )
            logScope.launch(CoroutineName("svcRouteInsert")) {
                val repo = koinGetOrNull<RemoteServiceLogRepository>() ?: return@launch
                try {
                    repo.insert(entry)
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_VPN, "$TAG err persisting svcRoute(cid=$connId): ${e.message}", e)
                }
            }
        }

        return Tab().apply {
            this.cid = connId
            this.block = false
        }
    }

    fun handleSvcComplete(summary: ServerSummary?) {
        if (summary == null) {
            Logger.i(LOG_TAG_VPN, "$TAG onSvcComplete: received null summary")
            return
        }

        val connId = summary.cid.orEmpty()
        if (connId.isEmpty()) {
            Logger.e(LOG_TAG_VPN, "$TAG onSvcComplete: empty cid in summary: $summary")
            return
        }

        val sid = summary.sid.orEmpty()
        val type = summary.type.orEmpty()
        val pid = summary.pid.orEmpty()
        val rx = summary.rx
        val tx = summary.tx
        val durationMs = summary.duration
        val msg = summary.msg.orEmpty()

        if (DEBUG) {
            Logger.d(
                LOG_TAG_VPN,
                "$TAG onSvcComplete: cid=$connId, sid=$sid, pid=$pid, type=$type, rx=$rx, tx=$tx, dur=${durationMs}ms, msg=$msg",
            )
        }

        if (!isLoggingEnabled()) return

        logScope.launch(CoroutineName("svcCompleteUpdate")) {
            val repo = koinGetOrNull<RemoteServiceLogRepository>() ?: return@launch
            try {
                val resolvedType = resolveServiceType(type.ifEmpty { sid })
                val updated = repo.updateSummary(
                    connId = connId,
                    serviceId = sid,
                    serviceType = resolvedType,
                    proxyId = pid,
                    downloadBytes = rx,
                    uploadBytes = tx,
                    durationMs = durationMs,
                    message = msg,
                )
                if (updated == 0) {
                    Logger.w(
                        LOG_TAG_VPN,
                        "$TAG onSvcComplete: no existing active row for cid=$connId; inserting summary fallback",
                    )
                    repo.insert(
                        RemoteServiceLog(
                            connId = connId,
                            serviceId = sid,
                            serviceType = resolvedType,
                            proxyId = pid,
                            isBlocked = false,
                            timeStamp = System.currentTimeMillis(),
                            downloadBytes = rx,
                            uploadBytes = tx,
                            durationMs = durationMs,
                            message = msg,
                            isCompleted = true,
                        ),
                    )
                }
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "$TAG err persisting onSvcComplete(cid=$connId): ${e.message}", e)
            }
        }
    }

    internal fun parseNetworkProtocol(network: String?): Int {
        val normalized = network.orEmpty().trim().lowercase(Locale.ROOT)
        return when {
            normalized.startsWith("tcp") -> Protocol.TCP.protocolType
            normalized.startsWith("udp") -> Protocol.UDP.protocolType
            normalized.startsWith("icmpv6") -> Protocol.ICMPV6.protocolType
            normalized.startsWith("icmp") -> Protocol.ICMP.protocolType
            else -> Protocol.OTHER.protocolType
        }
    }

    internal fun resolveServiceType(sid: String?): String {
        val raw = sid.orEmpty().trim()
        val normalized = raw.lowercase(Locale.ROOT)
        return when {
            GoVpnAdapter.RemoteServiceType.SOCKS5.matches(raw) || normalized.contains("socks") ->
                Backend.SVCSOCKS5
            GoVpnAdapter.RemoteServiceType.HTTP.matches(raw) || normalized.contains("http") ->
                Backend.SVCHTTP
            else -> raw
        }
    }
}
