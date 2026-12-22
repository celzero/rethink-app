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
import inet.ipaddr.IPAddress
import inet.ipaddr.IPAddressString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

object RemoteServiceFlowManager : KoinComponent {
    private const val TAG = "RemoteServiceFlowManager"
    private const val ORPHANED_SESSION_MSG = "session ended"
    private const val LOG_CHANNEL_CAPACITY = 2048

    private val svcConnCounter = AtomicLong(0L)
    @Volatile
    private var activeLanPrefixes: Set<IPAddress> = emptySet()

    private sealed interface LogEvent {
        data class RouteInsert(val entry: RemoteServiceLog) : LogEvent
        data class CompleteUpdate(
            val connId: String,
            val serviceId: String,
            val serviceType: String,
            val proxyId: String,
            val downloadBytes: Long,
            val uploadBytes: Long,
            val durationMs: Long,
            val message: String,
            val allowFallbackInsert: Boolean,
        ) : LogEvent
        data object MarkOrphaned : LogEvent
        data class Flush(val ack: CompletableDeferred<Unit>) : LogEvent
    }

    // Single-threaded looper + bounded channel ensures FIFO ordering and bounds RAM under floods.
    private val logLooper = Daemons.make("svcl")
    private val logScope = CoroutineScope(SupervisorJob() + logLooper)
    private val logChannel = Channel<LogEvent>(
        capacity = LOG_CHANNEL_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    ).also { ch ->
        logScope.launch(CoroutineName("svcLogDrainer")) {
            for (event in ch) {
                processLogEvent(event)
            }
        }
    }

    private suspend fun processLogEvent(event: LogEvent) {
        if (event is LogEvent.Flush) {
            event.ack.complete(Unit)
            return
        }
        val repo = koinGetOrNull<RemoteServiceLogRepository>() ?: return
        try {
            when (event) {
                is LogEvent.RouteInsert -> repo.insert(event.entry)
                is LogEvent.CompleteUpdate -> {
                    val updated = repo.updateSummary(
                        connId = event.connId,
                        serviceId = event.serviceId,
                        serviceType = event.serviceType,
                        proxyId = event.proxyId,
                        downloadBytes = event.downloadBytes,
                        uploadBytes = event.uploadBytes,
                        durationMs = event.durationMs,
                        message = event.message,
                    )
                    if (updated == 0 && event.allowFallbackInsert) {
                        val existing = repo.getByConnId(event.connId)
                        if (existing == null || !existing.isBlocked) {
                            Logger.w(
                                LOG_TAG_VPN,
                                "$TAG onSvcComplete: no existing active row for cid=${event.connId}; inserting summary fallback",
                            )
                            repo.insert(
                                RemoteServiceLog(
                                    connId = event.connId,
                                    serviceId = event.serviceId,
                                    serviceType = event.serviceType,
                                    proxyId = event.proxyId,
                                    isBlocked = false,
                                    timeStamp = System.currentTimeMillis(),
                                    downloadBytes = event.downloadBytes,
                                    uploadBytes = event.uploadBytes,
                                    durationMs = event.durationMs,
                                    message = event.message,
                                    isCompleted = true,
                                ),
                            )
                        }
                    }
                }
                is LogEvent.MarkOrphaned -> {
                    val updated = repo.markOrphanedActiveClosed(ORPHANED_SESSION_MSG)
                    if (updated > 0) {
                        Logger.i(LOG_TAG_VPN, "$TAG marked $updated orphaned active remote service rows closed")
                    }
                }
                is LogEvent.Flush -> Unit
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "$TAG err processing remote service log event: ${e.message}", e)
        }
    }

    private inline fun <reified T : Any> koinGetOrNull(): T? =
        runCatching { getKoin().get<T>() }.getOrNull()

    internal suspend fun awaitIdleForTest() {
        val ack = CompletableDeferred<Unit>()
        logChannel.send(LogEvent.Flush(ack))
        ack.await()
        withContext(logLooper) {}
    }

    internal fun setActiveLanPrefixes(prefixes: Collection<Pair<InetAddress, Int>>) {
        activeLanPrefixes = prefixes.mapNotNull { (addr, prefixLen) ->
            if (prefixLen <= 0) return@mapNotNull null
            val bytes = addr.address
            val maxPrefix = bytes.size * 8
            if (prefixLen > maxPrefix) return@mapNotNull null
            runCatching {
                val hostAddr = addr.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                val parsed = IPAddressString("$hostAddr/$prefixLen").address
                parsed?.toPrefixBlock()
            }.getOrNull()
        }.toSet()
    }

    private fun isLoggingEnabled(): Boolean =
        koinGetOrNull<PersistentState>()?.logsEnabled ?: false

    fun markOrphanedActiveClosed() {
        logChannel.trySend(LogEvent.MarkOrphaned)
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

        val matchesStaticRange = when (bytes.size) {
            4 -> {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                b0 == 127 || // 127.0.0.0/8 loopback
                    b0 == 10 || // 10.0.0.0/8 RFC1918
                    (b0 == 100 && b1 in 64..127) || // 100.64.0.0/10 CGNAT
                    (b0 == 172 && b1 in 16..31) || // 172.16.0.0/12 RFC1918
                    (b0 == 192 && b1 == 168) || // 192.168.0.0/16 RFC1918
                    (b0 == 169 && b1 == 254) // 169.254.0.0/16 link-local
            }
            16 -> {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val isLoopback = (0 until 15).all { bytes[it] == 0.toByte() } &&
                    (bytes[15].toInt() and 0xFF) == 1
                val isUla = (b0 and 0xFE) == 0xFC // fc00::/7
                val isLinkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80 // fe80::/10
                isLoopback || isUla || isLinkLocal
            }
            else -> false
        }
        if (matchesStaticRange) return true

        val onLinkPrefixes = activeLanPrefixes
        if (onLinkPrefixes.isEmpty()) return false
        val normalizedParsed = if (bytes.size == 4 && parsed.isIPv6 && parsed.isIPv4Convertible) {
            parsed.toIPv4()
        } else {
            parsed
        }
        return onLinkPrefixes.any { prefix -> prefix.contains(normalizedParsed) }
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
        logChannel.trySend(LogEvent.RouteInsert(entry))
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

        val allowFallback = isLoggingEnabled()
        val resolvedType = resolveServiceType(type.ifEmpty { sid })
        logChannel.trySend(
            LogEvent.CompleteUpdate(
                connId = connId,
                serviceId = sid,
                serviceType = resolvedType,
                proxyId = pid,
                downloadBytes = rx,
                uploadBytes = tx,
                durationMs = durationMs,
                message = msg,
                allowFallbackInsert = allowFallback,
            )
        )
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
