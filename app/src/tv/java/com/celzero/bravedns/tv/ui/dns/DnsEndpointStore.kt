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
package com.celzero.bravedns.tv.ui.dns

import android.content.Context
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.DoHEndpoint
import com.celzero.bravedns.database.DoHEndpointDAO
import com.celzero.bravedns.database.DoTEndpoint
import com.celzero.bravedns.database.DoTEndpointDAO
import com.celzero.bravedns.database.DnsCryptEndpoint
import com.celzero.bravedns.database.DnsCryptEndpointDAO
import com.celzero.bravedns.database.DnsProxyEndpoint
import com.celzero.bravedns.database.DnsProxyEndpointDAO
import com.celzero.bravedns.database.ODoHEndpoint
import com.celzero.bravedns.database.ODoHEndpointDAO
import com.celzero.bravedns.database.RethinkDnsEndpoint
import com.celzero.bravedns.database.RethinkDnsEndpointRepository
import com.celzero.bravedns.database.SmartDnsEndpoint
import com.celzero.bravedns.database.SmartDnsEndpointRepository
import com.celzero.bravedns.service.PersistentState
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Generic, type-erased row rendered by the DNS picker. Each concrete
 * endpoint type (RDNS / DoH / DoT / DNSCrypt / DNS Proxy / ODoH /
 * Smart) is converted to one of these so the row composable is
 * type-blind. [id] is the database id for edit and delete actions
 * (0 for RDNS and Smart rows, which are keyed by name and url).
 */
internal data class DnsRow(
    val key: String,
    val id: Int,
    val name: String,
    val url: String,
    val isSelected: Boolean,
    val isCustom: Boolean,
)

/**
 * DNS protocol tabs — RDNS first, then the encrypted protocols, in
 * the same order as the phone's six-option list, with Smart DNS and
 * System DNS appended at the end (the screen persists the tab by
 * ordinal, so existing entries must keep their position).
 * [addRoute] is null for RDNS, Smart and System: no custom add form.
 * [configRoute] is set only on RDNS: it opens the RDNS Plus blocklist
 * config screen.
 */
internal enum class DnsTab(
    val label: String,
    val addRoute: String?,
    val configRoute: String? = null,
) {
    RDNS("RDNS", null, "dns/rdns-plus"),
    DOH("DoH", "dns/doh/add"),
    DOT("DoT", "dns/dot/add"),
    DNSCRYPT("DNSCrypt", "dns/dnscrypt/add"),
    DNS_PROXY("DNS Proxy", "dns/proxy/add"),
    ODOH("ODoH", "dns/odoh/add"),
    SMART("Smart DNS", null),
    SYSTEM("System", null),
}

/**
 * Single data access point for the DNS picker: per-tab endpoint reads,
 * activation writes and deletes, so the screen holds no DAO or
 * repository edges. Everything here runs on Dispatchers.IO.
 */
internal object DnsEndpointStore : KoinComponent {

    private val appConfig by inject<AppConfig>()
    private val context by inject<Context>()
    private val persistentState by inject<PersistentState>()
    private val rethinkRepository by inject<RethinkDnsEndpointRepository>()
    private val smartRepository by inject<SmartDnsEndpointRepository>()
    private val dohDao by inject<DoHEndpointDAO>()
    private val dotDao by inject<DoTEndpointDAO>()
    private val dnscryptDao by inject<DnsCryptEndpointDAO>()
    private val dnsProxyDao by inject<DnsProxyEndpointDAO>()
    private val odohDao by inject<ODoHEndpointDAO>()

    // Active row first, seeded before custom, then by name.
    suspend fun rows(tab: DnsTab): List<DnsRow> {
        val fetched = when (tab) {
            DnsTab.RDNS -> rethinkRepository.getGlobalRethinkEndpoints()
                .map { it.toRow() }
            DnsTab.DOH -> dohDao.getAll().map { it.toRow() }
            DnsTab.DOT -> dotDao.getAll().map { it.toRow() }
            DnsTab.DNSCRYPT -> dnscryptDao.getAll().map { it.toRow() }
            DnsTab.DNS_PROXY -> dnsProxyDao.getAll().map { it.toRow() }
            DnsTab.ODOH -> odohDao.getAllAsList().map { it.toRow() }
            DnsTab.SMART -> smartRepository.getSmartDnsEndpoints()
                .map { it.toRow() }
                .sortedByDescending { it.isSelected }
            DnsTab.SYSTEM -> emptyList()
        }
        if (tab == DnsTab.SMART) return fetched
        return fetched.sortedWith(
            compareBy({ !it.isSelected }, { it.isCustom }, { it.name.lowercase() }),
        )
    }

