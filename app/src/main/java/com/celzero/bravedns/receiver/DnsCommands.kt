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

package com.celzero.bravedns.receiver

import android.content.Context
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.RethinkDnsEndpoint
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.ui.bottomsheet.BlockFreeDnsModeBottomSheet.BlockFreeDnsMode
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.Utilities
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

/**
 * Why a DNS automation command could not be carried out.
 */
enum class DnsCommandError(val msgRes: Int) {
    /** Rethink VPN is not running. */
    VPN_OFF(R.string.settings_socks5_vpn_disabled_error),

    /** DNS changes are not active when app is in Firewall-only mode. */
    FIREWALL_MODE(R.string.dns_card_latency_inactive),

    /** Unknown or missing `dns_type` extra. */
    INVALID_TYPE(R.string.bad_config_reason_invalid_value),

    /** Missing or non-positive `dns_id` extra. */
    INVALID_ID(R.string.bad_config_reason_invalid_value),

    /** No endpoint exists with the supplied `dns_type` and `dns_id`. */
    ENDPOINT_NOT_FOUND(R.string.dns_automation_endpoint_not_found),

    /** Blocked by global proxy lockdown (e.g. System DNS or app-backed DNS Proxy). */
    LOCKDOWN_CONFLICT(R.string.lockdown_check_setting_disabled),

    /** `DNS_SETTINGS` received without any supported setting extra. */
    NO_SETTINGS(R.string.bad_config_reason_missing_attribute),

    /** An extra value could not be parsed (e.g. invalid boolean or bypass mode). */
    INVALID_SETTING_VALUE(R.string.bad_config_reason_invalid_value),

    /** A setting precondition failed (e.g. `dns_for_bypass` while `split_dns` is off). */
    SETTING_CONFLICT(R.string.dns_automation_setting_conflict),

    /** Unexpected error while executing the command. */
    ACTION_FAILED(R.string.wg_automation_action_failed)
}

/**
 * Executes DNS switching (`DNS_SET`) and DNS settings updates (`DNS_SETTINGS`)
 * received from external automation apps via [VpnControlReceiver].
 *
 * Every call requires an active VPN tunnel (`hasTunnel()`) and records an
 * [EventSource.AUTOMATION] entry in [EventLogger] for both successes and rejections.
 */
