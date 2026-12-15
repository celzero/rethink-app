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

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.celzero.bravedns.ui.compose.RethinkTheme
import com.celzero.bravedns.ui.compose.trafficlogs.ConsoleLogRow
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.celzero.bravedns.R
import com.celzero.bravedns.database.ConsoleLog
import com.celzero.bravedns.database.ConsoleLogRepository
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.BaseActivity
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import com.celzero.bravedns.util.Themes
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.handleFrostEffectIfNeeded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

// shows all log lines mentioning a single conn-id: db rows plus live go-side trace logs
class ConnIdLogsActivity : BaseActivity() {
    private val logs = mutableStateOf<List<ConsoleLog>?>(null)
    private val persistentState by inject<PersistentState>()
    private val consoleLogRepository by inject<ConsoleLogRepository>()


    companion object {
        const val EXTRA_CONN_ID = "conn_id"
        private const val MAX_LOG_ROWS = 10_000

        // row id of the live-trace divider; negative so it can never
        // collide with auto-generated console-log row ids
        private const val LIVE_TRACE_DIVIDER_ID = Int.MIN_VALUE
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

        setContent {
            RethinkTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding()) {
                        Text(cid, Modifier.padding(16.dp))
                        logs.value?.let { rows ->
                            if (rows.isEmpty()) Text(stringResource(R.string.conn_id_logs_empty), Modifier.padding(16.dp))
                            LazyColumn {
                                items(rows) { row ->
                                    if (row.id == LIVE_TRACE_DIVIDER_ID) HorizontalDivider()
                                    else ConsoleLogRow(row)
                                }
                            }
                        }
                    }
                }
            }
        }
        loadLogs(cid)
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
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                logs.value = merged
            }
        }
    }
}
