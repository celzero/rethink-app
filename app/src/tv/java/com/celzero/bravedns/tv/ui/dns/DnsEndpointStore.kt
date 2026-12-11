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
internal enum class ActivateResult {
    SUCCESS,
    LOCKDOWN_CONFLICT,
    NOT_FOUND,
}

internal data class DnsRow(
    val key: String,
    val id: Int,
    val name: String,
    val url: String,
    val isSelected: Boolean,
    val isCustom: Boolean,
    val desc: String = "",
)

/**
 * DNS protocol tabs — RDNS first, then Smart DNS right beside it,
 * followed by the encrypted/proxy protocols and System DNS at the end
 * (saved by enum name in the screen).
 * [addRoute] is null for RDNS, Smart and System: no custom add form.
 * [configRoute] is set only on RDNS: it opens the RDNS Plus blocklist
 * config screen.
 */
internal enum class DnsTab(
    @androidx.annotation.StringRes val labelRes: Int,
    val addRoute: String?,
    val configRoute: String? = null,
) {
    RDNS(R.string.lbl_rdns, null, "dns/rdns-plus"),
    SMART(R.string.smart_dns, null),
    DOH(R.string.other_dns_list_tab1, "dns/doh/add"),
    DOT(R.string.lbl_dot, "dns/dot/add"),
    DNSCRYPT(R.string.cd_dns_crypt_name_default, "dns/dnscrypt/add"),
    DNS_PROXY(R.string.configure_dns_connected_dns_proxy_status, "dns/proxy/add"),
    ODOH(R.string.lbl_odoh, "dns/odoh/add"),
    SYSTEM(R.string.fapps_filter_parent_system, null),
}