    // No-op for unknown keys (e.g. endpoint uninstalled mid-session).
    // Returns false when the activation was refused (proxy lockdown).
    suspend fun activate(tab: DnsTab, key: String): Boolean {
        when (tab) {
            DnsTab.RDNS -> {
                val rest = key.substringAfter('/')
                val name = rest.substringBefore('/')
                val url = rest.substringAfter('/', missingDelimiterValue = "")
                val ep = rethinkRepository.getGlobalRethinkEndpoints()
                    .firstOrNull { it.name == name && it.url == url } ?: return false
                ep.isActive = true
                appConfig.handleRethinkChanges(ep)
                return true
            }
            DnsTab.DOH -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return false
                val ep = dohDao.getAll().firstOrNull { it.id == id } ?: return false
                ep.isSelected = true
                appConfig.handleDoHChanges(ep)
                return true
            }
            DnsTab.DOT -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return false
                val ep = dotDao.getAll().firstOrNull { it.id == id } ?: return false
                ep.isSelected = true
                appConfig.handleDoTChanges(ep)
                return true
            }
            DnsTab.DNSCRYPT -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return false
                val ep = dnscryptDao.getAll().firstOrNull { it.id == id } ?: return false
                ep.isSelected = true
                appConfig.handleDnscryptChanges(ep)
                return true
            }
            DnsTab.DNS_PROXY -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return false
                val ep = dnsProxyDao.getAll().firstOrNull { it.id == id } ?: return false
                if (isDnsProxyLockdownConflict(
                        persistentState.wgGlobalLockdown,
                        ep.proxyAppName,
                        context.getString(R.string.cd_custom_dns_proxy_default_app),
                    )
                ) return false
                ep.isSelected = true
                appConfig.handleDnsProxyChanges(ep)
                return true
            }
            DnsTab.ODOH -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return false
                val ep = odohDao.getAllAsList().firstOrNull { it.id == id } ?: return false
                ep.isSelected = true
                appConfig.handleODoHChanges(ep)
                return true
            }
            DnsTab.SMART -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return false
                appConfig.enableSmartDns(id)
                return true
            }
            DnsTab.SYSTEM -> return false
        }
    }

    /**
     * Deletes an inactive custom endpoint through the same [AppConfig] wrappers
     * the phone adapters call. RDNS rows go through the repository
     * (there is no AppConfig delete for RDNS). Smart and System rows
     * are never deletable.
     */
    suspend fun delete(tab: DnsTab, key: String): Boolean {
        val row = rows(tab).firstOrNull { it.key == key } ?: return false
        if (!row.isCustom || row.isSelected) return false
        val id = row.id
        return when (tab) {
            DnsTab.RDNS -> {
                val rest = key.substringAfter('/')
                val name = rest.substringBefore('/')
                val url = rest.substringAfter('/', missingDelimiterValue = "")
                val ep = rethinkRepository.getGlobalRethinkEndpoints()
                    .firstOrNull { it.name == name && it.url == url } ?: return false
                rethinkRepository.delete(ep)
                true
            }
            DnsTab.DOH -> {
                runCatching { appConfig.deleteDohEndpoint(id) }.isSuccess
            }
            DnsTab.DOT -> {
                runCatching { appConfig.deleteDoTEndpoint(id) }.isSuccess
            }
            DnsTab.DNSCRYPT -> {
                runCatching { appConfig.deleteDnscryptEndpoint(id) }.isSuccess
            }
            DnsTab.DNS_PROXY -> {
                runCatching { appConfig.deleteDnsProxyEndpoint(id) }.isSuccess
            }
            DnsTab.ODOH -> {
                runCatching { appConfig.deleteODoHEndpoint(id) }.isSuccess
            }
            DnsTab.SMART, DnsTab.SYSTEM -> false
        }
    }

    // -- RDNS SKY / MAX switch (phone parity: RethinkListFragment) --

    suspend fun isRdnsMax(): Boolean =
        appConfig.getRethinkPlusEndpoint()?.url?.contains(com.celzero.bravedns.util.Constants.MAX_ENDPOINT) == true

    suspend fun switchRdnsToMax() = appConfig.switchRethinkDnsToMax()

    suspend fun switchRdnsToSky() = appConfig.switchRethinkDnsToSky()
}

internal fun isDnsProxyLockdownConflict(lockdown: Boolean, app: String?, defaultApp: String): Boolean =
    lockdown && !app.isNullOrBlank() && app != defaultApp

private fun RethinkDnsEndpoint.toRow() = DnsRow(
    key = "rdns/$name/$url",
    id = 0,
    name = name,
    url = url,
    isSelected = isActive,
    isCustom = isCustom,
)

private fun DoHEndpoint.toRow() = DnsRow(
    key = "doh/$id",
    id = id,
    name = dohName,
    url = dohURL,
    isSelected = isSelected,
    isCustom = isCustom,
)

private fun DoTEndpoint.toRow() = DnsRow(
    key = "dot/$id",
    id = id,
    name = name,
    url = url,
    isSelected = isSelected,
    isCustom = isCustom,
)

private fun DnsCryptEndpoint.toRow() = DnsRow(
    key = "dnscrypt/$id",
    id = id,
    name = dnsCryptName,
    url = dnsCryptURL,
    isSelected = isSelected,
    isCustom = isCustom,
)

private fun DnsProxyEndpoint.toRow() = DnsRow(
    key = "dnsproxy/$id",
    id = id,
    name = proxyName,
    url = "$proxyIP:$proxyPort",
    isSelected = isSelected,
    isCustom = isCustom,
)

private fun ODoHEndpoint.toRow() = DnsRow(
    key = "odoh/$id",
    id = id,
    name = name,
    url = resolver,
    isSelected = isSelected,
    isCustom = isCustom,
)

private fun SmartDnsEndpoint.toRow() = DnsRow(
    key = "smart/$id",
    id = id,
    name = dnsName,
    url = dnsExplanation,
    isSelected = isSelected,
    isCustom = false,
)
