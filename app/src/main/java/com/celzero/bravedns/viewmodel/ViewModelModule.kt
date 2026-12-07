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
package com.celzero.bravedns.viewmodel

import com.celzero.bravedns.sponsor.viewmodel.SponsorViewModel
import org.koin.android.ext.koin.androidApplication
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

object ViewModelModule {
    private val modelModules = module {
        viewModel { ConnectionTrackerViewModel(get()) }
        viewModel { DnsCryptEndpointViewModel(get()) }
        viewModel { DnsCryptRelayEndpointViewModel(get()) }
        viewModel { DnsLogViewModel(get()) }
        viewModel { DnsProxyEndpointViewModel(get()) }
        viewModel { DoHEndpointViewModel(get()) }
        viewModel { SmartDnsEndpointViewModel(get()) }
        viewModel { AppInfoViewModel(get()) }
        viewModel { CustomDomainViewModel(get()) }
        viewModel { CustomIpViewModel(get()) }
        viewModel { RethinkEndpointViewModel(get()) }
        viewModel { AppCustomIpViewModel(get()) }
        viewModel { RethinkRemoteFileTagViewModel(get()) }
        viewModel { RethinkLocalFileTagViewModel(get()) }
        viewModel { AppConnectionsViewModel(get(), get(), get(), get()) }
        viewModel { SummaryStatisticsViewModel(get(), get()) }
        viewModel { DetailedStatisticsViewModel(get(), get()) }
        viewModel { LocalBlocklistPacksMapViewModel(get()) }
        viewModel { RemoteBlocklistPacksMapViewModel(get()) }
        viewModel { ProxyAppsMappingViewModel(get()) }
        viewModel { WgConfigViewModel(get()) }
        viewModel { DoTEndpointViewModel(get()) }
        viewModel { ODoHEndpointViewModel(get()) }
        viewModel { BlockFreeDnsViewModel(get(), get(), get(), get(), get(), get()) }
        viewModel { RethinkLogViewModel(get()) }
        viewModel { AlertsViewModel(get(), get()) }
        viewModel { ConsoleLogViewModel(get(), get(), get(), get()) }
        viewModel { DomainConnectionsViewModel(get()) }
        viewModel { WgNwActivityViewModel(get()) }
        viewModel { EventsViewModel(get()) }
        viewModel { PurchaseHistoryViewModel(get()) }
        viewModel { ManagePurchaseViewModel() }
        viewModel { ServerOrderHistoryViewModel(get()) }
        viewModel { ServerSelectionViewModel() }
        viewModel { EntitlementDetailViewModel() }
        viewModel { RethinkBlocklistViewModel(get(), get()) }
        viewModel { SponsorViewModel(androidApplication(), get(), get()) }
        viewModel { RemoteServiceLogsViewModel(get()) }
    }

    val modules = listOf(modelModules)
}
