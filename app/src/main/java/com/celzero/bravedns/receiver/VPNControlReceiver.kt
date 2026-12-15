/*
 * Copyright 2025 RethinkDNS and its authors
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

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Process
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Utilities.isAtleastT
import com.celzero.bravedns.util.Utilities.isAtleastU
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Receiver for external automation apps.
 *
 * Actions (all require the sender package to be in [PersistentState.appTriggerPackages]):
 *  - [ACTION_START] - start the Rethink VPN
 *  - [ACTION_STOP] - stop the Rethink VPN
 *  - [ACTION_WG_START] - enable wireguard config(s), adds the proxy to the tunnel
 *  - [ACTION_WG_STOP] - disable wireguard config(s), removes the proxy from the tunnel
 *  - [ACTION_WG_PAUSE] - pause live wireguard proxy(es)
 *  - [ACTION_WG_RESUME] - resume live wireguard proxy(es)
 *  - [ACTION_DNS_SET] - switch active DNS resolver by type and id
 *  - [ACTION_DNS_SETTINGS] - update DNS behavior settings (never_proxy_dns, split_dns,
 *    prevent_dns_leaks, dns_for_bypass)
 *
 * Caller identity:
 *  - Android 14 (API 34) and above: prefers the OS-provided
 *    [BroadcastReceiver.getSentFromPackage] / [BroadcastReceiver.getSentFromUid]. When the OS
 *    identity is unavailable, [EXTRA_SENDER] is used as a compatibility fallback. That extra is
 *    sender-controlled and spoofable, so it is accepted only when it is allowlisted below.
 *  - Below Android 14: no OS-provided broadcast sender identity exists, so the legacy
 *    [EXTRA_SENDER] extra convention is honored instead. That extra is sender-controlled and
 *    therefore spoofable on this path; it is kept solely to preserve automation support on older
 *    Android versions.
 *
 * Extras:
 *  - [EXTRA_SENDER] (String, legacy or Android 14+ fallback): calling package name
 *  - [EXTRA_WG_IDS] (String, required for the WG_* actions): comma separated wireguard config
 *    ids, e.g. "1,3"
 *  - [EXTRA_DNS_TYPE] / [EXTRA_DNS_ID] (for [ACTION_DNS_SET])
 *  - [EXTRA_NEVER_PROXY_DNS] / [EXTRA_SPLIT_DNS] / [EXTRA_PREVENT_DNS_LEAKS] /
 *    [EXTRA_DNS_FOR_BYPASS] (for [ACTION_DNS_SETTINGS])
 *
 * The WG_* actions are only honored when [PersistentState.wgTaskerAutomationEnabled] is on.
 * The DNS_* actions are only honored when [PersistentState.dnsTaskerAutomationEnabled] is on.
 */
class VpnControlReceiver: BroadcastReceiver(), KoinComponent {
    private val persistentState by inject<PersistentState>()
    private val appScope by inject<CoroutineScope>()

    // seam for tests; executes validated wg commands
    internal var wgCommands: WgCommands = WgCommands()

    // seam for tests; lazily falls back to Koin so existing WG/VPN tests need not bind AppConfig
    internal var dnsCommands: DnsCommands? = null

    // seam for tests; optional so minimal Koin test setups need not bind EventLogger
    internal var eventLogger: EventLogger? = null

    // seam for tests; resolves the caller identity, preferring the OS-provided identity
    internal var callerResolver: (Context, Intent) -> String? =
        { context, intent -> defaultCallerResolver(context, intent) }

    companion object {
        private const val TAG = "VpnCtrlRecr"
        const val ACTION_START = "com.celzero.bravedns.intent.action.VPN_START"
        const val ACTION_STOP = "com.celzero.bravedns.intent.action.VPN_STOP"
        const val ACTION_WG_START = "com.celzero.bravedns.intent.action.WG_START"
        const val ACTION_WG_STOP = "com.celzero.bravedns.intent.action.WG_STOP"
        const val ACTION_WG_PAUSE = "com.celzero.bravedns.intent.action.WG_PAUSE"
        const val ACTION_WG_RESUME = "com.celzero.bravedns.intent.action.WG_RESUME"
        const val ACTION_DNS_SET = "com.celzero.bravedns.intent.action.DNS_SET"
        const val ACTION_DNS_SETTINGS = "com.celzero.bravedns.intent.action.DNS_SETTINGS"
        const val EXTRA_SENDER = "sender"
        const val EXTRA_WG_IDS = "wg_ids"
        const val EXTRA_DNS_TYPE = "dns_type"
        const val EXTRA_DNS_ID = "dns_id"
        const val EXTRA_NEVER_PROXY_DNS = "never_proxy_dns"
        const val EXTRA_SPLIT_DNS = "split_dns"
        const val EXTRA_PREVENT_DNS_LEAKS = "prevent_dns_leaks"
        const val EXTRA_DNS_FOR_BYPASS = "dns_for_bypass"
        private const val STOP_REASON = "tasker_stop"

        /**
         * Parses the [EXTRA_WG_IDS] extra (comma separated config ids, e.g. "1, 3").
         * Blank segments and non-numeric segments are dropped; an empty/missing value
         * yields an empty list which callers should treat as an invalid intent.
         */
        fun parseWgIds(raw: String?): List<Int> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split(",").mapNotNull { it.trim().toIntOrNull() }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == null) {
            Logger.w(LOG_TAG_VPN, "$TAG Received null action intent")
            return
        }

