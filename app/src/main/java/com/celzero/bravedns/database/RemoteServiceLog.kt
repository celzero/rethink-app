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
package com.celzero.bravedns.database

import android.content.Context
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.celzero.bravedns.R
import com.celzero.bravedns.util.Constants.Companion.INIT_TIME_MS
import com.celzero.bravedns.util.Constants.Companion.TIME_FORMAT_5
import com.celzero.bravedns.util.Protocol
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities
import java.util.Locale

@Entity(
    tableName = "RemoteServiceLog",
    indices = [
        Index(value = ["connId"], unique = false),
        Index(value = ["serviceId"], unique = false),
        Index(value = ["timeStamp"], orders = [Index.Order.DESC], unique = false)
    ]
)
data class RemoteServiceLog(
    @PrimaryKey(autoGenerate = true) var id: Int = 0,
    var connId: String = "",
    var serviceId: String = "",
    var serviceType: String = "",
    var proxyId: String = "",
    var network: String = "",
    var protocol: Int = 0,
    var clientIp: String = "",
    var clientPort: Int = 0,
    var targetHost: String = "",
    var targetPort: Int = 0,
    var isBlocked: Boolean = false,
    var timeStamp: Long = INIT_TIME_MS,
    var downloadBytes: Long = 0L,
    var uploadBytes: Long = 0L,
    var durationMs: Long = 0L,
    var message: String = "",
    var isCompleted: Boolean = false
)

object RemoteServiceLogFormatter {
    fun serviceLabel(context: Context, log: RemoteServiceLog): String {
        val raw = (log.serviceType.ifEmpty { log.serviceId }).lowercase(Locale.ROOT)
        return when {
            raw.contains("socks") -> context.getString(R.string.lbl_socks5)
            raw.contains("http") -> context.getString(R.string.lbl_http)
            raw.isNotEmpty() -> raw.uppercase(Locale.ROOT)
            else -> "SVC"
        }
    }

    fun protocolLabel(log: RemoteServiceLog): String {
        return if (log.protocol != 0 && log.protocol != Protocol.OTHER.protocolType) {
            Protocol.getProtocolName(log.protocol).name
        } else {
            log.network.uppercase(Locale.ROOT).ifEmpty { "-" }
        }
    }

    fun endpoint(host: String, port: Int): String {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return ""
        if (port <= 0) return trimmed
        val formattedHost = if (trimmed.contains(':') && !trimmed.startsWith("[")) {
            "[$trimmed]"
        } else {
            trimmed
        }
        return "$formattedHost:$port"
    }

    fun statusLabel(context: Context, log: RemoteServiceLog): String {
        return when {
            log.isBlocked -> context.getString(R.string.lbl_blocked)
            !log.isCompleted -> context.getString(R.string.dns_connected)
            else -> context.getString(R.string.rpn_remote_service_logs_status_closed)
        }
    }

    fun duration(context: Context, durationMs: Long): String {
        if (durationMs <= 0L) return ""
        return if (durationMs < 1_000L) {
            context.getString(R.string.ping_total_latency, durationMs)
        } else {
            UIUtils.getDurationInHumanReadableFormat(context, (durationMs / 1_000L).toInt())
        }
    }

    fun summary(context: Context, log: RemoteServiceLog): String {
        return buildList {
            if (log.downloadBytes > 0L || log.uploadBytes > 0L || log.isCompleted) {
                val rx = Utilities.humanReadableByteCount(log.downloadBytes, si = true)
                val tx = Utilities.humanReadableByteCount(log.uploadBytes, si = true)
                add("↓ $rx  ↑ $tx")
            }
            val dur = duration(context, log.durationMs)
            if (dur.isNotEmpty()) {
                add(dur)
            }
        }.joinToString(" · ")
    }

    fun detailText(context: Context, log: RemoteServiceLog): String {
        val client = endpoint(log.clientIp, log.clientPort).ifEmpty { "-" }
        val target = endpoint(log.targetHost, log.targetPort).ifEmpty { "-" }
        val rx = Utilities.humanReadableByteCount(log.downloadBytes, si = true)
        val tx = Utilities.humanReadableByteCount(log.uploadBytes, si = true)
        val dur = duration(context, log.durationMs).ifEmpty { "${log.durationMs} ms" }
        val time = Utilities.convertLongToTime(log.timeStamp, TIME_FORMAT_5)
        return buildString {
            appendLine("CID: ${log.connId}")
            appendLine("Service: ${serviceLabel(context, log)} (${log.serviceId.ifEmpty { "-" }})")
            appendLine("Proxy: ${log.proxyId.ifEmpty { "-" }}")
            appendLine("Protocol: ${protocolLabel(log)} (${log.network.ifEmpty { "-" }})")
            appendLine("Client: $client")
            appendLine("Target: $target")
            appendLine("Status: ${statusLabel(context, log)}")
            appendLine("Traffic: ↓ $rx  ↑ $tx")
            appendLine("Duration: $dur (${log.durationMs} ms)")
            appendLine("Time: $time")
            if (log.message.isNotEmpty()) {
                append("Message: ${log.message}")
            }
        }.trimEnd()
    }
}