internal fun DnsTab.matchesDnsType(type: AppConfig.DnsType): Boolean = when (this) {
    DnsTab.RDNS -> type == AppConfig.DnsType.RETHINK_REMOTE
    DnsTab.SMART -> type == AppConfig.DnsType.SMART_DNS
    DnsTab.DOH -> type == AppConfig.DnsType.DOH
    DnsTab.DOT -> type == AppConfig.DnsType.DOT
    DnsTab.DNSCRYPT -> type == AppConfig.DnsType.DNSCRYPT
    DnsTab.DNS_PROXY -> type == AppConfig.DnsType.DNS_PROXY
    DnsTab.ODOH -> type == AppConfig.DnsType.ODOH
    DnsTab.SYSTEM -> type == AppConfig.DnsType.SYSTEM_DNS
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
    // Returns LOCKDOWN_CONFLICT when refused by proxy lockdown.
    suspend fun activate(tab: DnsTab, key: String): ActivateResult {
        when (tab) {
            DnsTab.RDNS -> {
                val rest = key.substringAfter('/')
                val name = rest.substringBefore('/')
                val url = rest.substringAfter('/', missingDelimiterValue = "")
                val ep = rethinkRepository.getGlobalRethinkEndpoints()
                    .firstOrNull { it.name == name && it.url == url } ?: return ActivateResult.NOT_FOUND
                ep.isActive = true
                appConfig.handleRethinkChanges(ep)
                return ActivateResult.SUCCESS
            }
            DnsTab.DOH -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return ActivateResult.NOT_FOUND
                val ep = dohDao.getAll().firstOrNull { it.id == id } ?: return ActivateResult.NOT_FOUND
                ep.isSelected = true
                appConfig.handleDoHChanges(ep)
                return ActivateResult.SUCCESS
            }
            DnsTab.DOT -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return ActivateResult.NOT_FOUND
                val ep = dotDao.getAll().firstOrNull { it.id == id } ?: return ActivateResult.NOT_FOUND
                ep.isSelected = true
                appConfig.handleDoTChanges(ep)
                return ActivateResult.SUCCESS
            }
            DnsTab.DNSCRYPT -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return ActivateResult.NOT_FOUND
                val ep = dnscryptDao.getAll().firstOrNull { it.id == id } ?: return ActivateResult.NOT_FOUND
                ep.isSelected = true
                appConfig.handleDnscryptChanges(ep)
                return ActivateResult.SUCCESS
            }
            DnsTab.DNS_PROXY -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return ActivateResult.NOT_FOUND
                val ep = dnsProxyDao.getAll().firstOrNull { it.id == id } ?: return ActivateResult.NOT_FOUND
                if (isDnsProxyLockdownConflict(
                        persistentState.wgGlobalLockdown,
                        ep.proxyAppName,
                        context.getString(R.string.cd_custom_dns_proxy_default_app),
                    )
                ) return ActivateResult.LOCKDOWN_CONFLICT
                ep.isSelected = true
                appConfig.handleDnsProxyChanges(ep)
                return ActivateResult.SUCCESS
            }
            DnsTab.ODOH -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return ActivateResult.NOT_FOUND
                val ep = odohDao.getAllAsList().firstOrNull { it.id == id } ?: return ActivateResult.NOT_FOUND
                ep.isSelected = true
                appConfig.handleODoHChanges(ep)
                return ActivateResult.SUCCESS
            }
            DnsTab.SMART -> {
                val id = key.substringAfter('/').toIntOrNull() ?: return ActivateResult.NOT_FOUND
                appConfig.enableSmartDns(id)
                return ActivateResult.SUCCESS
            }
            DnsTab.SYSTEM -> return ActivateResult.NOT_FOUND
        }
    }

    /**
     * Deletes an inactive custom endpoint through the same [AppConfig] wrappers
     * the phone adapters call. RDNS, Smart, and System rows are never deletable
     * (matching the full phone variant).
     */
    suspend fun delete(tab: DnsTab, key: String): Boolean {
        val deleteAction: suspend (Int) -> Unit = when (tab) {
            DnsTab.DOH -> appConfig::deleteDohEndpoint
            DnsTab.DOT -> appConfig::deleteDoTEndpoint
            DnsTab.DNSCRYPT -> appConfig::deleteDnscryptEndpoint
            DnsTab.DNS_PROXY -> appConfig::deleteDnsProxyEndpoint
            DnsTab.ODOH -> appConfig::deleteODoHEndpoint
            DnsTab.RDNS, DnsTab.SMART, DnsTab.SYSTEM -> return false
        }
        val row = rows(tab).firstOrNull { it.key == key } ?: return false
        if (!row.isCustom || row.isSelected) return false
        return runCatching { deleteAction(row.id) }.isSuccess
    }

    // -- RDNS SKY / MAX switch (phone parity: RethinkListFragment) --

    suspend fun isRdnsMax(): Boolean =
        appConfig.getRethinkPlusEndpoint()?.url?.contains(com.celzero.bravedns.util.Constants.MAX_ENDPOINT) == true

    suspend fun switchRdnsToMax() = appConfig.switchRethinkDnsToMax()

    suspend fun switchRdnsToSky() = appConfig.switchRethinkDnsToSky()
}

internal fun isDnsProxyLockdownConflict(lockdown: Boolean, app: String?, defaultApp: String): Boolean {
    if (!lockdown || app.isNullOrBlank()) return false
    if (app == defaultApp || app.equals("None", ignoreCase = true) || app.equals("Nobody", ignoreCase = true)) {
        return false
    }
    return true
}

private fun RethinkDnsEndpoint.toRow() = DnsRow(
    key = "rdns/$name/$url",
    id = 0,
    name = name,
    url = url,
    isSelected = isActive,
    isCustom = isCustom,
    desc = desc.orEmpty(),
)

private fun DoHEndpoint.toRow() = DnsRow(
    key = "doh/$id",
    id = id,
    name = dohName,
    url = dohURL,
    isSelected = isSelected,
    isCustom = isCustom,
    desc = dohExplanation.orEmpty(),
)

private fun DoTEndpoint.toRow() = DnsRow(
    key = "dot/$id",
    id = id,
    name = name,
    url = url,
    isSelected = isSelected,
    isCustom = isCustom,
    desc = desc.orEmpty(),
)

private fun DnsCryptEndpoint.toRow() = DnsRow(
    key = "dnscrypt/$id",
    id = id,
    name = dnsCryptName,
    url = dnsCryptURL,
    isSelected = isSelected,
    isCustom = isCustom,
    desc = dnsCryptExplanation.orEmpty(),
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
    desc = desc.orEmpty(),
)

private fun SmartDnsEndpoint.toRow() = DnsRow(
    key = "smart/$id",
    id = id,
    name = dnsName,
    url = dnsExplanation,
    isSelected = isSelected,
    isCustom = false,
)
