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
package com.celzero.bravedns.service

import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.iab.SecureIdentityStore
import com.celzero.bravedns.net.go.P2TrafficQuantiles
import com.celzero.bravedns.net.go.TrafficQuantiles
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

object ServiceModule {
    private val serviceModules = module {
        single { PersistentState(androidContext()) }
        single { EventLogger(get()) }
        single { LogActivityAggregator(get(), get(), get()) }
        single<TrafficQuantiles> { P2TrafficQuantiles() }
        single { TrafficStatsAggregator(get(), get()) }
        single { NetLogTracker(androidContext(), get(), get(), get(), get(), get(), get()) }
        single { RefreshDatabase(androidContext(), get(), get(), get(), get(), get(), get()) }
        // SecureIdentityStore: encrypted file-backed store for accountId + deviceId.
        // Registered here (main) so both PipKeyManager (main) and BillingServerRepository
        // (play/website) share the same singleton and never diverge on stored values.
        single { SecureIdentityStore(androidContext()) }
    }

    val modules = listOf(serviceModules)
}
