package com.celzero.bravedns.tunnel

import android.app.KeyguardManager
import android.net.ConnectivityManager
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.data.ConnTrackerMetaData
import com.celzero.bravedns.database.ConnectionTracker
import com.celzero.bravedns.net.doh.Transaction
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.ConnectionMonitor
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.FirewallRuleset
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.service.LogActivityAggregator
import com.celzero.bravedns.service.LogActivityEvent
import com.celzero.bravedns.service.LogActivitySource
import com.celzero.bravedns.service.DnsLogTracker
import com.celzero.bravedns.service.NetLogTracker
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.ProxyManager.ID_WG_BASE
import com.celzero.bravedns.service.ProxyManager.isAnyUserSetProxy
import com.celzero.bravedns.service.TunFirewallManager
import com.celzero.bravedns.service.TunFlowManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.ui.bottomsheet.BlockFreeDnsModeBottomSheet
import com.celzero.bravedns.util.AndroidUidConfig
import com.celzero.bravedns.util.Constants.Companion.INVALID_UID
import com.celzero.bravedns.util.Constants.Companion.UID_EVERYBODY
import com.celzero.bravedns.util.FlightRecorder
import com.celzero.bravedns.util.KnownPorts
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.ResourceRecordTypes
import com.celzero.bravedns.util.Utilities.isAtleastR
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.DNSOpts
import com.celzero.firestack.backend.DNSSummary
import com.celzero.firestack.intra.Mark
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import kotlinx.coroutines.CoroutineScope
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.time.Duration

object TunDnsManager: KoinComponent {
    private const val TAG = "TunDnsManager"
    internal const val DNS_ERR_BURST_GRACE_MS = 15_000L
    internal const val DNS_ERR_BURST_THRESHOLD = 10
    internal const val DNS_ERR_BURST_WINDOW_MS = 30_000L

    // branch labels attached to [DnsDecision]; surfaced by the connection simulator ui
    internal const val BRANCH_CAPTIVE_PORTAL = "captive-portal"
    internal const val BRANCH_RETHINK_UID = "rethink-uid"
    internal const val BRANCH_FALLBACK = "unknown-mode-fallback"
    internal const val BRANCH_APP_TRUSTED = "app-trusted"
    internal const val BRANCH_APP_BLOCKED = "app-blocked"
    internal const val BRANCH_GLOBAL_TRUSTED = "global-trusted"
    internal const val BRANCH_GLOBAL_BLOCKED = "global-blocked"
    internal const val BRANCH_DEFAULT = "default"
    internal const val BRANCH_FORCE_BYPASS = "force-bypass"
    internal const val BRANCH_PROTECTED_UID = "protected-uid"
    internal const val BRANCH_NO_UID_BYPASS = "no-uid-bypass"
    internal const val BRANCH_NO_UID_TRUSTED = "no-uid-trusted"
    internal const val BRANCH_NO_UID_GLOBAL_BLOCK = "no-uid-global-block"
    internal const val BRANCH_NO_UID_UNKNOWN_BLOCK = "no-uid-unknown-block"
    internal const val BRANCH_NO_UID_DEFAULT = "no-uid-default"
    internal const val BRANCH_TEMP_ALLOWED = "temp-allowed"
    internal const val BRANCH_CONN_BLOCKED = "conn-blocked"
    internal const val BRANCH_BYPASS_DNS = "bypass-dns-firewall"
    internal const val BRANCH_APP_TRUSTED_DF = "app-trusted-df"
    internal const val BRANCH_APP_BLOCKED_DF = "app-blocked-df"
    internal const val BRANCH_GLOBAL_TRUSTED_DF = "global-trusted-df"
    internal const val BRANCH_DEFAULT_DF = "default-df"
    internal const val BRANCH_QTYPE_BLOCK = "qtype-block"

    internal const val BRANCH_UA_INVALID_UID = "upstream-invalid-uid"
    internal const val BRANCH_UA_CAPTIVE_PORTAL = "upstream-captive-portal"
    internal const val BRANCH_UA_PORT_RULE = "upstream-port-rule"
    internal const val BRANCH_UA_EMPTY_IPCSV = "upstream-empty-ipcsv"
    internal const val BRANCH_UA_DNS_MODE = "upstream-dns-mode"
    internal const val BRANCH_UA_FIXED_TRANSPORT = "upstream-fixed-transport"
    internal const val BRANCH_UA_UNKNOWN_APP = "upstream-unknown-app"
    internal const val BRANCH_UA_FIREWALL_BLOCKED = "upstream-firewall-blocked"
    internal const val BRANCH_UA_ISOLATE_TRUSTED = "upstream-isolate-trusted"
    internal const val BRANCH_UA_BYPASS = "upstream-bypass"
    internal const val BRANCH_UA_NO_ACTION = "upstream-no-action"

    enum class UpstreamAction { KEEP_PREVIOUS, BLOCK, BYPASS }

    // structured result of the upstream-answer stage: keep the previously returned dns
    // options, block them, or swap in bypass transports. the live onUpstreamAnswer path
    // converts this to DNSOpts; the connection simulator consumes it as-is
    data class UpstreamDecision(
        val action: UpstreamAction,
        val branch: String,
        val rule: FirewallRuleset? = null,
        // bypass transports (BYPASS only), raw (no cache prefix, no proxy ids)
        val tid: Pair<String, String> = Pair("", ""),
        val pidcsv: String = "",
        // BYPASS: reuse the received transports as-is (no bypass transport needed)
        val sameTid: Boolean = false
    )

    data class DnsParams(
        val origin: String,
        val uidStr: String?,
        val fqdn: String,
        val qtype: Long,
        val isLockdown: Boolean,
        val ssid: String?,
        val isIfaceCellular: Boolean,
        val isCaptivePortal: Boolean = false,
        val fid: String = "",
        val isWifiActive: Boolean = !isIfaceCellular,
        val hasActiveNetwork: Boolean = true
    )

    // structured result of the dns-stage decision: transport id(s) and the local-blocklist
    // bypass flag, tagged with the branch that produced it. the live onQuery path converts
    // this to DNSOpts via [toNsOpts]; the connection simulator consumes it as-is
    data class DnsDecision(
        val uid: Int,
        val tid: Pair<String, String>,
        val domain: String,
        val noblock: Boolean,
        val isIfaceCellular: Boolean,
        val ssid: String?,
        val branch: String,
        val qtypeBlocked: Boolean = false,
        val isWifiActive: Boolean = !isIfaceCellular,
        val hasActiveNetwork: Boolean = true,
        val rule: FirewallRuleset? = null
    )

    data class UpstreamAnswerParams(
        val scope: CoroutineScope,
        val id: String,
        val smm: DNSSummary,
        val rcvdDnsOpts: DNSOpts,
        val ipcsv: String,
        val isLockdown: Boolean,
        val isDeviceLocked: Boolean,
        val underlyingNetworks: ConnectionMonitor.UnderlyingNetworks?,
        val keyguardManager: KeyguardManager?,
        val connectivityManager: ConnectivityManager,
        val accessibilityServiceFunctional: Boolean,
        val isSpecialApp: suspend (Int) -> Boolean,
        val isConnectionMetered: (String) -> Boolean,
        val determineProxyDetails: suspend (ConnTrackerMetaData, Boolean, Boolean) -> Mark,
        val onDeviceLocked: (() -> Unit)?,
        val onAccessibilityFailure: (() -> Unit)?,
        val isCaptivePortal: Boolean,
        val fid: String = ""
    )

    private val persistentState by inject<PersistentState>()
    private val appConfig by inject<AppConfig>()
    private val netLogTracker by inject<NetLogTracker>()
    private val activityAggregator by inject<LogActivityAggregator>()

    private val rethinkUid = android.os.Process.myUid()

    // marks whether the uid is included in the dns requests. universal firewall rules are enforced
    // only when this flag is true, ensuring unknown app DNS requests are blocked and avoiding
    // issues when Android omits uid in dns requests
    private var isUidPresentInAnyDnsRequest: Boolean = false

