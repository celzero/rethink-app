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
 * Passes the persisted monotonic generation ID ([INPUT_SCHEDULE_GENERATION]) to
 * [VpnAutoRestartManager.executeAutoRestart] so stale workers (including across wall-clock
 * rollbacks) are rejected cleanly. Returns [Result.success] for terminal outcomes.
 */
class VpnAutoRestartWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams), KoinComponent {

    private val persistentState: PersistentState by inject()

    companion object {
        const val WORK_NAME = "vpn_auto_restart_worker"
        const val WORK_TAG = "vpn_auto_restart_worker_tag"
        const val INPUT_SCHEDULE_GENERATION = "schedule_generation"
        const val KEY_SCHEDULED_AT_MS = "scheduled_at_ms"
    }

    override suspend fun doWork(): Result {
        val workerGen = inputData.getLong(INPUT_SCHEDULE_GENERATION, 0L)
        val scheduledAtMs = inputData.getLong(KEY_SCHEDULED_AT_MS, 0L)
        val outcome =
            VpnAutoRestartManager.executeAutoRestart(
                applicationContext,
                persistentState,
                workerGen
            )
        Logger.i(
            LOG_TAG_VPN,
            "VpnAutoRestartWorker: doWork finished with outcome=$outcome (gen=$workerGen, scheduledAtMs=$scheduledAtMs)"
        )
        return if (outcome == VpnAutoRestartManager.RestartOutcome.SKIPPED_PENDING_TRANSITION) {
            Result.retry()
        } else {
            Result.success()
        }
    }
}
