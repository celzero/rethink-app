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
package com.celzero.bravedns.scheduler

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * WorkManager worker that executes a scheduled VPN auto-restart after the user-configured delay.
 * Always returns [Result.success] because [VpnAutoRestartManager.executeAutoRestart] handles all
 * skip/abort/fallback outcomes deterministically without WorkManager retries.
 */
class VpnAutoRestartWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams), KoinComponent {

    private val persistentState: PersistentState by inject()

    companion object {
        const val WORK_NAME = "vpn_auto_restart_worker"
        const val WORK_TAG = "vpn_auto_restart_worker_tag"
        const val KEY_SCHEDULED_AT_MS = "scheduled_at_ms"
    }

    override suspend fun doWork(): Result {
        val expected = inputData.getLong(KEY_SCHEDULED_AT_MS, 0L)
        val outcome =
            VpnAutoRestartManager.executeAutoRestart(applicationContext, persistentState, expected)
        Logger.i(
            LOG_TAG_VPN,
            "VpnAutoRestartWorker: doWork finished with outcome=$outcome (expected=$expected)"
        )
        return Result.success()
    }
}
