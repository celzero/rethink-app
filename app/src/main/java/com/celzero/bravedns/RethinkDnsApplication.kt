/*
 * Copyright 2020 RethinkDNS and its authors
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
package com.celzero.bravedns

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_SCHEDULER
import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.StrictMode
import com.celzero.bravedns.scheduler.EnhancedBugReport
import com.celzero.bravedns.scheduler.ScheduleManager
import com.celzero.bravedns.scheduler.WorkScheduler
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.QuickSettingsTileHelper
import com.celzero.bravedns.util.FlightRecorder
import com.celzero.bravedns.util.GlobalExceptionHandler
import com.celzero.bravedns.util.GoReportingHandler
import com.celzero.bravedns.util.Utilities
import androidx.work.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin

class RethinkDnsApplication : Application(), Configuration.Provider {
    companion object {
        var DEBUG: Boolean = false

        // tv debug builds always run against test billing/rpn endpoints, while
        // release TV builds enforce production endpoints even after debug upgrades;
        // called from every Application subclass (play overrides this class)
        fun maybeForceTvDebugTestMode(app: Application) {
            if (Utilities.isTvFlavour()) {
                app.get<PersistentState>().appTestMode = DEBUG
            }
        }
    }

    // on-demand init: WorkManager self-initializes even if the
    // androidx.startup initializer never ran on this device
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        DEBUG =
            applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE ==
                    ApplicationInfo.FLAG_DEBUGGABLE

        startKoin {
            if (DEBUG) androidLogger()
            androidContext(this@RethinkDnsApplication)
            koin.loadModules(AppModules)
        }

        maybeForceTvDebugTestMode(this)
        QuickSettingsTileHelper.requestTileUpdate(this)

        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // Initialize global exception handler
        GlobalExceptionHandler.initialize(this)
        if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
            FlightRecorder.init(applicationContext)
            runCatching {
                FlightRecorder.setAutoCaptureEnabled(get<PersistentState>().flightRecorderEnabled)
            }
        }
        // firebase error reporting is play-flavor only; initialized in
        // RethinkDnsApplicationPlay. website/fdroid variants use stubs.
        GoReportingHandler.initialize(appScope, this)

        turnOnStrictMode()

        appScope.launch {
            scheduleJobs()
        }
    }

    private suspend fun scheduleJobs() {
        Logger.d(LOG_TAG_SCHEDULER, "Schedule job")
        get<WorkScheduler>().scheduleAppExitInfoCollectionJob()
        // database refresh to keep app data up to date
        get<ScheduleManager>().scheduleDatabaseRefreshJob()
        get<WorkScheduler>().scheduleDataUsageJob()
        get<WorkScheduler>().schedulePurgeConnectionsLog()
        get<WorkScheduler>().schedulePurgeConsoleLogs()
    }

    private fun turnOnStrictMode() {
        if (!DEBUG) return
        // Uncomment the code below to enable the StrictModes.
        // To test the apps disk read/writes, network usages.
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectAll()
                .penaltyLog()
                .permitDiskReads()
                .permitDiskWrites()
                .permitNetwork()
                .build()
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectAll()
                .detectLeakedSqlLiteObjects()
                .penaltyLog()
                .build()
        )
    }
}
