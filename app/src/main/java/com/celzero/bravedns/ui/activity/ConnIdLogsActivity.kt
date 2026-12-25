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
package com.celzero.bravedns.ui.activity

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.R
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.ConsoleLog
import com.celzero.bravedns.database.ConsoleLogRepository
import com.celzero.bravedns.database.DnsLog
import com.celzero.bravedns.database.DnsLogRepository
import com.celzero.bravedns.database.RethinkLogRepository
import com.celzero.bravedns.scheduler.BugReportZipper
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.ui.compose.RethinkTheme
import com.celzero.bravedns.ui.compose.trafficlogs.ConsoleLogRow
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Protocol
import com.celzero.bravedns.util.SnackbarHelper.capitalizeWords
import com.celzero.bravedns.util.SupportDiagnostics
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import com.celzero.bravedns.util.disableFrostTemporarily
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import com.celzero.bravedns.util.restoreFrost
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

// shows all log lines mentioning a single conn-id: db rows plus live go-side trace logs
class ConnIdLogsActivity : BaseActivity() {

    private val persistentState by inject<PersistentState>()
    private val consoleLogRepository by inject<ConsoleLogRepository>()
    private val connectionTrackerRepository by inject<ConnectionTrackerRepository>()
    private val rethinkLogRepository by inject<RethinkLogRepository>()
    private val dnsLogRepository by inject<DnsLogRepository>()

    private var logs by mutableStateOf<List<ConsoleLog>?>(null)
    private var connId: String = ""
    private var loadedGoLines: List<String> = emptyList()
    private var loadedDbLogs: List<ConsoleLog> = emptyList()
    private var isExportInProgress by mutableStateOf(false)

