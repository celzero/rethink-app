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
import inet.ipaddr.IPAddressString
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

    internal fun isAllowedLanPeer(clientIp: String): Boolean {
        val cleaned = clientIp.trim().removeSurrounding("[", "]").substringBefore('%').trim()
        if (cleaned.isEmpty()) return false
        val parsed = runCatching { IPAddressString(cleaned).address }.getOrNull() ?: return false
        if (parsed.isMultiple || parsed.networkPrefixLength != null) return false

        val rawBytes = parsed.bytes ?: return false
        val bytes = if (
            rawBytes.size == 16 &&
            (0 until 10).all { rawBytes[it] == 0.toByte() } &&
            rawBytes[10] == 0xff.toByte() &&
            rawBytes[11] == 0xff.toByte()
        ) {
            rawBytes.copyOfRange(12, 16)
        } else {
            rawBytes
        }

        return when (bytes.size) {
            4 -> {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                b0 == 127 || // 127.0.0.0/8 loopback
                    b0 == 10 || // 10.0.0.0/8 RFC1918
                    (b0 == 172 && b1 in 16..31) || // 172.16.0.0/12 RFC1918
                    (b0 == 192 && b1 == 168) || // 192.168.0.0/16 RFC1918
                    (b0 == 169 && b1 == 254) // 169.254.0.0/16 link-local
            }
            16 -> {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val isLoopback = (0 until 15).all { bytes[it] == 0.toByte() } && b0 == 0 &&
                    (bytes[15].toInt() and 0xFF) == 1
                val isUla = (b0 and 0xFE) == 0xFC // fc00::/7
                val isLinkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80 // fe80::/10
                isLoopback || isUla || isLinkLocal
            }
            else -> false
        }
    }

    private fun recordSvcRouteLog(
        connId: String,
        sid: String,
        serviceType: String,
        pid: String,
        network: String,
        protocol: Int,
        clientIp: String,
        clientPort: Int,
        targetHost: String,
        targetPort: Int,
        isBlocked: Boolean,
        message: String,
        isCompleted: Boolean,
    ) {
        if (!isLoggingEnabled()) return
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
            isBlocked = isBlocked,
            timeStamp = System.currentTimeMillis(),
            downloadBytes = 0L,
            uploadBytes = 0L,
            durationMs = 0L,
            message = message,
            isCompleted = isCompleted,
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

        if (!isAllowedLanPeer(clientIp)) {
            Logger.w(
                LOG_TAG_VPN,
                "$TAG svcRoute blocked non-LAN peer: cid=$connId, sid=$sid, sip=$sipport, dip=$dipport"
            )
            recordSvcRouteLog(
                connId = connId,
                sid = sid,
                serviceType = serviceType,
                pid = pid,
                network = network,
                protocol = protocol,
                clientIp = clientIp,
                clientPort = clientPort,
                targetHost = targetHost,
                targetPort = targetPort,
                isBlocked = true,
                message = "non-LAN peer blocked",
                isCompleted = true,
            )
            return Tab().apply {
                this.cid = connId
                this.block = true
            }
        }

        if (DEBUG) {
            Logger.d(
                LOG_TAG_VPN,
                "$TAG svcRoute: cid=$connId, sid=$sid, pid=$pid, nw=$network, $sipport -> $dipport",
            )
        }

        recordSvcRouteLog(
            connId = connId,
            sid = sid,
            serviceType = serviceType,
            pid = pid,
            network = network,
            protocol = protocol,
            clientIp = clientIp,
            clientPort = clientPort,
            targetHost = targetHost,
            targetPort = targetPort,
            isBlocked = false,
            message = "",
            isCompleted = false,
        )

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