    // used to store the dns-filter decision (firewall rule id) taken during query or
    // upstream-answer evaluation, keyed by the dns query's flow id (fid). consumed when
    // the dns log row is persisted (onResponse -> processDnsLog) so the dns log ui can
    // show the exact block/allow reason; unconsumed entries expire on their own
    private val trackedDnsFilterReasons: Cache<String, String> =
        CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(300))
            .build()

    // gomobile's DNSOpts() constructor invokes native seq code which cannot run under JVM
    // (Robolectric) tests; the constructor itself NPEs and cannot be intercepted by a shadow or
    // mockkConstructor. Indirection lets tests supply a relaxed mock while production uses the
    // real constructor.
    @Volatile
    private var dnsOptsFactory: () -> DNSOpts = ::DNSOpts

    fun setDnsOptsFactoryForTest(factory: () -> DNSOpts) {
        dnsOptsFactory = factory
    }

    private fun logv(msg: String) {
        Logger.v(LOG_TAG_VPN, "$TAG $msg")
    }

    private fun logd(msg: String) {
        Logger.d(LOG_TAG_VPN, "$TAG $msg")
    }

    private fun log(msg: String) {
        Logger.i(LOG_TAG_VPN, "$TAG $msg")
    }

    private fun logw(msg: String) {
        Logger.w(LOG_TAG_VPN, "$TAG $msg")
    }

    private fun loge(msg: String, e: Exception? = null) {
        Logger.e(LOG_TAG_VPN, "$TAG $msg", e)
    }

    private fun getUid(uidStr: String, fid: String): Int {
        // TODO: if uid is received, then make sure Rethink uid always returns Default as transport
        var uid: Int = INVALID_UID
        try {
            uid = when (uidStr) {
                rethinkUid.toString() -> {
                    rethinkUid
                }

                else -> {
                    uidStr.toInt()
                }
            }
        } catch (_: NumberFormatException) {
            logw("onQuery: fid: $fid, invalid uid: $uidStr, using default $uid")
        }
        return uid
    }

    suspend fun handleOnQuery(d: DnsParams): DNSOpts {
        return decideQuery(d).toNsOpts(d.fid)
    }

    // dry-run entry: resolves the dns-stage decision for the given params without
    // constructing DNSOpts; shared by the live onQuery path and the connection simulator
    internal suspend fun decideQuery(d: DnsParams): DnsDecision {
        // uid: $uid
        logd("onQuery: fid: ${d.fid}, rcvd params: $d")

        val uid = getUid(d.uidStr.orEmpty(), d.fid)
        val rinr = persistentState.routeRethinkInRethink
        val appMode = appConfig.getBraveMode()

        // when the active network is behind a captive portal, route every query to the system
        // dns and bypass local blocklists so the portal's sign-in flow can resolve; the mode
        // ends once the network is validated (captive-portal capability cleared), at which
        // point queries resume on the user-configured transport. firewall and qtype rules
        // continue to apply (see checkUserAllowedDnsQtypes below)
        if (d.isCaptivePortal) {
            logw("onQuery: fid: ${d.fid}, captive portal active, routing ${d.fqdn} to system dns")
            val r = makeDecision(uid, Pair(Backend.System, ""), d.fqdn, true, d.isIfaceCellular, d.ssid, BRANCH_CAPTIVE_PORTAL, d.isWifiActive, d.hasActiveNetwork)
            return checkUserAllowedDnsQtypes(r, d.qtype, d.fid)
        }

        logd("onQuery: fid: ${d.fid}, appConfig.getBraveMode for ${d.fqdn}")
        if (appMode.isDnsMode()) {
            val r = getTransportIdForDnsMode(uid, d.fqdn, rinr, d.isLockdown, d.isIfaceCellular, d.ssid, d.fid, d.isWifiActive, d.hasActiveNetwork)
            logd("onQuery: fid: ${d.fid}, getTransportIdForDnsMode for ${d.fqdn}, decision: $r")
            return checkUserAllowedDnsQtypes(r, d.qtype, d.fid)
        }

        if (appMode.isDnsFirewallMode()) {
            val r = getTransportIdForDnsFirewallMode(uid, d.fqdn, d.origin, rinr = rinr, isLockdown = d.isLockdown, isIfaceCellular = d.isIfaceCellular, ssid = d.ssid, fid = d.fid, isWifiActive = d.isWifiActive, hasActiveNetwork = d.hasActiveNetwork)
            logd("onQuery: fid: ${d.fid}, getTransportIdForDnsFirewallMode for ${d.fqdn}, decision: $r")
            return checkUserAllowedDnsQtypes(r, d.qtype, d.fid)
        }

        val smartDnsEnabled = appConfig.isSmartDnsEnabled()
        logd("onQuery: fid: ${d.fid}, appConfig.isSmartDnsEnabled for ${d.fqdn}")
        val tid = if (smartDnsEnabled) {
            Backend.Plus
        } else {
            Backend.Preferred
        }
        val r = makeDecision(uid, Pair(tid, ""), d.fqdn, false, d.isIfaceCellular, d.ssid, BRANCH_FALLBACK, d.isWifiActive, d.hasActiveNetwork) // should not reach here
        logd("onQuery: fid: ${d.fid}, makeDecision (fallback) for ${d.fqdn}, decision: $r")
        loge("onQuery: fid: ${d.fid}, unknown mode ${appMode}, ${d.fqdn}, returning $r")
        return checkUserAllowedDnsQtypes(r, d.qtype, d.fid)
    }

    // function to decide the dns-stage decision on Dns only mode
    private suspend fun getTransportIdForDnsMode(uid: Int, fqdn: String, rinr: Boolean, isLockdown: Boolean, isIfaceCellular: Boolean, ssid: String?, fid: String, isWifiActive: Boolean = !isIfaceCellular, hasActiveNetwork: Boolean = true): DnsDecision {
        val tid = determineDnsTransportIdForDnsMode(isLockdown)
        logd("onQuery: fid: $fid, determineDnsTransportIdForDnsMode for $fqdn")

        if (uid == rethinkUid && !rinr) {
            val r = makeDecision(uid, tid, fqdn, false, isIfaceCellular, ssid, BRANCH_RETHINK_UID, isWifiActive, hasActiveNetwork)
            logd("onQuery: fid: $fid, makeDecision(rethink) for $fqdn, return $r")
            return r
        }

        if (uid != INVALID_UID) {
            val appDomainRule = DomainRulesManager.getAggregatedDomainRule(fqdn, uid).first
            logd("onQuery: fid: $fid, getDomainRule($fqdn, uid=$uid) for $fqdn")
            when (appDomainRule) {
                DomainRulesManager.Status.TRUST -> {
                    // bypass transports let trusted domains recover when the preferred
                    // transport blocks upstream; dns mode has no onUpstreamAnswer recovery
                    val opts = makeDecision(uid, getTransportIdToBypass(tid, isLockdown, fid), fqdn, true, isIfaceCellular, ssid, BRANCH_APP_TRUSTED, isWifiActive, hasActiveNetwork)
                    logd("onQuery: fid: $fid, makeDecision(app-trusted) for $fqdn")
                    return opts
                }
                DomainRulesManager.Status.BLOCK -> {
                    val opts = makeDecision(uid, Pair(Backend.BlockAll, ""), fqdn, false, isIfaceCellular, ssid, BRANCH_APP_BLOCKED, isWifiActive, hasActiveNetwork, rule = FirewallRuleset.RULE2E)
                    logd("onQuery: fid: $fid, makeDecision(app-blocked) for $fqdn")
                    return opts
                }
                DomainRulesManager.Status.NONE -> {}
            }
        }

        // check for global domain rules
        val globalDomainRule = DomainRulesManager.getAggregatedDomainRule(fqdn, UID_EVERYBODY).first
        logd("onQuery: fid: $fid, getDomainRule($fqdn, UID_EVERYBODY) for $fqdn: ${globalDomainRule.name}")
        when (globalDomainRule) {
            DomainRulesManager.Status.TRUST -> {
                val opts = makeDecision(uid, getTransportIdToBypass(tid, isLockdown, fid), fqdn, true, isIfaceCellular, ssid, BRANCH_GLOBAL_TRUSTED, isWifiActive, hasActiveNetwork)
                logd("onQuery: fid: $fid, makeDecision(global-trusted) for $fqdn")
                return opts
            }

            DomainRulesManager.Status.BLOCK -> {
                val r = makeDecision(uid, Pair(Backend.BlockAll, ""), fqdn, false, isIfaceCellular, ssid, BRANCH_GLOBAL_BLOCKED, isWifiActive, hasActiveNetwork, rule = FirewallRuleset.RULE2H)
                logd("onQuery: fid: $fid, makeDecision(global-blocked) for $fqdn, return $r")
                return r
            }

            DomainRulesManager.Status.NONE -> {}
        }

        val r = makeDecision(uid, tid, fqdn, false, isIfaceCellular, ssid, BRANCH_DEFAULT, isWifiActive, hasActiveNetwork)
        logd("onQuery: fid: $fid, makeDecision for $fqdn, return $r")
        return r
    }

    // function to decide which transport id to return on DnsFirewall mode
    // Note: Now the trusted rules will be using the same transport id similar to the normal
    // queries, the decision to resolve the query will be based on the answer returned from the
    // upstream dns server. If the query is resolved by the upstream dns server, then there will be
    // no dns leak for the queries, but if it is blocked by upstream server then the unblock can be
    // done for that particular query in onUpstreamAnswer based on the fqdn and uid, so that we can
    // avoid the possibility of dns leak for the trusted queries / app which is set to bypass
    // dns + firewall rule
    private suspend fun getTransportIdForDnsFirewallMode(uid: Int, fqdn: String, origin: String?, rinr: Boolean, isLockdown: Boolean, isIfaceCellular: Boolean, ssid: String?, fid: String, isWifiActive: Boolean = !isIfaceCellular, hasActiveNetwork: Boolean = true): DnsDecision {
        val tid = determineDnsTransportIdForDFMode(uid, fqdn, origin, isLockdown, isIfaceCellular, ssid, fid, isWifiActive, hasActiveNetwork)
        val forceBypassLocalBlocklists = VpnController.isAppPaused() && isLockdown

        if (uid == rethinkUid && !rinr) {
            val opts = makeDecision(uid, tid, fqdn, true, isIfaceCellular, ssid, BRANCH_RETHINK_UID, isWifiActive, hasActiveNetwork)
            logd("onQuery: fid: $fid, makeDecision(rethink-df) for $fqdn")
            return opts
        }
        if (forceBypassLocalBlocklists) {
            val opts = makeDecision(uid, tid, fqdn, true, isIfaceCellular, ssid, BRANCH_FORCE_BYPASS, isWifiActive, hasActiveNetwork)
            logd("onQuery: fid: $fid, makeDecision(force-bypass) for $fqdn")
            return opts
        }

        // skip applying rules for system components (DNS and ANDROID) on Android 11 and below,
        // as we cannot determine the actual app from which the request originated when split dns
        // is disabled. However, when split dns is enabled, advanced dns filtering will also be
        // enabled on Android 11 and below, allowing Rethink to determine the actual requesting app.
        // In that case, we can apply the app-specific rules.
        val isProtectedUid = uid == AndroidUidConfig.ANDROID.uid || uid == AndroidUidConfig.DNS.uid || uid == rethinkUid
        if (isAtleastR() && isProtectedUid && !persistentState.splitDns) {
            val opts = makeDecision(uid, tid, fqdn, false, isIfaceCellular, ssid, BRANCH_PROTECTED_UID, isWifiActive, hasActiveNetwork)
            logd("onQuery: fid: $fid, makeDecision(protected-uid) for $fqdn")
            return opts
        }

        if (uid == INVALID_UID) {
            val anyAppBypass = FirewallManager.isAnyAppBypassesDns()
            logd("onQuery: fid: $fid, FirewallManager.isAnyAppBypassesDns for $fqdn")
            if (anyAppBypass) {
                val opts = makeDecision(uid, transportIdsAlg(tid), fqdn, true, isIfaceCellular, ssid, BRANCH_NO_UID_BYPASS, isWifiActive, hasActiveNetwork)
                logd("onQuery: fid: $fid, makeDecision(no-uid-bypass) for $fqdn")
                return opts
            }
            val domainTrusted = DomainRulesManager.isDomainTrusted(fqdn)
            logd("onQuery: fid: $fid, DomainRulesManager.isDomainTrusted for $fqdn")
            if (domainTrusted) {
                val opts = makeDecision(uid, transportIdsAlg(tid), fqdn, true, isIfaceCellular, ssid, BRANCH_NO_UID_TRUSTED, isWifiActive, hasActiveNetwork)
                logd("onQuery: fid: $fid, makeDecision(no-uid-trusted) for $fqdn")
                return opts
            }
            val globalBlock = DomainRulesManager.getAggregatedDomainRule(fqdn, UID_EVERYBODY).first == DomainRulesManager.Status.BLOCK
            logd("onQuery: fid: $fid, getDomainRule(UID_EVERYBODY) for $fqdn")
            if (globalBlock) {
                val opts = makeDecision(uid, Pair(Backend.BlockAll, ""), fqdn, false, isIfaceCellular, ssid, BRANCH_NO_UID_GLOBAL_BLOCK, isWifiActive, hasActiveNetwork, rule = FirewallRuleset.RULE2H)
                logd("onQuery: fid: $fid, makeDecision(no-uid-global-block) for $fqdn")
                return opts
            }
            if (isUidPresentInAnyDnsRequest && persistentState.getBlockUnknownConnections()) {
                val opts = makeDecision(uid, Pair(Backend.BlockAll, ""), fqdn, false, isIfaceCellular, ssid, BRANCH_NO_UID_UNKNOWN_BLOCK, isWifiActive, hasActiveNetwork, rule = FirewallRuleset.RULE5)
                logd("onQuery: fid: $fid, makeDecision(no-uid-unknown-block) for $fqdn")
                return opts
            }
            val opts = makeDecision(uid, tid, fqdn, false, isIfaceCellular, ssid, BRANCH_NO_UID_DEFAULT, isWifiActive, hasActiveNetwork)
            logd("onQuery: fid: $fid, makeDecision(no-uid-default) for $fqdn")
            return opts
        } else {
            if (!isUidPresentInAnyDnsRequest && uid != AndroidUidConfig.DNS.uid) {
                isUidPresentInAnyDnsRequest = true
                logv("onQuery: fid: $fid, uid present in dns request")
            }
            val isTempAllowed = FirewallManager.isTempAllowed(uid)
            logd("onQuery: fid: $fid, FirewallManager.isTempAllowed for $fqdn")
            if (isTempAllowed) {
                val opts = makeDecision(uid, tid, fqdn, true, isIfaceCellular, ssid, BRANCH_TEMP_ALLOWED, isWifiActive, hasActiveNetwork)
                logd("onQuery: fid: $fid, makeDecision(temp-allowed) for $fqdn")
                return opts
            }
            val connectionStatus = FirewallManager.connectionStatus(uid)
            logd("onQuery: fid: $fid, FirewallManager.connectionStatus for $fqdn")
            if (connectionStatus.blocked()) {
                val opts = makeDecision(uid, Pair(Backend.BlockAll, ""), fqdn, false, isIfaceCellular, ssid, BRANCH_CONN_BLOCKED, isWifiActive, hasActiveNetwork, rule = FirewallRuleset.RULE1)
                logd("onQuery: fid: $fid, makeDecision(conn-blocked) for $fqdn")
                return opts
            }

            val appStatus = FirewallManager.appStatus(uid)
            logd("onQuery: fid: $fid, FirewallManager.appStatus for $fqdn")
            if (appStatus.bypassDnsFirewall()) {
                val opts = makeDecision(uid, tid, fqdn, true, isIfaceCellular, ssid, BRANCH_BYPASS_DNS, isWifiActive, hasActiveNetwork)
                logd("onQuery: fid: $fid, makeDecision(bypass-dns) for $fqdn")
                return opts
            }

            val appDomainRule = DomainRulesManager.getAggregatedDomainRule(fqdn, uid).first
            logd("onQuery: fid: $fid, getDomainRule($fqdn, uid=$uid) for $fqdn")
            when (appDomainRule) {
                DomainRulesManager.Status.TRUST -> {
                    val opts = makeDecision(uid, tid, fqdn, true, isIfaceCellular, ssid, BRANCH_APP_TRUSTED_DF, isWifiActive, hasActiveNetwork)
                    logd("onQuery: fid: $fid, makeDecision(app-trusted-df) for $fqdn")
                    return opts
                }
                DomainRulesManager.Status.BLOCK -> {
                    val opts = makeDecision(uid, Pair(Backend.BlockAll, ""), fqdn, false, isIfaceCellular, ssid, BRANCH_APP_BLOCKED_DF, isWifiActive, hasActiveNetwork, rule = FirewallRuleset.RULE2E)
                    logd("onQuery: fid: $fid, makeDecision(app-blocked-df) for $fqdn")
                    return opts
                }
                DomainRulesManager.Status.NONE -> {}
            }

            // global trusted domains need to send noBlock as true
            val skipGlobalRules = false
            if (!skipGlobalRules) {
                val globalDomainRule = DomainRulesManager.getAggregatedDomainRule(fqdn, UID_EVERYBODY).first
                logd("onQuery: fid: $fid, getDomainRule($fqdn, UID_EVERYBODY) for $fqdn")
                when (globalDomainRule) {
                    DomainRulesManager.Status.TRUST -> {
                        val opts = makeDecision(uid, tid, fqdn, true, isIfaceCellular, ssid, BRANCH_GLOBAL_TRUSTED_DF, isWifiActive, hasActiveNetwork)
                        logd("onQuery: fid: $fid, makeDecision(global-trusted-df) for $fqdn")
                        return opts
                    }

                    DomainRulesManager.Status.BLOCK -> {} // taken care in onUpstreamAnswer

                    DomainRulesManager.Status.NONE -> {}
                }
            }

            val opts = makeDecision(uid, tid, fqdn, false, isIfaceCellular, ssid, BRANCH_DEFAULT_DF, isWifiActive, hasActiveNetwork)
            logd("onQuery: fid: $fid, makeDecision(default-df) for $fqdn")
            return opts
        }
    }

    private fun determineDnsTransportIdForDnsMode(isLockdown: Boolean): Pair<String, String> {
        val tid = if (appConfig.isSystemDns() || (VpnController.isAppPaused() && isLockdown)) {
            // in vpn-lockdown mode+appPause , use system dns if the app is paused to mimic
            // as if the apps are excluded from vpn
            Backend.System
        } else if (appConfig.isSmartDnsEnabled()) {
            // if smart dns is enabled, use plus transport id
            Backend.Plus
        } else {
            Backend.Preferred
        }
        return Pair(tid, "")
    }

    private suspend fun determineDnsTransportIdForDFMode(uid: Int, domain: String, origin: String?, isLockdown: Boolean, isIfaceCellular: Boolean, ssid: String?, fid: String, isWifiActive: Boolean = !isIfaceCellular, hasActiveNetwork: Boolean = true): Pair<String, String> {
        val isOriginInternal = origin.equals(Backend.OriginInternal)
        val globalProxyLockdown = persistentState.wgGlobalLockdown
        if (uid == rethinkUid && isOriginInternal) {
            logd("(onQuery) fid: $fid, rethink's uid using default")
            return Pair(Backend.Default, "")
        }

        val defaultTid =
            if (appConfig.isSystemDns() || (VpnController.isAppPaused() && isLockdown)) {
                // in vpn-lockdown mode+appPause , use system dns if the app is paused to mimic
                // as if the apps are excluded from vpn
                Backend.System
            } else if (appConfig.isSmartDnsEnabled()) {
                // if smart dns is enabled, use plus transport id
                Backend.Plus
            } else {
                Backend.Preferred
            }

        val fallbackTid = if (globalProxyLockdown) {
            Backend.BlockAll
        } else {
            defaultTid
        }

        if ((uid == INVALID_UID || uid == AndroidUidConfig.ANDROID.uid || uid == AndroidUidConfig.DNS.uid) && !isOriginInternal) {
            val tid = if (FirewallManager.isAppExcludedFromProxy(uid)) {
                fallbackTid
            } else {
                val oneWgId = WireguardManager.getOneWireGuardProxyId()
                if (oneWgId != null) {
                    ID_WG_BASE + oneWgId
                } else {
                    defaultTid
                }
            }
            return if (persistentState.splitDns) {
                // in case of split dns, append Fixed to the tid when there is no uid
                // this synthesizes A/AAAA from a single fixed IP
                logd("(onQuery) fid: $fid, split dns for uid: $uid, returning $tid,Fixed")
                Pair(tid, Backend.Fixed)
            } else {
                logd("(onQuery) fid: $fid, no split dns for uid: $uid, returning $tid")
                Pair(tid, "")
            }
        } else {
            if (FirewallManager.isAppExcludedFromProxy(uid)) {
                logd("(onQuery) fid: $fid, app excluded from proxy, returning $fallbackTid, global-proxy-lockdown? $globalProxyLockdown")
                return Pair(fallbackTid, "")
            }
            val oneWgId = WireguardManager.getOneWireGuardProxyId()
            if (oneWgId != null) {
                logd("(onQuery) fid: $fid, one wg found, returning ${ID_WG_BASE + oneWgId}")
                return Pair(ID_WG_BASE + oneWgId, "")
            }
            if (!persistentState.splitDns) {
                logd("(onQuery) fid: $fid, no split dns, using $defaultTid")
                return Pair(defaultTid, "")
            }
            val usesCellularNw = isIfaceCellular
            // only when there is an uid, we need to calculate wireguard ids
            // gives all the possible wgs for the app regardless of usesMobileNetwork
            val ssid = ssid ?: ""
            val rpnIds = if (RpnProxyManager.isRpnActive()) RpnProxyManager.getAllPossibleConfigIdsForApp(uid, ip = "", port = 0, domain, usesCellularNw, ssid, isWifiActive = isWifiActive, hasActiveNetwork = hasActiveNetwork) else emptyList()
            val defTid = if (rpnIds.isNotEmpty()) "" else defaultTid
            val wgIds = WireguardManager.getAllPossibleConfigIdsForApp(uid, ip = "", port = 0, domain, usesCellularNw, ssid, defTid, isWifiActive = isWifiActive, hasActiveNetwork = hasActiveNetwork)
            val updatedRpnIds = rpnIds.map { if (it == Backend.Block) Backend.BlockAll else it }.distinct()
            val updatedWgIds = wgIds.map { if (it == Backend.Block) Backend.BlockAll else it }.distinct()

            logv("(onQuery) fid: $fid, wg ids($updatedWgIds), rpn id($updatedRpnIds) found for uid: $uid")
            val combinedIds = updatedRpnIds + updatedWgIds
            val wgRpnIds = combinedIds.joinToString(",")
            val rpnOrWgOrDefaultTid =
                if (combinedIds.any { it == Backend.BlockAll }) {
                    logd("(onQuery) fid: $fid, proxy block rule present, return BlockAll for uid: $uid")
                    Backend.BlockAll
                } else if (combinedIds.isNotEmpty() && isAnyWgOrRpnDns(combinedIds)) {
                    logd("(onQuery-pid) fid: $fid, wg/rpn ids($wgRpnIds) found for uid: $uid")
                    wgRpnIds
                } else if (globalProxyLockdown && persistentState.proxyDns && isAppRoutedByLocalProxy(uid)) {
                    logd("(onQuery) fid: $fid, local proxy routes uid: $uid under global-proxy-lockdown, return $defaultTid")
                    defaultTid
                } else {
                    logd("(onQuery) fid: $fid, no wg/rpn found, return $fallbackTid, global-proxy-lockdown? $globalProxyLockdown")
                    fallbackTid
                }
            logd("(onQuery) fid: $fid, dns ids($rpnOrWgOrDefaultTid) found for uid: $uid")
            return Pair(rpnOrWgOrDefaultTid, "")
        }
    }

    private suspend fun isAppRoutedByLocalProxy(uid: Int): Boolean {
        val pkgName = FirewallManager.getAppInfoByUid(uid)?.packageName.orEmpty()
        val appMappedPids = ProxyManager.getProxyIdsForApp(uid)
        val s5Ep = if (appConfig.isCustomSocks5Enabled()) appConfig.getSocks5ProxyDetails() else null
        val httpEp = if (appConfig.isCustomHttpProxyEnabled()) appConfig.getHttpProxyDetails() else null
        val s5Fwdr = s5Ep?.proxyAppName
        val httpFwdr = httpEp?.proxyAppName
        val activeS5Pid = s5Ep?.id?.takeIf { it > 0 }?.let { ProxyManager.s5ProxyId(it) }
        val activeHttpPid = httpEp?.id?.takeIf { it > 0 }?.let { ProxyManager.httpProxyId(it) }
        val viaS5 =
            appConfig.isCustomSocks5Enabled() &&
                (pkgName.isEmpty() || s5Fwdr != pkgName) &&
                ((activeS5Pid != null && activeS5Pid in appMappedPids) ||
                    ProxyManager.isAppRoutedViaSocks5(uid) ||
                    ProxyManager.ID_S5_BASE in appMappedPids ||
                    appConfig.isCustomSocks5AllApps())
        val viaHttp =
            appConfig.isCustomHttpProxyEnabled() &&
                (pkgName.isEmpty() || httpFwdr != pkgName) &&
                ((activeHttpPid != null && activeHttpPid in appMappedPids) ||
                    ProxyManager.isAppRoutedViaHttp(uid) ||
                    ProxyManager.ID_HTTP_BASE in appMappedPids ||
                    appConfig.isCustomHttpAllApps())
        val viaOrbot =
            appConfig.isOrbotProxyEnabled() &&
                pkgName != com.celzero.bravedns.util.OrbotHelper.ORBOT_PACKAGE_NAME &&
                (pkgName.isEmpty() || appConfig.getConnectedOrbotProxy()?.proxyAppName != pkgName) &&
                (ProxyManager.isAppRoutedViaOrbot(uid) ||
                    ProxyManager.ID_ORBOT_BASE in appMappedPids)
        return viaS5 || viaHttp || viaOrbot
    }

    private fun isAlreadyBlocked(tidcsv: String): Boolean {
        if (tidcsv.isBlank()) return false
        return tidcsv.split(",").any { token ->
            val transport = token.split(":").firstOrNull()?.removePrefix(Backend.CT)
            transport == Backend.BlockAll || transport == Backend.Block
        }
    }

    private suspend fun checkUserAllowedDnsQtypes(result: DnsDecision, qtype: Long, fid: String): DnsDecision {
        if (isAlreadyBlocked(result.tid.first)) {
            logd("onQuery: fid: $fid, [checkUserAllowedDnsQtypes] already blocked for ${result.domain}")
            return result
        }
        val allowedTypes = persistentState.getAllowedDnsRecordTypesAsEnum()
        if (ResourceRecordTypes.isQtypeAllowed(qtype.toInt(), allowedTypes)) {
            logd("onQuery: fid: $fid, [checkUserAllowedDnsQtypes] qtype allowed for ${result.domain}")
            return result
        } else {
            val r = makeDecision(result.uid, Pair(Backend.BlockAll, ""), result.domain, false, result.isIfaceCellular, result.ssid, BRANCH_QTYPE_BLOCK, result.isWifiActive, result.hasActiveNetwork)
            logd("onQuery: fid: $fid, [checkUserAllowedDnsQtypes] qtype blocked for ${result.domain}, qtype: $qtype")
            return r.copy(qtypeBlocked = true)
        }
    }

    private suspend fun makeDecision(
        uid: Int,
        tid: Pair<String, String>,
        domain: String,
        bypassLocalBlocklists: Boolean = false,
        isIfaceCellular: Boolean,
        ssid: String?,
        branch: String,
        isWifiActive: Boolean = !isIfaceCellular,
        hasActiveNetwork: Boolean = true,
        rule: FirewallRuleset? = null
    ): DnsDecision {
        return DnsDecision(uid, tid, domain, bypassLocalBlocklists, isIfaceCellular, ssid, branch, isWifiActive = isWifiActive, hasActiveNetwork = hasActiveNetwork, rule = rule)
    }

    internal suspend fun decisionToDnsOpts(decision: DnsDecision): DNSOpts {
        return decision.toNsOpts("")
    }

    private suspend fun DnsDecision.toNsOpts(fid: String): DNSOpts {
        val opts = DNSOpts()
        opts.uid = uid.toString()
        opts.ipcsv = "" // as of now, no suggested ips
        val tidCsv = tid.first.split(",").joinToString(",") { appendDnsCacheIfNeeded(it) }
        val secCsv = if (tid.second.isNotEmpty()) tid.second.split(",").joinToString(",") { appendDnsCacheIfNeeded(it) } else ""

        // if (uid == rethinkUid && !rinr) { opts.pidcsv = Backend.Base }
        // firestack is already expected to bypass proxies for rethink uid when rinr is false
        // for rethink over origin internal case, no matter what the proxyId is set, if the
        // transport is set to default in that case, the proxyId will be ignored in firestack
        val pidcsv = if (appConfig.getBraveMode().isDnsMode()) {
            Backend.Base
        } else {
            proxyIdForOnQuery(uid, domain, isIfaceCellular, ssid, fid, isWifiActive, hasActiveNetwork)
        }

        val effectiveRule = when {
            rule != null -> rule
            !qtypeBlocked && (isAlreadyBlocked(tid.first) || pidcsv == Backend.Block || pidcsv == Backend.BlockAll) ->
                FirewallRuleset.RULE17
            else -> null
        }
        if (effectiveRule != null) {
            trackDnsFilterReason(fid, effectiveRule.id)
        }

        opts.tidcsv =  buildTidCsv(tidCsv, pidcsv)
        opts.tidseccsv = buildTidCsv(secCsv, pidcsv)
        opts.noblock = noblock
        log("onQuery: fid: $fid, for $uid, $domain, returning $opts")
        return opts
    }

    private fun buildTidCsv(csv: String, pidcsv: String): String {
        if (csv.isBlank()) return ""
        val proxyIds = pidcsv.split(",")
        return csv.split(",").joinToString(",") { id ->
            val pids = if (isAnyUserSetProxy(id)) {
                proxyIds.filter(ProxyManager::isLocalProxy).joinToString(":")
            } else {
                proxyIds.joinToString(":")
            }

            if (pids.isEmpty()) id else "$id:$pids"
        }
    }

    private fun transportIdsAlg(preferredId: Pair<String, String>): Pair<String, String> {
        if (!persistentState.enableDnsAlg) {
            // if dns alg is not enabled, then return the preferred id as it is, no need to append
            // BlockFree, only alg needs ip address mapping which is why we use BlockFree transport
            return preferredId
        }
        if (persistentState.splitDns) {
            // case when splitDns is true, then tid will already be appended with Fixed
            // so no need to append BlockFree again
            return preferredId // ex: CT+Preferred,Fixed
        }
        // case when userPreferredId is Alg, then return BlockFree + tid
        // tid can be System / ProxyId / Preferred
        return if (isRethinkDnsEnabled()) {
            val tr1 = Backend.BlockFree
            val tr2 = preferredId.first // ideally, it should be Preferred
            val p = Pair(tr1, tr2)
            p
        } else {
            preferredId
        }
    }

    private fun isRethinkDnsEnabled(): Boolean {
        return appConfig.isRethinkDnsConnected() && !WireguardManager.oneWireGuardEnabled()
    }

    private fun canUseDnsCacheOnTransportId(userPreferredId: String): Boolean {
        // if userPreferredId is Dnsx.BlockAll, Alg then don't need to append CT
        return persistentState.enableDnsCache && userPreferredId != Backend.BlockAll
    }

    private suspend fun proxyIdForOnQuery(uid: Int, domain: String, isIfaceCellular: Boolean, ssid: String?, fid: String, isWifiActive: Boolean = !isIfaceCellular, hasActiveNetwork: Boolean = true): String {
        // NOTE: when the transport id is set to default/Auto then the proxyId are ignored
        // in tunnel. so no need to set the proxyId in that case, as of now we are not
        // handling the case when the transport id is set to default/Auto. the proxyId
        // calculation is done
        // TODO: check if the transport id is set to default/Auto, then return empty string/base

        val defaultProxy = Backend.Base

        val isGlobalProxyLockdown = persistentState.wgGlobalLockdown
        val fallbackProxy = if (isGlobalProxyLockdown) Backend.Block else defaultProxy
        val pkgName = FirewallManager.getAppInfoByUid(uid)?.packageName ?: ""

        // NOTE: no need to handle the rethink Uid and rinr in here, if the default is selected
        // as transport id then the proxy id is not considered in go. All other cases rethink
        // will be treated as any other app.

        // proxies are used only in dns-firewall mode
        if (!appConfig.getBraveMode().isDnsFirewallMode()) {
            logd("(onQuery-pid) fid: $fid, not in dns-firewall mode")
            return defaultProxy
        }

        // user setting to disable proxy dns
        if (!persistentState.proxyDns) {
            logd("(onQuery-pid) fid: $fid, proxyDns is disabled, return $fallbackProxy, global-proxy-lockdown? $isGlobalProxyLockdown")
            return fallbackProxy
        }

        if (FirewallManager.isAppExcludedFromProxy(uid)) {
            logd("(onQuery-pid) fid: $fid, app excluded from proxy, return $fallbackProxy, global-proxy-lockdown? $isGlobalProxyLockdown")
            return fallbackProxy
        }

        if (appConfig.isDnsProxyActive()) {
            val endpoint = appConfig.getSelectedDnsProxyDetails()
            val app = endpoint?.proxyAppName
            if (!app.isNullOrEmpty() && app == pkgName) {
                logd("(onQuery-pid) fid: $fid, proxy app: $app, return $fallbackProxy, global-proxy-lockdown? $isGlobalProxyLockdown")
                return fallbackProxy
            }
        }
        val usesCellularNw = isIfaceCellular
        val ssidStr = ssid ?: ""
        val appMappedPids = ProxyManager.getProxyIdsForApp(uid)

        val s5Enabled = appConfig.isCustomSocks5Enabled()
        val httpEnabled = appConfig.isCustomHttpProxyEnabled()
        val orbotEnabled = appConfig.isOrbotProxyEnabled()

        val s5Ep = if (s5Enabled) appConfig.getSocks5ProxyDetails() else null
        val httpEp = if (httpEnabled) appConfig.getHttpProxyDetails() else null
        val s5Fwdr = s5Ep?.proxyAppName
        val httpFwdr = httpEp?.proxyAppName
        val activeS5Pid = s5Ep?.id?.takeIf { it > 0 }?.let { ProxyManager.s5ProxyId(it) }
        val activeHttpPid = httpEp?.id?.takeIf { it > 0 }?.let { ProxyManager.httpProxyId(it) }

        // custom socks5/http/orbot route the apps mapped to them (or all apps when all-apps
        // toggle is on). the forwarder app is never routed into its own proxy, even when
        // mapped to it, as flows already skip it and its queries would loop back
        val isS5Forwarder = pkgName.isNotEmpty() && s5Fwdr == pkgName
        val isHttpForwarder = pkgName.isNotEmpty() && httpFwdr == pkgName
        val isOrbotForwarder =
            orbotEnabled &&
                pkgName.isNotEmpty() &&
                (pkgName == com.celzero.bravedns.util.OrbotHelper.ORBOT_PACKAGE_NAME ||
                    appConfig.getConnectedOrbotProxy()?.proxyAppName == pkgName)

        val rpnIds =
            if (RpnProxyManager.isRpnActive()) {
                RpnProxyManager.getAllPossibleConfigIdsForApp(uid, "", 0, domain, usesCellularNw, ssidStr, isWifiActive = isWifiActive, hasActiveNetwork = hasActiveNetwork)
            } else {
                emptyList()
            }
        // if the enabled wireguard is catchall-wireguard or one-wireguard, wgIds includes
        // that wireguard id
        val wgIds =
            WireguardManager.getAllPossibleConfigIdsForApp(
                uid,
                ip = "",
                port = 0,
                domain,
                usesCellularNw,
                ssidStr,
                "",
                isWifiActive = isWifiActive,
                hasActiveNetwork = hasActiveNetwork
            )

        if (
            wgIds.any { it == Backend.Block || it == Backend.BlockAll } ||
                rpnIds.any { it == Backend.Block || it == Backend.BlockAll }
        ) {
            return Backend.Block
        }

        val hasMappedAutoRpn =
            appMappedPids.any { it.contains(RpnProxyManager.AUTO_SERVER_ID, ignoreCase = true) }
        val autoWinId =
            if (hasMappedAutoRpn && rpnIds.isNotEmpty()) VpnController.getWinByKey("")?.id()
            else null
        val (appRpnIds, catchAllRpnIds) =
            rpnIds.partition { rid -> rid in appMappedPids || (autoWinId != null && rid == autoWinId) }

        val (appWgIds, catchAllWgIds) =
            if (WireguardManager.oneWireGuardEnabled()) {
                emptyList<String>() to wgIds
            } else {
                wgIds.partition { it in appMappedPids }
            }

        // Tier 1: Explicit per-app proxy mappings across RPN, WireGuard, SOCKS5, Orbot, and HTTP
        val tier1Ids = buildList {
            addAll(appRpnIds)
            addAll(appWgIds)
            if (s5Enabled && !isS5Forwarder && ((activeS5Pid != null && activeS5Pid in appMappedPids) || ProxyManager.ID_S5_BASE in appMappedPids)) {
                add(ProxyManager.ID_S5_BASE)
            }
            if (orbotEnabled && !isOrbotForwarder && ProxyManager.ID_ORBOT_BASE in appMappedPids) {
                add(ProxyManager.ID_ORBOT_BASE)
                if (AppConfig.ProxyType.of(appConfig.getOrbotProxyType()).isProxyTypeHttpSocks5()) {
                    add(ProxyManager.ID_ORBOT_HTTP)
                }
            }
            if (httpEnabled && !isHttpForwarder && ((activeHttpPid != null && activeHttpPid in appMappedPids) || ProxyManager.ID_HTTP_BASE in appMappedPids)) {
                add(ProxyManager.ID_HTTP_BASE)
            }
        }.distinct()

        // When an app-specific RPN or WireGuard lockdown config is mapped to this app, keep all
        // explicit per-app proxies (Tier 1) assigned by the user, but omit catch-all/all-apps
        // proxies (Tier 2) and omit defaultProxy (Base) so DNS queries never leak unproxied.
        val appRpnLockdown = appRpnIds.isNotEmpty() && RpnProxyManager.isAnyProxyLockdown(appRpnIds)
        val appWgLockdown = appWgIds.isNotEmpty() && WireguardManager.isAnyProxyLockdown(appWgIds)
        if (appRpnLockdown || appWgLockdown) {
            logd("(onQuery-pid) fid: $fid, app lockdown proxy for uid: $uid => $tier1Ids")
            return tier1Ids.joinToString(",")
        }

        // Combine Tier 1 (explicit per-app mappings) + Tier 2 (all active catch-all / all-apps proxies)
        val combined = buildList {
            addAll(tier1Ids)

            // Tier 2: Catch-all / All-apps proxies
            addAll(catchAllRpnIds)
            addAll(catchAllWgIds)
            if (s5Enabled && appConfig.isCustomSocks5AllApps() && !isS5Forwarder) {
                add(ProxyManager.ID_S5_BASE)
            }
            if (httpEnabled && appConfig.isCustomHttpAllApps() && !isHttpForwarder) {
                add(ProxyManager.ID_HTTP_BASE)
            }
        }.distinct().toMutableList()

        if (combined.isEmpty()) {
            logd("(onQuery-pid) fid: $fid, no proxy found, return $fallbackProxy, global-proxy-lockdown? $isGlobalProxyLockdown for uid: $uid")
            return fallbackProxy
        }

        val oneWgId = WireguardManager.getOneWireGuardProxyId()
        val hasNonSplitOneWg =
            oneWgId != null &&
                (ID_WG_BASE + oneWgId) in combined &&
                !WireguardManager.isOneWgSplitProxy(oneWgId)
        val anyLockdown =
            isGlobalProxyLockdown ||
                WireguardManager.isAnyProxyLockdown(wgIds) ||
                (rpnIds.isNotEmpty() && RpnProxyManager.isAnyProxyLockdown(rpnIds))
        val onlyRpn = combined.all { it.startsWith(Backend.RpnWin, ignoreCase = true) }

        // no need to add default proxy (Base) in case only rpn ids are available,
        // when non-split one-wg is active, or when lockdown is active
        if (!anyLockdown && !hasNonSplitOneWg && !onlyRpn && defaultProxy !in combined) {
            combined.add(defaultProxy)
        }

        logd("(onQuery-pid) fid: $fid, proxy ids($combined) found for uid: $uid")
        return combined.joinToString(",")
    }


    private fun isAnyWgOrRpnDns(tid: List<String>): Boolean {
        return tid.any { it.startsWith(ID_WG_BASE, ignoreCase = true) || it.startsWith(Backend.RpnWin, ignoreCase = true) }
    }

    private fun appendDnsCacheIfNeeded(id: String): String {
        return if (canUseDnsCacheOnTransportId(id) && !id.startsWith(Backend.CT)) {
            Backend.CT + id
        } else {
            id
        }
    }

    private fun getTransportIdToBypass(id: Pair<String, String>, isLockdown: Boolean, fid: String): Pair<String, String> {
        // add already used transport id's as secondary transport id (both tid, tidsec)
        val secTransport = listOf(id.first, id.second)
            .filter { it.isNotBlank() }
            .joinToString(",")

        // if split-dns is off (ui will be disabled to the user, and we will not respect this
        // setting), the setting will default to BlockFreeDnsMode.AUTO in 12+ and will use
        // BlockFreeDnsMode.FALLBACK on 12 and below.
        val blockFreeMode = if (persistentState.splitDns) {
            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.fromMode(persistentState.blockFreeDnsMode)
        } else {
            if (isAtleastR()) {
                BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO
            } else {
                BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK
            }
        }
        when (blockFreeMode) {
            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO -> {
                // decide based on the splitDns, if splitDns is enabled do not process
                // trusted queries with blockfree to avoid dns leak, if splitDns is disabled,
                // then use blockfree for trusted queries to bypass blocks
                if (persistentState.splitDns) {
                    // send same id, no changes needed if its blocked then it will stay blocked
                    // in this case, even the trusted queries will be blocked, but it prevents
                    // dns leaks which is more desired behavior when split dns /prevent dns leaks
                    // is enabled.
                    logd("getTransportIdToBypass: fid: $fid, splitDns & auto, returning same id $secTransport")
                    return id
                } else if (persistentState.preventDnsLeaks) {
                    logd("getTransportIdToBypass: fid: $fid, preventDns & auto, returning same id $secTransport")
                    return id
                } else {
                    // there are certain cases where the blockfree won't be available, so better
                    // to use default transport in AUTO mode
                    // chances are there that preferred transport is already in secondary
                    logd("getTransportIdToBypass: fid: $fid, auto, returning default with prev ids as secondary $secTransport")
                    return Pair(Backend.Default, secTransport)
                }
            }

            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.GLOBAL -> {
                // user selected dns regardless of split dns setting
                // there maybe multiple transports when split dns is enabled, so add the already
                // used transport id as secondary transport id
                logd("getTransportIdToBypass: fid: $fid, global, returning preferred with prev ids as secondary $secTransport")
                val defaultTid =
                    if (appConfig.isSystemDns() || (VpnController.isAppPaused() && isLockdown)) {
                        // in vpn-lockdown mode+appPause , use system dns if the app is paused to mimic
                        // as if the apps are excluded from vpn
                        Backend.System
                    } else if (appConfig.isSmartDnsEnabled()) {
                        // if smart dns is enabled, use plus transport id
                        Backend.Plus
                    } else {
                        Backend.Preferred
                    }
                return Pair(defaultTid, secTransport)
            }

            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK -> {
                // always use the fallback dns as block free transport
                logd("getTransportIdToBypass: fid: $fid, fallback, returning default with prev ids as secondary $secTransport")
                return Pair(Backend.Default, secTransport)
            }
        }
    }

    fun handleOnResponse(summary: DNSSummary?, onRegionUpdate: (String?) -> Unit) {
        if (summary == null) {
            log("received null summary for dns")
            return
        }
        logd("onResponse: $summary, rethinkUid: $rethinkUid")
        Logger.vv(
            LOG_TAG_VPN,
            "onResponse obj: " +
                    "id: ${summary.id}, " +
                    "type: ${summary.type}, " +
                    "uid: ${summary.uid}, " +
                    "lat: ${summary.latency}, " +
                    "qname: ${summary.qName}, " +
                    "qtype: ${summary.qType}, " +
                    "targets: ${summary.targets}, " +
                    "cached: ${summary.cached}, " +
                    "rdata: ${summary.rData}, " +
                    "rcode: ${summary.rCode}, " +
                    "rttl: ${summary.rTtl}, " +
                    "server: ${summary.server}, " +
                    "pid: ${summary.pid}, " +
                    "rpid: ${summary.rpid}, " +
                    "status: ${summary.status}, " +
                    "blocklists: ${summary.blocklists}, " +
                    "blockedTarget: ${summary.blockedTarget}, " +
                    "upstreamBlocks: ${summary.upstreamBlocks}, " +
                    "do: ${summary.`do`}, " +
                    "ad: ${summary.ad}, " +
                    "msg: ${summary.msg}, " +
                    "region: ${summary.region}"
        )
        if (!DEBUG) {
            if (summary.id.contains(Backend.Fixed)) {
                return
            }
        }
        if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
            maybeRecordDnsErrorBurst(summary)
        }
        aggregateDnsActivity(summary)
        netLogTracker.processDnsLog(summary)
        onRegionUpdate(summary.region)
    }

    /** Returns true only for real DNS transport/resolution failures that should feed [FlightRecorder.TriggerReason.DNS_ERR_BURST]. */
    internal fun isDnsErrorBurstStatus(status: Transaction.Status): Boolean {
        return when (status) {
            Transaction.Status.SEND_FAIL,
            Transaction.Status.TRANSPORT_ERROR,
            Transaction.Status.NO_RESPONSE,
            Transaction.Status.BAD_RESPONSE,
            Transaction.Status.INTERNAL_ERROR -> true
            else -> false
        }
    }

    /**
     * Records a [FlightRecorder.TriggerReason.DNS_ERR_BURST] event for real DNS failures
     * once the VPN startup/restart grace window ([DNS_ERR_BURST_GRACE_MS]) has elapsed.
     */
    internal fun maybeRecordDnsErrorBurst(
        summary: DNSSummary,
        msSinceStartOrRestart: Long = VpnController.msSinceStartOrRestart(),
        onBurst: (FlightRecorder.TriggerReason, Int, Long, Long, String) -> Unit =
            { reason, threshold, windowMs, delayMs, detail ->
                FlightRecorder.recordBurst(
                    reason = reason,
                    threshold = threshold,
                    windowMs = windowMs,
                    delayMs = delayMs,
                    detail = detail
                )
            }
    ) {
        if (summary.id == Backend.BlockAll || summary.id == Backend.Block) return
        if (msSinceStartOrRestart < DNS_ERR_BURST_GRACE_MS) return
        val status = Transaction.Status.fromId(summary.status)
        if (!isDnsErrorBurstStatus(status)) return
        onBurst(
            FlightRecorder.TriggerReason.DNS_ERR_BURST,
            DNS_ERR_BURST_THRESHOLD,
            DNS_ERR_BURST_WINDOW_MS,
            0L,
            "dns_err:${status.name}"
        )
    }

    /**
     * Arrival-time activity aggregation, owned at this caller level; the
     * trackers stay persistence-only. Kept behind the same gates as
     * processDnsLog so the in-memory grid and the dns-log table stay in sync.
     */
    private fun aggregateDnsActivity(summary: DNSSummary) {
        if (!persistentState.logsEnabled) return

        activityAggregator.recordOnArrival(
            LogActivityEvent(
                summary.start,
                LogActivitySource.DNS,
                DnsLogTracker.isBlockedDnsAnswer(
                    transportId = summary.id,
                    statusCode = summary.status,
                    response = summary.rData ?: "",
                    qType = summary.qType,
                    blocklists = summary.blocklists ?: "",
                    upstreamBlock = summary.upstreamBlocks
                )
            )
        )
    }

    /**
     * Records the firewall rule that decided the fate of a dns query during query or
     * upstream-answer evaluation. The put overwrites any prior entry for the same
     * fid, so a decision can never be duplicated for one dns query.
     */
    fun trackDnsFilterReason(fid: String, ruleId: String) {
        if (fid.isEmpty() || ruleId.isEmpty()) return

        trackedDnsFilterReasons.put(fid, ruleId)
        Logger.vv(LOG_TAG_VPN, "$TAG trackedDnsFilterReasons: fid: $fid, rule: $ruleId, cache-size: ${trackedDnsFilterReasons.size()}")
    }

    /**
     * Consumes (returns and removes) the recorded decision for the given fid so the
     * same reason is never applied to more than one dns log entry.
     */
    fun consumeDnsFilterReason(fid: String): String {
        if (fid.isEmpty()) return ""

        val reason = trackedDnsFilterReasons.getIfPresent(fid) ?: return ""
        trackedDnsFilterReasons.invalidate(fid)
        return reason
    }

    // drops all recorded decisions; called on vpn teardown so the next session
    // does not inherit stale fid -> rule entries
    fun clearTrackedDnsFilterReasons() {
        trackedDnsFilterReasons.invalidateAll()
    }

    suspend fun handleOnUpstreamAnswer(params: UpstreamAnswerParams): DNSOpts {
        val decision = decideUpstreamAnswer(params)
        logd("onUpstreamAnswer: fid: ${params.fid}, decision: $decision")
        val trackFid = params.smm.fid.ifEmpty { params.fid }
        return when (decision.action) {
            UpstreamAction.KEEP_PREVIOUS -> dnsOptsFactory()
            UpstreamAction.BLOCK -> {
                if (decision.rule != null) {
                    trackDnsFilterReason(trackFid, decision.rule.id)
                }
                dnsOptsFactory().apply {
                    tidcsv = Backend.BlockAll
                    noblock = false
                }
            }
            UpstreamAction.BYPASS -> {
                if (decision.rule != null) {
                    trackDnsFilterReason(trackFid, decision.rule.id)
                }
                dnsOptsFactory().apply {
                    if (decision.sameTid) {
                        tidcsv = decision.tid.first
                        tidseccsv = decision.tid.second
                    } else {
                        val tid = decision.tid.first.split(",").joinToString(",") { appendDnsCacheIfNeeded(it) }
                        val tidSec = if (decision.tid.second.isEmpty()) "" else decision.tid.second.split(",")
                            .joinToString(",") { appendDnsCacheIfNeeded(it) }
                        tidcsv = buildTidCsv(tid, decision.pidcsv)
                        tidseccsv = buildTidCsv(tidSec, decision.pidcsv)
                    }
                    noblock = true
                }
            }
        }
    }

    // dry-run entry: resolves the upstream-answer stage decision for the given params
    // without constructing DNSOpts or recording filter reasons; shared by the live
    // onUpstreamAnswer path and the connection simulator
    internal suspend fun decideUpstreamAnswer(params: UpstreamAnswerParams, dryRun: Boolean = false): UpstreamDecision {
        // There are scenarios that need to be handled before this is safe.
        //
        // For example, an app may have a port-based allow rule while also being
        // configured to use Isolate. At this stage, only the destination IP address
        // is known; the destination port is not available until the connection is
        // established. Applying the Isolate rule here would incorrectly block the
        // app, even though a matching port-based allow rule may exist.
        //
        // We should defer rule evaluation or skip it here whenever a port-based rule
        // exists for either the app or the universal firewall rules.

        val uid = try {
            params.smm.uid.toInt()
        } catch (e: NumberFormatException) {
            Logger.e(
                LOG_TAG_VPN,
                "onUpstreamAnswer: fid: ${params.fid}, invalid uid ${params.smm.uid}, error: ${e.message}"
            )
            return UpstreamDecision(UpstreamAction.KEEP_PREVIOUS, BRANCH_UA_INVALID_UID)
        }

        // keep the previous DNS options for captive portals, using Dnsx.System and noBlock is
        // set to true
        if (params.isCaptivePortal) {
            Logger.i(LOG_TAG_VPN, "onUpstreamAnswer: fid: ${params.fid}, captive portal, returning prev DNSOpts()")
            return UpstreamDecision(UpstreamAction.KEEP_PREVIOUS, BRANCH_UA_CAPTIVE_PORTAL)
        }

        val isAnyPortRule = IpRulesManager.isPortRuleSetForIp(params.ipcsv, uid) ||
            IpRulesManager.isPortRuleSetForIp(params.ipcsv, UID_EVERYBODY)
        if (isAnyPortRule) {
            Logger.i(LOG_TAG_VPN, "onUpstreamAnswer: fid: ${params.fid}, port-based rule exists for ip: ${params.ipcsv}, returning prev DNSOpts()")
            return UpstreamDecision(UpstreamAction.KEEP_PREVIOUS, BRANCH_UA_PORT_RULE)
        }
        Logger.vv(
            LOG_TAG_VPN,
            "onUpstreamAnswer: fid: ${params.fid}, init, ${params.id}, sum: ${params.smm}, ipcsv: ${params.ipcsv}, opts: ${params.rcvdDnsOpts}"
        )
        if (params.ipcsv.isEmpty()) {
            Logger.w(LOG_TAG_VPN, "onUpstreamAnswer: fid: ${params.fid}, empty ipcsv, returning prev DNSOpts()")
            return UpstreamDecision(UpstreamAction.KEEP_PREVIOUS, BRANCH_UA_EMPTY_IPCSV)
        }
        if (appConfig.getBraveMode().isDnsMode()) {
            return UpstreamDecision(UpstreamAction.KEEP_PREVIOUS, BRANCH_UA_DNS_MODE)
        }

        val isTransportDnsFixed =
            params.rcvdDnsOpts.tidcsv.contains(Backend.Fixed) || params.rcvdDnsOpts.tidseccsv.contains(Backend.Fixed)
        if (isTransportDnsFixed) {
            Logger.i(LOG_TAG_VPN, "onUpstreamAnswer: fid: ${params.fid}, fixed transport, returning prev DNSOpts()")
            return UpstreamDecision(UpstreamAction.KEEP_PREVIOUS, BRANCH_UA_FIXED_TRANSPORT)
        }

        if (uid == INVALID_UID && persistentState.blockDnsForUnknownApp) {
            val id = Pair(params.rcvdDnsOpts.tidcsv, params.rcvdDnsOpts.tidseccsv)
            Logger.vv(
                LOG_TAG_VPN,
                "onUpstreamAnswer: fid: ${params.fid}, block dns for unknown app, original tid: $id, bypass tid: [${Backend.BlockAll}, ], ipcsv: ${params.ipcsv}"
            )
            return UpstreamDecision(UpstreamAction.BLOCK, BRANCH_UA_UNKNOWN_APP, FirewallRuleset.RULE5)
        }

        val firstDestIp = params.ipcsv.split(",").firstOrNull()
        if (firstDestIp.isNullOrEmpty()) {
            Logger.e(
                LOG_TAG_VPN,
                "onUpstreamAnswer: fid: ${params.fid}, empty rdata for ${params.smm.qName}, ipcsv: ${params.ipcsv} uid: $uid"
            )
            return UpstreamDecision(UpstreamAction.KEEP_PREVIOUS, BRANCH_UA_EMPTY_IPCSV)
        }
        val userId = FirewallManager.userId(uid)
        val srcIp = ""
        val srcPort = 0
        val dstPort = 0
        val protocol = KnownPorts.DNS_PORT
        val blocklists = params.smm.blocklists
        val connId = ""
        val isSplApp = params.isSpecialApp(uid)
        val domain = params.smm.qName.orEmpty()
        val anyRealIpBlocked = false
        val connType =
            if (params.isConnectionMetered(firstDestIp)) {
                ConnectionTracker.ConnType.METERED
            } else {
                ConnectionTracker.ConnType.UNMETERED
            }

        val rinr = persistentState.routeRethinkInRethink
        val connInfo = ConnTrackerMetaData(
            uid,
            userId,
            srcIp,
            srcPort,
            params.ipcsv,
            dstPort,
            System.currentTimeMillis(),
            false,
            "",
            "",
            blocklists.orEmpty(),
            protocol,
            domain,
            connId,
            connType.value
        )
        logd("onUpstreamAnswer: fid: ${params.fid}, connInfo: $connInfo, domain: $domain, anyRealIpBlocked: $anyRealIpBlocked, isSplApp: $isSplApp, rinr: $rinr")
        val firewallParams = TunFirewallManager.FirewallParameters(
            scope = params.scope,
            connInfo = connInfo,
            domains = domain,
            anyRealIpBlocked = anyRealIpBlocked,
            isSplApp = isSplApp,
            rinr = rinr,
            isAlg = true, // see rules for multiple available ips
            forUpstreamAnswer = true,
            isDeviceLocked = params.isDeviceLocked,
            onDeviceLocked = params.onDeviceLocked,
            underlyingNetworks = params.underlyingNetworks,
            isLockdown = params.isLockdown,
            isAppPaused = VpnController.isAppPaused(),
            accessibilityServiceFunctional = params.accessibilityServiceFunctional,
            onAccessibilityFailure = params.onAccessibilityFailure,
            keyguardManager = params.keyguardManager,
            connectivityManager = params.connectivityManager,
            dryRun = dryRun
        )
        val rule = TunFirewallManager.firewall(firewallParams)
        val blocked = FirewallRuleset.ground(rule)
        if (blocked) {
            logd("onUpstreamAnswer: fid: ${params.fid}, blocked by firewall, rule: $rule, connInfo: $connInfo, ipcsv: ${params.ipcsv}")
            return UpstreamDecision(UpstreamAction.BLOCK, BRANCH_UA_FIREWALL_BLOCKED, rule)
        }
        // special case: in case of bypass rule for domain or ip, if the app is set to isolate
        // that should be treated as allowed rule instead of bypass rule, so no need to use
        // the blockfree / default transport. Avoid sending the same transport id back,
        // instead send DNSOpts() object. Sending the same transport id again will make the tun
        // to start the resolve process again which is not needed
        val appFirewallStatus = FirewallManager.appStatus(uid)
        val isAppIsolated = appFirewallStatus.isIsolate()
        val isDmnOrIpTrusted = rule == FirewallRuleset.RULE2F || rule == FirewallRuleset.RULE2B
        if (isAppIsolated && isDmnOrIpTrusted) {
            logd("onUpstreamAnswer: fid: ${params.fid}, app is isolate and domain/ip is trusted, treat as allowed, rule: $rule, connInfo: $connInfo, ipcsv: ${params.ipcsv}")
            return UpstreamDecision(UpstreamAction.KEEP_PREVIOUS, BRANCH_UA_ISOLATE_TRUSTED, rule)
        }
        val isBypass = FirewallRuleset.isDnsBypassRule(rule)
        if (isBypass) {
            // use the same pid for non-blocking case, as the decision is already made in onQuery
            // and the same pid will be used in tunnel for the upstream query
            // For tid, based on the useFallbackDnsToBypass settings, the blockfree, default
            // will be used, else the same tid from onQuery will be used
            val id = Pair(params.rcvdDnsOpts.tidcsv, params.rcvdDnsOpts.tidseccsv)
            val tidPair = getTransportIdToBypass(id, params.isLockdown, params.fid)
            if (tidPair == id) {
                logd("onUpstreamAnswer: fid: ${params.fid}, no bypass transport needed, rule: $rule")
                return UpstreamDecision(UpstreamAction.BYPASS, BRANCH_UA_BYPASS, rule, tidPair, sameTid = true)
            }
            val mark = params.determineProxyDetails(
                connInfo,
                persistentState.routeRethinkInRethink,
                true
            )
            Logger.vv(
                LOG_TAG_VPN,
                "onUpstreamAnswer: fid: ${params.fid}, bypass rule: $rule, original tid: $id, bypass tid: [${tidPair.first}], [${tidPair.second}], pid: ${mark.pidcsv} connInfo: $connInfo, ipcsv: ${params.ipcsv}"
            )
            return UpstreamDecision(UpstreamAction.BYPASS, BRANCH_UA_BYPASS, rule, tidPair, mark.pidcsv)
        }

        if (DEBUG) logd("onUpstreamAnswer: fid: ${params.fid}, ${params.smm}, ipcsv: ${params.ipcsv}")
        logd("onUpstreamAnswer: fid: ${params.fid}, no action needed, default DNSOpts")
        return UpstreamDecision(UpstreamAction.KEEP_PREVIOUS, BRANCH_UA_NO_ACTION)
    }
}