        val allowedPackages = persistentState.appTriggerPackages.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        Logger.d(LOG_TAG_VPN, "$TAG Allowed packages: $allowedPackages")
        if (allowedPackages.isEmpty()) {
            Logger.i(LOG_TAG_VPN, "$TAG No allowed packages, ignoring intent")
            return
        }

        val callerPkg = getCallerPkg(context, intent)
        if (callerPkg.isNullOrBlank()) {
            Logger.w(LOG_TAG_VPN, "$TAG Received intent with blank package name")
            return
        }

        if (!allowedPackages.contains(callerPkg)) {
            Logger.w(LOG_TAG_VPN, "$TAG Received intent from untrusted package: $callerPkg")
            return
        }

        when (intent.action) {
            ACTION_START -> handleVpnStart(context, callerPkg)
            ACTION_STOP -> handleVpnStop(context, callerPkg)
            ACTION_WG_START, ACTION_WG_STOP, ACTION_WG_PAUSE, ACTION_WG_RESUME ->
                handleWgAction(context, intent, callerPkg)
            ACTION_DNS_SET -> handleDnsSet(context, intent, callerPkg)
            ACTION_DNS_SETTINGS -> handleDnsSettings(context, intent, callerPkg)
            else -> {
                Logger.w(LOG_TAG_VPN, "$TAG Received unknown action: ${intent.action}")
                logAutomationEvent(
                    EventType.SYSTEM_EVENT,
                    Severity.MEDIUM,
                    "Unknown automation action ignored",
                    "caller: $callerPkg, action: ${intent.action}"
                )
            }
        }
    }

    private fun handleWgAction(context: Context, intent: Intent, callerPkg: String) {
        if (!persistentState.wgTaskerAutomationEnabled) {
            Logger.i(
                LOG_TAG_VPN,
                "$TAG wg tasker automation is disabled, ignoring action: ${intent.action}"
            )
            logAutomationEvent(
                EventType.PROXY_SWITCH,
                Severity.MEDIUM,
                "WireGuard automation ignored (disabled)",
                "caller: $callerPkg, action: ${intent.action}"
            )
            return
        }

        val ids = parseWgIds(intent.getStringExtra(EXTRA_WG_IDS))
        if (ids.isEmpty()) {
            Logger.w(
                LOG_TAG_VPN,
                "$TAG missing or invalid $EXTRA_WG_IDS extra, ignoring action: ${intent.action}"
            )
            logAutomationEvent(
                EventType.PROXY_SWITCH,
                Severity.MEDIUM,
                "WireGuard automation invalid wg_ids",
                "caller: $callerPkg, action: ${intent.action}, raw: ${intent.getStringExtra(EXTRA_WG_IDS)}"
            )
            return
        }

        Logger.i(LOG_TAG_VPN, "$TAG handling ${intent.action} for wg ids: $ids")
        // wg commands touch the db + go backend, run them off the main thread; goAsync-style
        // correctness is not critical here as the commands are idempotent
        val pendingResult: PendingResult? = goAsync()
        appScope.launch {
            try {
                val failures = when (intent.action) {
                    ACTION_WG_START -> wgCommands.start(ids)
                    ACTION_WG_STOP -> wgCommands.stop(ids)
                    ACTION_WG_PAUSE -> wgCommands.pause(ids)
                    ACTION_WG_RESUME -> wgCommands.resume(ids)
                    else -> emptyList()
                }
                val op = wgOpLabel(intent.action)
                val severity = if (failures.isEmpty()) Severity.LOW else Severity.MEDIUM
                val msg = when {
                    failures.isEmpty() -> "WireGuard $op via automation"
                    failures.size < ids.size -> "WireGuard $op partially failed via automation"
                    else -> "WireGuard $op failed via automation"
                }
                val details = buildString {
                    append("caller: ").append(callerPkg)
                    append(", action: ").append(intent.action)
                    append(", ids: ").append(ids)
                    if (failures.isNotEmpty()) {
                        val failureDetails = failures.joinToString { "#${it.id}=${it.error.name}" }
                        append(", failures: [").append(failureDetails).append("]")
                    }
                }
                logAutomationEvent(
                    EventType.PROXY_SWITCH,
                    severity,
                    msg,
                    details
                )
                WgAutomationNotifier.onCommandResult(context, intent.action, ids.size, failures)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "$TAG err handling ${intent.action}: ${e.message}", e)
                logAutomationEvent(
                    EventType.PROXY_SWITCH,
                    Severity.HIGH,
                    "WireGuard ${wgOpLabel(intent.action)} failed via automation",
                    "caller: $callerPkg, action: ${intent.action}, ids: $ids, error: ${e.message}"
                )
            } finally {
                pendingResult?.finish()
            }
        }
    }

    private fun handleDnsSet(context: Context, intent: Intent, callerPkg: String) {
        if (!persistentState.dnsTaskerAutomationEnabled) {
            Logger.i(
                LOG_TAG_VPN,
                "$TAG dns tasker automation is disabled, ignoring action: ${intent.action}"
            )
            logAutomationEvent(
                EventType.DNS_SERVER_CHANGE,
                Severity.MEDIUM,
                "DNS automation ignored (disabled)",
                "caller: $callerPkg, action: ${intent.action}"
            )
            return
        }

        val rawType = intent.getStringExtra(EXTRA_DNS_TYPE)
        val rawId = extractDnsId(intent)
        Logger.i(LOG_TAG_VPN, "$TAG handling ${intent.action} for type=$rawType, id=$rawId")
        val pendingResult: PendingResult? = goAsync()
        appScope.launch {
            try {
                val failures = resolveDnsCommands(context).setDns(rawType, rawId, callerPkg)
                DnsAutomationNotifier.onCommandResult(context, intent.action, failures)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "$TAG err handling ${intent.action}: ${e.message}", e)
                logAutomationEvent(
                    EventType.DNS_SERVER_CHANGE,
                    Severity.HIGH,
                    "DNS switch failed via automation",
                    "caller: $callerPkg, action: ${intent.action}, type: $rawType, id: $rawId, error: ${e.message}"
                )
            } finally {
                pendingResult?.finish()
            }
        }
    }

    private fun handleDnsSettings(context: Context, intent: Intent, callerPkg: String) {
        if (!persistentState.dnsTaskerAutomationEnabled) {
            Logger.i(
                LOG_TAG_VPN,
                "$TAG dns tasker automation is disabled, ignoring action: ${intent.action}"
            )
            logAutomationEvent(
                EventType.UI_SETTING_CHANGED,
                Severity.MEDIUM,
                "DNS settings automation ignored (disabled)",
                "caller: $callerPkg, action: ${intent.action}"
            )
            return
        }

        val (hasNeverProxy, neverProxyRaw) = extractExtra(intent, EXTRA_NEVER_PROXY_DNS)
        val (hasSplitDns, splitDnsRaw) = extractExtra(intent, EXTRA_SPLIT_DNS)
        val (hasPreventLeaks, preventLeaksRaw) = extractExtra(intent, EXTRA_PREVENT_DNS_LEAKS)
        val (hasBypass, bypassRaw) = extractExtra(intent, EXTRA_DNS_FOR_BYPASS)

        val req = DnsCommands.DnsSettingsRequest(
            neverProxyDnsRaw = neverProxyRaw,
            hasNeverProxyDns = hasNeverProxy,
            splitDnsRaw = splitDnsRaw,
            hasSplitDns = hasSplitDns,
            preventDnsLeaksRaw = preventLeaksRaw,
            hasPreventDnsLeaks = hasPreventLeaks,
            dnsForBypassRaw = bypassRaw?.toString(),
            hasDnsForBypass = hasBypass
        )
        Logger.i(LOG_TAG_VPN, "$TAG handling ${intent.action} from $callerPkg")
        val pendingResult: PendingResult? = goAsync()
        appScope.launch {
            try {
                val failures = resolveDnsCommands(context).applySettings(req, callerPkg)
                DnsAutomationNotifier.onCommandResult(context, intent.action, failures)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "$TAG err handling ${intent.action}: ${e.message}", e)
                logAutomationEvent(
                    EventType.UI_SETTING_CHANGED,
                    Severity.HIGH,
                    "DNS settings failed via automation",
                    "caller: $callerPkg, action: ${intent.action}, error: ${e.message}"
                )
            } finally {
                pendingResult?.finish()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun handleVpnStart(context: Context, callerPkg: String) {
        if (VpnController.isOn()) {
            Logger.i(LOG_TAG_VPN, "$TAG VPN is already running, ignoring start intent")
            logAutomationEvent(
                EventType.VPN_START,
                Severity.LOW,
                "VPN start ignored (already running)",
                "caller: $callerPkg"
            )
            return
        }
        val prepareVpnIntent: Intent? =
            try {
                Logger.i(LOG_TAG_VPN, "$TAG Attempting to prepare VPN before starting")
                VpnService.prepare(context)
            } catch (_: NullPointerException) {
                // This shouldn't happen normally as Broadcast Intent sender apps like Tasker
                // won't come up as early as Always-on VPNs
                // Context can be null in case of auto-restart VPNs:
                // ref stackoverflow.com/questions/73147633/getting-null-in-context-while-auto-restart-with-broadcast-receiver-in-android-ap
                Logger.w(LOG_TAG_VPN, "$TAG Device does not support system-wide VPN mode")
                logAutomationEvent(
                    EventType.VPN_START,
                    Severity.MEDIUM,
                    "VPN start failed (unsupported)",
                    "caller: $callerPkg, reason: system-wide VPN mode unsupported"
                )
                return
            } catch (e: IllegalStateException) {
                Logger.w(LOG_TAG_VPN, "$TAG VPN unavailable: in lockdown mode", e)
                logAutomationEvent(
                    EventType.VPN_START,
                    Severity.MEDIUM,
                    "VPN start failed (lockdown)",
                    "caller: $callerPkg, reason: ${e.message ?: "lockdown"}"
                )
                return
            }
        if (prepareVpnIntent == null) {
            Logger.i(LOG_TAG_VPN, "$TAG VPN is prepared, invoking start")
            try {
                VpnController.start(context)
                logAutomationEvent(
                    EventType.VPN_START,
                    Severity.LOW,
                    "VPN started via automation",
                    "caller: $callerPkg"
                )
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "$TAG err starting VPN via automation: ${e.message}", e)
                logAutomationEvent(
                    EventType.VPN_START,
                    Severity.HIGH,
                    "VPN start failed via automation",
                    "caller: $callerPkg, error: ${e.message}"
                )
            }
            return
        }
        Logger.w(LOG_TAG_VPN, "$TAG VPN consent required, cannot start via automation")
        logAutomationEvent(
            EventType.VPN_START,
            Severity.MEDIUM,
            "VPN start failed (permission required)",
            "caller: $callerPkg, reason: VPN consent not granted"
        )
    }

    @Suppress("DEPRECATION")
    private fun handleVpnStop(context: Context, callerPkg: String) {
        if (!VpnController.isOn()) {
            Logger.i(LOG_TAG_VPN, "$TAG VPN is not running, ignoring stop intent")
            logAutomationEvent(
                EventType.VPN_STOP,
                Severity.LOW,
                "VPN stop ignored (not running)",
                "caller: $callerPkg"
            )
            return
        }
        if (VpnController.isAlwaysOn(context)) {
            Logger.w(LOG_TAG_VPN, "$TAG VPN is always-on, ignoring stop intent")
            logAutomationEvent(
                EventType.VPN_STOP,
                Severity.MEDIUM,
                "VPN stop rejected (always-on)",
                "caller: $callerPkg, reason: always-on VPN active"
            )
            return
        }

        Logger.i(LOG_TAG_VPN, "$TAG VPN stopping")
        try {
            VpnController.stop("$STOP_REASON: caller=$callerPkg", context)
            logAutomationEvent(
                EventType.VPN_STOP,
                Severity.LOW,
                "VPN stopped via automation",
                "caller: $callerPkg"
            )
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "$TAG err stopping VPN via automation: ${e.message}", e)
            logAutomationEvent(
                EventType.VPN_STOP,
                Severity.HIGH,
                "VPN stop failed via automation",
                "caller: $callerPkg, error: ${e.message}"
            )
        }
    }

    internal fun extractDnsId(intent: Intent): String? {
        val extras = intent.extras
        if (extras != null && extras.containsKey(EXTRA_DNS_ID)) {
            @Suppress("DEPRECATION")
            return when (val raw = extras.get(EXTRA_DNS_ID)) {
                is String -> raw
                is Int -> raw.toString()
                is Long -> raw.toString()
                else -> raw?.toString()
            }
        }
        return intent.getStringExtra(EXTRA_DNS_ID)
    }

    private fun extractExtra(intent: Intent, key: String): Pair<Boolean, Any?> {
        val extras = intent.extras
        if (extras != null && extras.containsKey(key)) {
            @Suppress("DEPRECATION")
            return true to extras.get(key)
        }
        if (intent.hasExtra(key)) {
            return true to intent.getStringExtra(key)
        }
        return false to null
    }

    private fun resolveDnsCommands(context: Context): DnsCommands {
        dnsCommands?.let { return it }
        val appConfig = getKoin().get<AppConfig>()
        return DnsCommands(
            context = context.applicationContext,
            appConfig = appConfig,
            persistentState = persistentState,
            eventLogger = resolveEventLogger()
        )
    }

    private fun resolveEventLogger(): EventLogger? {
        return eventLogger ?: runCatching { getKoin().getOrNull<EventLogger>() }.getOrNull()
    }

    private fun logAutomationEvent(
        type: EventType,
        severity: Severity,
        message: String,
        details: String
    ) {
        resolveEventLogger()?.log(
            type = type,
            severity = severity,
            message = message,
            source = EventSource.AUTOMATION,
            userAction = false,
            details = details
        )
    }

    private fun wgOpLabel(action: String?): String {
        return when (action) {
            ACTION_WG_START -> "start"
            ACTION_WG_STOP -> "stop"
            ACTION_WG_PAUSE -> "pause"
            ACTION_WG_RESUME -> "resume"
            else -> "action"
        }
    }

    private fun getCallerPkg(context: Context, intent: Intent): String? {
        return callerResolver(context, intent)
    }

    internal fun defaultCallerResolver(context: Context, intent: Intent): String? {
        if (DEBUG) dumpIntent(intent)

        val senderExtra = intent.getStringExtra(EXTRA_SENDER)

        // Android 14 (API 34) and above: prefer the OS-provided sender identity. Some external
        // automation broadcasts do not carry it, so retain the sender extra as a compatibility
        // fallback for the allowlist check in onReceive (the extra is sender-controlled).
        if (isAtleastU()) {
            val uid = sentFromUid
            val pkg = sentFromPackage ?: if (uid != Process.INVALID_UID) {
                val pkgs = context.packageManager.getPackagesForUid(uid)
                if (pkgs.isNullOrEmpty()) {
                    null
                } else {
                    val allowed = persistentState.appTriggerPackages
                        .split(",")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toSet()
                    pkgs.firstOrNull { it in allowed } ?: pkgs.firstOrNull()
                }
            } else {
                null
            }
            if (pkg != null) {
                Logger.i(LOG_TAG_VPN, "$TAG caller from OS-provided identity: $pkg")
                return pkg
            }
            if (senderExtra != null) {
                Logger.w(
                    LOG_TAG_VPN,
                    "$TAG no OS-provided sender identity, using sender extra fallback " +
                        "(sender-controlled and spoofable): $senderExtra"
                )
            } else {
                Logger.w(LOG_TAG_VPN, "$TAG no OS-provided sender identity or sender extra")
            }
            return senderExtra
        }

        // below Android 14 there is no OS-provided broadcast sender identity; fall back to the
        // legacy "sender" extra convention (spoofable on this path, accepted for automation)
        if (senderExtra != null) {
            Logger.i(LOG_TAG_VPN, "$TAG caller from legacy extra: $senderExtra")
        }
        return senderExtra
    }

    fun dumpIntent(intent: Intent) {
        val sb = StringBuilder()
        sb.append("Intent content:\n")
        sb.append("Action: ${intent.action}\n")
        sb.append("Data: ${intent.data}\n")
        sb.append("Type: ${intent.type}\n")
        sb.append("Categories: ${intent.categories}\n")
        sb.append("Component: ${intent.component}\n")
        sb.append("Package: ${intent.`package`}\n")
        sb.append("Extra :${intent.getStringExtra(Intent.EXTRA_REFERRER)}\n")
        sb.append("Flags: ${intent.flags}\n")
        sb.append("Source bounds: ${intent.sourceBounds}\n")
        if (isAtleastT()) sb.append("Sender: ${intent.getStringExtra(Intent.EXTRA_PACKAGE_NAME)}\n")
        if (isAtleastU()) {
            sb.append("Sent from package: $sentFromPackage\n")
            sb.append("Sent from UID: $sentFromUid\n")
        }
        sb.append("Extras:\n")
        val extras = intent.extras
        if (extras == null) {
            sb.append("No extras\n")
            Logger.i(LOG_TAG_VPN, "$TAG $sb ")
            return
        }

        for (key in extras.keySet()) {
            @Suppress("DEPRECATION")
            sb.append("  $key -> ${extras.get(key)}\n")
        }

        Logger.i(LOG_TAG_VPN, "$TAG $sb")
    }
}