    companion object {
        const val EXTRA_CONN_ID = "conn_id"
        private const val MAX_LOG_ROWS = 10_000
        private const val CONN_LOGS_EXPORT_DIR = "conn_logs"
        private const val MAX_CID_FILENAME_LEN = 40
        private const val TRUNCATION_MARKER = "\n... [truncated]\n"

        // row id of the live-trace divider; negative so it can never
        // collide with auto-generated console-log row ids
        private const val LIVE_TRACE_DIVIDER_ID = Int.MIN_VALUE

        internal fun buildEmailSubject(prefix: String, cid: String, tag: String): String {
            return "${prefix.trim()} $cid [$tag]"
        }

        internal fun buildExportFileName(
            cid: String,
            timestampMs: Long = System.currentTimeMillis(),
        ): String {
            val safeCid = cid
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .replace(Regex("_+"), "_")
                .trim('_', '.')
                .take(MAX_CID_FILENAME_LEN)
                .trim('_', '.')
                .ifEmpty { "unknown" }
            val ts = utcFormat("yyyyMMdd_HHmmss").format(Date(timestampMs))
            return "rethink_conn_${safeCid}_$ts.txt"
        }

        internal fun formatConnMetadata(
            source: String,
            cid: String,
            appName: String,
            domain: String,
            ip: String,
            port: Int,
            protocol: Int,
            blocked: Boolean,
            rule: String,
            proxy: String,
        ): String = buildString {
            appendLine("source: $source")
            appendLine("cid: $cid")
            if (appName.isNotBlank()) appendLine("app: $appName")
            if (domain.isNotBlank()) appendLine("domain: $domain")
            if (ip.isNotBlank()) {
                val target = if (port > 0 || protocol > 0) {
                    "$ip:$port (${Protocol.getProtocolName(protocol).name})"
                } else {
                    ip
                }
                appendLine("ip: $target")
            }
            if (blocked) {
                val suffix = if (rule.isNotBlank()) " ($rule)" else ""
                appendLine("blocked: true$suffix")
            } else if (rule.isNotBlank()) {
                appendLine("rule: $rule")
            }
            if (proxy.isNotBlank()) appendLine("proxy: $proxy")
        }

        internal fun formatDnsMetadata(cid: String, dns: DnsLog): String = buildString {
            appendLine("source: DnsLog")
            appendLine("cid: $cid")
            if (dns.appName.isNotBlank()) appendLine("app: ${dns.appName}")
            if (dns.queryStr.isNotBlank()) appendLine("domain: ${dns.queryStr}")
            val ip = dns.responseIps.ifBlank { dns.response }
            if (ip.isNotBlank()) appendLine("ip: $ip")
            val resolver = dns.serverIP.ifBlank { dns.resolver }
            if (resolver.isNotBlank()) appendLine("resolver: $resolver")
            if (dns.status.isNotBlank()) appendLine("status: ${dns.status}")
            if (dns.isBlocked) {
                val reason = dns.blockedReason.ifBlank { dns.blockLists }
                val suffix = if (reason.isNotBlank()) " ($reason)" else ""
                appendLine("blocked: true$suffix")
            }
            if (dns.proxyId.isNotBlank()) appendLine("proxy: ${dns.proxyId}")
        }

        internal fun buildExportContent(
            metadataHeader: String,
            goLines: List<String>,
            dbLogs: List<ConsoleLog>,
            appVersion: String,
            maxBytes: Long = BugReportZipper.MAX_ZIP_SIZE_BYTES,
        ): String {
            val header = "app_version: $appVersion\n$metadataHeader"
            val sb = StringBuilder(header)
            var usedBytes = header.toByteArray(Charsets.UTF_8).size.toLong()
            val truncationBytes = TRUNCATION_MARKER.toByteArray(Charsets.UTF_8).size.toLong()
            val budget = (maxBytes - truncationBytes).coerceAtLeast(usedBytes)
            var truncated = false

            fun appendLineBounded(line: String): Boolean {
                val text = line.replace("\r\n", "\n").replace('\r', '\n') + "\n"
                val bytes = text.toByteArray(Charsets.UTF_8).size.toLong()
                if (usedBytes + bytes > budget) {
                    truncated = true
                    return false
                }
                sb.append(text)
                usedBytes += bytes
                return true
            }

            if (goLines.isNotEmpty() && appendLineBounded("\n# live trace")) {
                for (line in goLines) {
                    if (!appendLineBounded(line)) break
                }
            }
            if (!truncated && dbLogs.isNotEmpty() && appendLineBounded("\n# console logs")) {
                val tsFmt = utcFormat("yyyy-MM-dd HH:mm:ss.SSS")
                for (log in dbLogs) {
                    val entry = if (log.timestamp > 0L) {
                        "[${tsFmt.format(Date(log.timestamp))}] ${log.message}"
                    } else {
                        log.message
                    }
                    if (!appendLineBounded(entry)) break
                }
            }
            if (truncated) sb.append(TRUNCATION_MARKER)
            return sb.toString()
        }

        internal fun writeExportFile(cacheDir: File, fileName: String, content: String): File {
            val dir = File(cacheDir, CONN_LOGS_EXPORT_DIR).also { it.mkdirs() }
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.extension.equals("txt", ignoreCase = true)) {
                    runCatching { f.delete() }
                }
            }
            return File(dir, fileName).apply { writeText(content, Charsets.UTF_8) }
        }

        private fun utcFormat(pattern: String): SimpleDateFormat =
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
    }

    private fun Context.isDarkThemeOn(): Boolean {
        return resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        theme.applyStyle(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme), true)
        super.onCreate(savedInstanceState)

        handleFrostEffectIfNeeded(persistentState.theme)

        if (isAtleastQ()) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightNavigationBars =
                Themes.isActivityLightTheme(isDarkThemeOn(), persistentState.theme)
            window.isNavigationBarContrastEnforced = false
        }

        val cid = intent.getStringExtra(EXTRA_CONN_ID).orEmpty()
        if (cid.isEmpty()) {
            Logger.w(LOG_TAG_UI, "conn-id missing in ConnIdLogsActivity intent")
            finish()
            return
        }

        connId = cid
        setContent {
            RethinkTheme {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding()) {
                        val rows = logs
                        Column(Modifier.fillMaxSize()) {
                            Text(cid, Modifier.padding(16.dp))
                            if (rows != null && rows.isEmpty()) {
                                Text(stringResource(R.string.conn_id_logs_empty), Modifier.padding(16.dp))
                            } else if (rows != null) {
                                LazyColumn(contentPadding = PaddingValues(bottom = 88.dp)) {
                                    items(rows) { row ->
                                        if (row.id == LIVE_TRACE_DIVIDER_ID) HorizontalDivider()
                                        else ConsoleLogRow(row)
                                    }
                                }
                            }
                        }
                        if (!rows.isNullOrEmpty()) {
                            Button(
                                onClick = ::emailLogs,
                                enabled = !isExportInProgress,
                                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
                            ) {
                                Text(stringResource(R.string.about_email).capitalizeWords())
                            }
                        }
                    }
                }
            }
        }
        loadLogs(cid)
    }

    override fun onResume() {
        super.onResume()
        restoreFrost(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme))
    }

    private fun loadLogs(cid: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val dbLogs = try {
                consoleLogRepository.getLogsByCid(cid, MAX_LOG_ROWS)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "err loading conn-id($cid) logs: ${e.message}")
                emptyList()
            }
            val goLogs = try {
                VpnController.peekTrace(cid)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "err extracting go logs for $cid: ${e.message}")
                ""
            }
            // go trace lines carry no per-line event times, so they render as
            // their own undated section above the timestamped db rows instead
            // of being sorted in with a faked timestamp
            val goLines = goLogs.lines()
                .filter { it.isNotBlank() }
                .mapIndexed { i, line -> ConsoleLog(-(i + 1), line, 0L, 0L) }
            val liveTraceSection = if (goLines.isEmpty()) {
                emptyList()
            } else {
                listOf(
                    ConsoleLog(
                        LIVE_TRACE_DIVIDER_ID,
                        "",
                        0L,
                        0L,
                    )
                ) + goLines
            }
            val sortedDbLogs = dbLogs.sortedWith(
                compareByDescending<ConsoleLog> { it.timestamp }
                    .thenByDescending { it.id }
            )
            val merged = liveTraceSection + sortedDbLogs
            val rawGoLines = goLines.map { it.message }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                loadedGoLines = rawGoLines
                loadedDbLogs = sortedDbLogs
                logs = merged
            }
        }
    }

    private suspend fun fetchMetadataHeader(cid: String): String {
        val ct = runCatching { connectionTrackerRepository.getByConnId(cid) }.getOrNull()
        if (ct != null) {
            return formatConnMetadata(
                source = "ConnTracker",
                cid = cid,
                appName = ct.appName,
                domain = ct.dnsQuery.orEmpty(),
                ip = ct.ipAddress,
                port = ct.port,
                protocol = ct.protocol,
                blocked = ct.isBlocked,
                rule = ct.blockedByRule,
                proxy = ct.proxyDetails,
            )
        }
        val rl = runCatching { rethinkLogRepository.getByConnId(cid) }.getOrNull()
        if (rl != null) {
            return formatConnMetadata(
                source = "RethinkLog",
                cid = cid,
                appName = rl.appName,
                domain = rl.dnsQuery.orEmpty(),
                ip = rl.ipAddress,
                port = rl.port,
                protocol = rl.protocol,
                blocked = rl.isBlocked,
                rule = rl.blockedByRule,
                proxy = rl.proxyDetails,
            )
        }
        val dns = runCatching { dnsLogRepository.getByConnId(cid) }.getOrNull()
        if (dns != null) {
            return formatDnsMetadata(cid, dns)
        }
        return "cid: $cid\n"
    }

    private fun emailLogs() {
        if (isExportInProgress) return
        val cid = connId
        val goLines = loadedGoLines
        val dbLogs = loadedDbLogs
        if (cid.isEmpty() || (goLines.isEmpty() && dbLogs.isEmpty())) return

        val appVersion = SupportDiagnostics.appVersionName(this)
        val exportCacheDir = cacheDir
        isExportInProgress = true

        lifecycleScope.launch {
            try {
                val (metadataHeader, file, uri) = withContext(Dispatchers.IO) {
                    val header = fetchMetadataHeader(cid)
                    val content = buildExportContent(header, goLines, dbLogs, appVersion)
                    val out = writeExportFile(exportCacheDir, buildExportFileName(cid), content)
                    Triple(header, out, SupportDiagnostics.getFileUri(this@ConnIdLogsActivity, out))
                }
                if (isFinishing || isDestroyed) return@launch
                if (uri == null) {
                    showToastUiCentered(
                        this@ConnIdLogsActivity,
                        getString(R.string.error_loading_log_file),
                        Toast.LENGTH_SHORT,
                    )
                    return@launch
                }

                disableFrostTemporarily()
                val emailIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "message/rfc822"
                    putExtra(Intent.EXTRA_EMAIL, arrayOf(getString(R.string.about_mail_to)))
                    putExtra(
                        Intent.EXTRA_SUBJECT,
                        buildEmailSubject(
                            getString(R.string.about_mail_subject),
                            cid,
                            getString(R.string.support_category_connectivity),
                        ),
                    )
                    putExtra(Intent.EXTRA_TEXT, metadataHeader)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newUri(contentResolver, file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    startActivity(
                        Intent.createChooser(
                            emailIntent,
                            getString(R.string.about_mail_bugreport_share_title),
                        ),
                    )
                } catch (e: Exception) {
                    restoreFrost(Themes.getCurrentTheme(isDarkThemeOn(), persistentState.theme))
                    Logger.e(LOG_TAG_UI, "err starting conn-id email chooser: ${e.message}", e)
                    showToastUiCentered(
                        this@ConnIdLogsActivity,
                        getString(R.string.support_error_email),
                        Toast.LENGTH_LONG,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_UI, "err exporting conn-id($cid) logs: ${e.message}", e)
                if (!isFinishing && !isDestroyed) {
                    showToastUiCentered(
                        this@ConnIdLogsActivity,
                        getString(R.string.error_loading_log_file),
                        Toast.LENGTH_SHORT,
                    )
                }
            } finally {
                isExportInProgress = false
            }
        }
    }
}