class DnsCommands(
    private val context: Context,
    private val appConfig: AppConfig,
    private val persistentState: PersistentState,
    private val eventLogger: EventLogger? = null,
    private val hasTunnel: () -> Boolean = { VpnController.hasTunnel() },
    private val isAtleastR: () -> Boolean = { Utilities.isAtleastR() }
) {

    data class Failure(val target: String, val error: DnsCommandError)

    data class DnsSettingsRequest(
        val neverProxyDnsRaw: Any?,
        val hasNeverProxyDns: Boolean,
        val splitDnsRaw: Any?,
        val hasSplitDns: Boolean,
        val preventDnsLeaksRaw: Any?,
        val hasPreventDnsLeaks: Boolean,
        val dnsForBypassRaw: String?,
        val hasDnsForBypass: Boolean
    )

    companion object {
        private const val TAG = "DnsCommands"
        private const val TARGET_DNS_SETTINGS = "dns_settings"

        fun parseDnsType(raw: String?): AppConfig.DnsType? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return when (normalized) {
                "doh" -> AppConfig.DnsType.DOH
                "dot" -> AppConfig.DnsType.DOT
                "odoh" -> AppConfig.DnsType.ODOH
                "dnscrypt" -> AppConfig.DnsType.DNSCRYPT
                "dnsproxy", "proxy" -> AppConfig.DnsType.DNS_PROXY
                "rdns", "rethink" -> AppConfig.DnsType.RETHINK_REMOTE
                "smart" -> AppConfig.DnsType.SMART_DNS
                "system", "network" -> AppConfig.DnsType.SYSTEM_DNS
                else -> null
            }
        }

        fun parseDnsId(raw: String?): Int? {
            val value = raw?.trim()?.toIntOrNull() ?: return null
            return value.takeIf { it > 0 }
        }

        fun parseBooleanExtra(raw: Any?): Boolean? {
            return when (raw) {
                is Boolean -> raw
                is String -> when (raw.trim().lowercase(Locale.ROOT)) {
                    "true", "1", "yes", "on" -> true
                    "false", "0", "no", "off" -> false
                    else -> null
                }
                else -> null
            }
        }

        fun parseBypassMode(raw: String?): BlockFreeDnsMode? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return when (normalized) {
                "bootstrap", "fallback" -> BlockFreeDnsMode.FALLBACK
                "global" -> BlockFreeDnsMode.GLOBAL
                "auto" -> BlockFreeDnsMode.AUTO
                else -> null
            }
        }

        // Process-wide mutex so back-to-back DNS_SET / DNS_SETTINGS broadcasts serialize cleanly
        // even though Android instantiates a fresh BroadcastReceiver per broadcast.
        private val commandMutex = Mutex()
    }

    suspend fun setDns(rawType: String?, rawId: String?, callerPkg: String): List<Failure> =
        commandMutex.withLock {
        val target = buildTargetLabel(rawType, rawId)
        return try {
            if (!hasTunnel()) {
                Logger.w(LOG_TAG_VPN, "$TAG setDns: vpn not active ($target)")
                logDnsSetFailure(callerPkg, rawType, rawId, DnsCommandError.VPN_OFF)
                return listOf(Failure(target, DnsCommandError.VPN_OFF))
            }
            if (appConfig.getBraveMode().isFirewallMode()) {
                Logger.w(LOG_TAG_VPN, "$TAG setDns: blocked in firewall-only mode ($target)")
                logDnsSetFailure(callerPkg, rawType, rawId, DnsCommandError.FIREWALL_MODE)
                return listOf(Failure(target, DnsCommandError.FIREWALL_MODE))
            }
            val dnsType = parseDnsType(rawType)
            if (dnsType == null) {
                Logger.w(LOG_TAG_VPN, "$TAG setDns: invalid dns_type=$rawType")
                logDnsSetFailure(callerPkg, rawType, rawId, DnsCommandError.INVALID_TYPE)
                return listOf(Failure(target, DnsCommandError.INVALID_TYPE))
            }

            if (dnsType == AppConfig.DnsType.SYSTEM_DNS) {
                if (persistentState.wgGlobalLockdown) {
                    Logger.w(LOG_TAG_VPN, "$TAG setDns: system dns blocked by global proxy lockdown")
                    logDnsSetFailure(callerPkg, rawType, rawId, DnsCommandError.LOCKDOWN_CONFLICT)
                    return listOf(Failure("system", DnsCommandError.LOCKDOWN_CONFLICT))
                }
                appConfig.enableSystemDns(
                    source = EventSource.AUTOMATION,
                    callerDetails = "caller: $callerPkg, type: system"
                )
                Logger.i(LOG_TAG_VPN, "$TAG switched DNS to system via $callerPkg")
                return emptyList()
            }

            val id = parseDnsId(rawId)
            if (id == null) {
                Logger.w(LOG_TAG_VPN, "$TAG setDns: invalid dns_id=$rawId for type=$dnsType")
                logDnsSetFailure(callerPkg, rawType, rawId, DnsCommandError.INVALID_ID)
                return listOf(Failure(target, DnsCommandError.INVALID_ID))
            }

            val callerDetails = "caller: $callerPkg, type: ${rawType?.trim()?.lowercase(Locale.ROOT)}, id: $id"
            val error = applyTypedDns(dnsType, id, callerDetails)
            if (error != null) {
                logDnsSetFailure(callerPkg, rawType, rawId, error)
                return listOf(Failure(target, error))
            }
            Logger.i(LOG_TAG_VPN, "$TAG switched DNS ($callerDetails)")
            emptyList()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "$TAG err setDns($target): ${e.message}", e)
            logDnsSetFailure(callerPkg, rawType, rawId, DnsCommandError.ACTION_FAILED, e.message)
            listOf(Failure(target, DnsCommandError.ACTION_FAILED))
        }
    }

    private suspend fun applyTypedDns(
        dnsType: AppConfig.DnsType,
        id: Int,
        callerDetails: String
    ): DnsCommandError? {
        return when (dnsType) {
            AppConfig.DnsType.DOH -> {
                val ep = appConfig.getDoHEndpointById(id) ?: return DnsCommandError.ENDPOINT_NOT_FOUND
                ep.isSelected = true
                appConfig.handleDoHChanges(ep, EventSource.AUTOMATION, callerDetails)
                null
            }
            AppConfig.DnsType.DOT -> {
                val ep = appConfig.getDoTEndpointById(id) ?: return DnsCommandError.ENDPOINT_NOT_FOUND
                ep.isSelected = true
                appConfig.handleDoTChanges(ep, EventSource.AUTOMATION, callerDetails)
                null
            }
            AppConfig.DnsType.ODOH -> {
                val ep = appConfig.getODoHEndpointById(id) ?: return DnsCommandError.ENDPOINT_NOT_FOUND
                ep.isSelected = true
                appConfig.handleODoHChanges(ep, EventSource.AUTOMATION, callerDetails)
                null
            }
            AppConfig.DnsType.DNSCRYPT -> {
                val ep = appConfig.getDnsCryptEndpointById(id) ?: return DnsCommandError.ENDPOINT_NOT_FOUND
                ep.isSelected = true
                appConfig.handleDnscryptChanges(ep, EventSource.AUTOMATION, callerDetails)
                null
            }
            AppConfig.DnsType.DNS_PROXY -> {
                val ep = appConfig.getDnsProxyEndpointById(id) ?: return DnsCommandError.ENDPOINT_NOT_FOUND
                if (persistentState.wgGlobalLockdown && isAppBackedProxyAppName(ep.proxyAppName)) {
                    Logger.w(LOG_TAG_VPN, "$TAG setDns: dnsproxy #$id (${ep.proxyAppName}) blocked by lockdown")
                    return DnsCommandError.LOCKDOWN_CONFLICT
                }
                ep.isSelected = true
                appConfig.handleDnsProxyChanges(ep, EventSource.AUTOMATION, callerDetails)
                null
            }
            AppConfig.DnsType.SMART_DNS -> {
                val ep = appConfig.getSmartDnsEndpointById(id) ?: return DnsCommandError.ENDPOINT_NOT_FOUND
                appConfig.enableSmartDns(ep.id, EventSource.AUTOMATION, callerDetails)
                null
            }
            AppConfig.DnsType.RETHINK_REMOTE -> {
                val allGlobal = appConfig.getGlobalRethinkEndpoints()
                val ep = RethinkDnsEndpoint.findByAutomationId(id, allGlobal)
                    ?: return DnsCommandError.ENDPOINT_NOT_FOUND
                ep.isActive = true
                appConfig.handleRethinkChanges(ep, EventSource.AUTOMATION, callerDetails)
                null
            }
            AppConfig.DnsType.SYSTEM_DNS -> null
        }
    }

    suspend fun applySettings(req: DnsSettingsRequest, callerPkg: String): List<Failure> =
        commandMutex.withLock {
        return try {
            if (!hasTunnel()) {
                Logger.w(LOG_TAG_VPN, "$TAG applySettings: vpn not active")
                logAutomationEvent(
                    EventType.UI_SETTING_CHANGED,
                    Severity.MEDIUM,
                    "DNS settings rejected via automation",
                    "caller: $callerPkg, reason: ${DnsCommandError.VPN_OFF.name}"
                )
                return listOf(Failure(TARGET_DNS_SETTINGS, DnsCommandError.VPN_OFF))
            }
            if (appConfig.getBraveMode().isFirewallMode()) {
                Logger.w(LOG_TAG_VPN, "$TAG applySettings: blocked in firewall-only mode")
                logAutomationEvent(
                    EventType.UI_SETTING_CHANGED,
                    Severity.MEDIUM,
                    "DNS settings rejected via automation",
                    "caller: $callerPkg, reason: ${DnsCommandError.FIREWALL_MODE.name}"
                )
                return listOf(Failure(TARGET_DNS_SETTINGS, DnsCommandError.FIREWALL_MODE))
            }
            if (!req.hasNeverProxyDns && !req.hasSplitDns && !req.hasPreventDnsLeaks && !req.hasDnsForBypass) {
                Logger.w(LOG_TAG_VPN, "$TAG applySettings: no setting extras provided")
                logAutomationEvent(
                    EventType.UI_SETTING_CHANGED,
                    Severity.MEDIUM,
                    "DNS settings rejected via automation",
                    "caller: $callerPkg, reason: ${DnsCommandError.NO_SETTINGS.name}"
                )
                return listOf(Failure(TARGET_DNS_SETTINGS, DnsCommandError.NO_SETTINGS))
            }

            val applied = mutableListOf<String>()
            val failures = mutableListOf<Failure>()

            // Apply split_dns before dns_for_bypass so combined broadcasts validate against the new state.
            if (req.hasSplitDns) {
                val split = parseBooleanExtra(req.splitDnsRaw)
                if (split == null) {
                    failures += Failure(VpnControlReceiver.EXTRA_SPLIT_DNS, DnsCommandError.INVALID_SETTING_VALUE)
                } else {
                    persistentState.splitDns = split
                    if (split && !isAtleastR() && !persistentState.enableDnsAlg) {
                        persistentState.enableDnsAlg = true
                        applied += "${VpnControlReceiver.EXTRA_SPLIT_DNS}=$split (alg=true)"
                    } else {
                        applied += "${VpnControlReceiver.EXTRA_SPLIT_DNS}=$split"
                    }
                }
            }

            if (req.hasNeverProxyDns) {
                val neverProxy = parseBooleanExtra(req.neverProxyDnsRaw)
                if (neverProxy == null) {
                    failures += Failure(VpnControlReceiver.EXTRA_NEVER_PROXY_DNS, DnsCommandError.INVALID_SETTING_VALUE)
                } else if (hasAppBackedDnsProxy()) {
                    failures += Failure(VpnControlReceiver.EXTRA_NEVER_PROXY_DNS, DnsCommandError.SETTING_CONFLICT)
                } else {
                    // UI "Never proxy DNS" is inverted against PersistentState.proxyDns.
                    persistentState.proxyDns = !neverProxy
                    applied += "${VpnControlReceiver.EXTRA_NEVER_PROXY_DNS}=$neverProxy"
                }
            }

            if (req.hasPreventDnsLeaks) {
                val preventLeaks = parseBooleanExtra(req.preventDnsLeaksRaw)
                if (preventLeaks == null) {
                    failures += Failure(VpnControlReceiver.EXTRA_PREVENT_DNS_LEAKS, DnsCommandError.INVALID_SETTING_VALUE)
                } else if (hasAppBackedDnsProxy() && !persistentState.excludeAppsInProxy) {
                    failures += Failure(VpnControlReceiver.EXTRA_PREVENT_DNS_LEAKS, DnsCommandError.SETTING_CONFLICT)
                } else {
                    persistentState.preventDnsLeaks = preventLeaks
                    applied += "${VpnControlReceiver.EXTRA_PREVENT_DNS_LEAKS}=$preventLeaks"
                }
            }

            if (req.hasDnsForBypass) {
                val mode = parseBypassMode(req.dnsForBypassRaw)
                if (mode == null) {
                    failures += Failure(VpnControlReceiver.EXTRA_DNS_FOR_BYPASS, DnsCommandError.INVALID_SETTING_VALUE)
                } else if (!persistentState.splitDns) {
                    failures += Failure(VpnControlReceiver.EXTRA_DNS_FOR_BYPASS, DnsCommandError.SETTING_CONFLICT)
                } else {
                    persistentState.blockFreeDnsMode = mode.mode
                    applied += "${VpnControlReceiver.EXTRA_DNS_FOR_BYPASS}=${mode.name.lowercase(Locale.ROOT)}"
                }
            }

            val severity = if (failures.isEmpty()) Severity.LOW else Severity.MEDIUM
            val msg = when {
                failures.isEmpty() -> "DNS settings updated via automation"
                applied.isEmpty() -> "DNS settings failed via automation"
                else -> "DNS settings partially updated via automation"
            }
            val failureText = failures.joinToString { "${it.target}=${it.error.name}" }
            logAutomationEvent(
                EventType.UI_SETTING_CHANGED,
                severity,
                msg,
                "caller: $callerPkg, applied: [${applied.joinToString()}], failures: [$failureText]"
            )
            failures
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "$TAG err applySettings: ${e.message}", e)
            logAutomationEvent(
                EventType.UI_SETTING_CHANGED,
                Severity.HIGH,
                "DNS settings failed via automation",
                "caller: $callerPkg, error: ${e.message}"
            )
            listOf(Failure(TARGET_DNS_SETTINGS, DnsCommandError.ACTION_FAILED))
        }
    }

    private suspend fun hasAppBackedDnsProxy(): Boolean {
        if (!appConfig.isDnsProxyActive()) return false
        val details = appConfig.getSelectedDnsProxyDetails() ?: return false
        return isAppBackedProxyAppName(details.proxyAppName)
    }

    private fun isAppBackedProxyAppName(proxyAppName: String?): Boolean {
        if (proxyAppName.isNullOrBlank()) return false
        if (proxyAppName.equals("None", ignoreCase = true) ||
            proxyAppName.equals("Nobody", ignoreCase = true)
        ) {
            return false
        }
        val defaultApp = runCatching {
            context.getString(R.string.cd_custom_dns_proxy_default_app)
        }.getOrNull()
        return proxyAppName != defaultApp
    }

    private fun buildTargetLabel(rawType: String?, rawId: String?): String {
        val typeLabel = rawType?.trim()?.takeIf { it.isNotEmpty() } ?: "dns"
        val idLabel = rawId?.trim()?.takeIf { it.isNotEmpty() }
        return if (idLabel != null) "$typeLabel #$idLabel" else typeLabel
    }

    private fun logDnsSetFailure(
        callerPkg: String,
        rawType: String?,
        rawId: String?,
        error: DnsCommandError,
        extra: String? = null
    ) {
        val details = buildString {
            append("caller: ").append(callerPkg)
            append(", type: ").append(rawType ?: "")
            append(", id: ").append(rawId ?: "")
            append(", reason: ").append(error.name)
            if (!extra.isNullOrBlank()) append(" (").append(extra).append(")")
        }
        val severity = if (error == DnsCommandError.ACTION_FAILED) Severity.HIGH else Severity.MEDIUM
        logAutomationEvent(
            EventType.DNS_SERVER_CHANGE,
            severity,
            "DNS switch failed via automation",
            details
        )
    }

    private fun logAutomationEvent(
        type: EventType,
        severity: Severity,
        message: String,
        details: String
    ) {
        eventLogger?.log(
            type = type,
            severity = severity,
            message = message,
            source = EventSource.AUTOMATION,
            userAction = false,
            details = details
        )
    }
}
