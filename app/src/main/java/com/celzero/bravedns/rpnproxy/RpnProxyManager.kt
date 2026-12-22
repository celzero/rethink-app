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
package com.celzero.bravedns.rpnproxy

import android.content.Context
import com.android.billingclient.api.BillingClient
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.data.SsidItem
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.database.CountryConfigRepository
import com.celzero.bravedns.database.RpnProxy
import com.celzero.bravedns.database.RpnProxyRepository
import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.database.SubscriptionStatusRepository
import com.celzero.bravedns.iab.BillingBackendClient
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.iab.PurchaseDetail
import com.celzero.bravedns.iab.QueryEntitlementResult
import com.celzero.bravedns.iab.ServerApiError
import com.celzero.bravedns.scheduler.RpnProxyUpdateWorker
import com.celzero.bravedns.service.EncryptedFileManager
import com.celzero.bravedns.service.EncryptionException
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyAutomationEvaluator
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.RPN_PROXY_FOLDER_NAME
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_IAB
import com.celzero.bravedns.util.Logger.LOG_TAG_PROXY
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.getRelativeTimeSpan
import com.celzero.bravedns.util.Utilities
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.RouterStats
import com.celzero.firestack.backend.RpnEntitlement
import com.celzero.firestack.backend.RpnServers
import com.celzero.firestack.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Duration.Companion.milliseconds

object RpnProxyManager : KoinComponent {
    private val applicationContext: Context by inject()

    private const val TAG = "RpnMgr"

    private val db: RpnProxyRepository by inject()
    private val countryConfigRepo: CountryConfigRepository by inject()
    private val persistentState by inject<PersistentState>()

    private val appConfig by inject<AppConfig>()
    private val billingBackendClient by inject<BillingBackendClient>()
    private val subscriptionStatusRepository: SubscriptionStatusRepository by inject()

    private const val WIN_ID = 4
    private const val WIN_NAME = "WIN"
    private const val WIN_ENTITLEMENT_FILE_NAME = "win_response.json"
    private const val WIN_STATE_FILE_NAME = "win_state.json"

    /**
     * RPN encrypted-file storage migration (external -> internal) files dir
     */
    private const val RPN_STORAGE_MIGRATION_VERSION = 2
    const val MAX_WIN_SERVERS = 5
    const val AUTO_SERVER_ID   = "AUTO"
    const val AUTO_COUNTRY_CODE = "AUTO"

    /**
     * Per-call bound for [registerProxy]'s tunnel registration call
     * (registerAndFetchWinConfig). Normal registration takes 1-5s; 15s is a generous
     * ceiling. This guards against a single hung attempt (e.g. a transient
     * suspension-point stall in getDeviceId/registerWin) blocking that one caller
     * indefinitely; on timeout the attempt returns false and the caller retries on
     * the next cycle. It does NOT block other callers — [registerProxy] holds no mutex.
     *
     * NOTE: withTimeout interrupts at suspension points; it cannot preempt a purely
     * synchronous, never-returning gomobile call mid-flight.
     */
    private const val WIN_REGISTRATION_TIMEOUT_MS = 15_000L

    // In-memory cache for WIN servers (CountryConfig as unified model).
    private val winServersCache = mutableListOf<CountryConfig>()
    private val winCacheMutex = Mutex()

    // Single-flight guard for the WIN tunnel-registration critical section ONLY
    // (isWinRegistered check + registerWin Go call + config persist, ~3s).
    // Held by BOTH registerProxy (check-then-register) and resetAndRefetchRpn
    // (force re-register with fresh entitlement), so the two paths cannot invoke
    // registerWin concurrently — the TOCTOU this mutex was introduced to prevent
    // (both observing win()==null before either completes). NOT held during the
    // recovery ladder (entitlement re-derivation, server queries), the
    // server-location fetch, reset's unregisterWin(), or the deviceId resolution
    // (didForCid, which can block on identityMutex /
    // issue a network identity refresh) — those remain parallel. The prior
    // winRegistrationMutex locked the entire function (including the slow recovery
    // ladder), causing ~15s stalls; this narrow lock avoids that.
    private val winRegistrationMutex = Mutex()

    // Serializes the delete-then-write sequence to the two RPN internal encrypted
    // files (WIN state + entitlement in File(filesDir, RPN_PROXY_FOLDER_NAME)).
    // EncryptedFileManager.write is non-atomic (deleteFile then writeInternal), and
    // updateWinConfigState adds its own file.delete() before that, so two concurrent
    // writers to the SAME path can interleave their delete+write steps and leave a
    // missing/corrupt file, or let stale bytes overwrite fresh ones. The writers that
    // touch these paths — migrateOneRpnFile (runs once during load() on app upgrade),
    // storeWinEntitlement (payment / registerProxy recovery), and updateWinConfigState
    // (registerProxy / resetAndRefetchRpn) — all run on Dispatchers.IO with nothing
    // gating registration on load() completion, so they can overlap during startup.
    // Both writers (migrateOneRpnFile, storeWinEntitlement, updateWinConfigState,
    // clearAllData) and readers (load, getWinEntitlement, getWinExistingStateData)
    // acquire winFileMutex so delete/write steps never interleave with key-mismatch
    // deletes or partial reads.
    //
    // Lock ordering: winRegistrationMutex -> winFileMutex (registerOrUpdateUnderLock
    // acquires winFileMutex via getWinExistingStateData and updateWinConfigState,
    // always in that order); nothing acquires them in reverse, so the pair is
    // deadlock-safe.
    private val winFileMutex = Mutex()

    // Serializes expired-entitlement recovery (resync / restore-defaults) so concurrent
    // callers never interleave POST /g/ack, disk writes, and state-machine recovery.
    // Lock ordering: acquired outermost, before stateLock / winRegistrationMutex / winFileMutex.
    private val entitlementRecoveryMutex = Mutex()

    /**
     * Emits a list of [CountryConfig] objects that were selected by the user but are
     * no longer present in the server list returned by the tunnel after an update.
     */
    private val _serverRemovedEvent = MutableSharedFlow<List<CountryConfig>>(
        replay = 0,
        extraBufferCapacity = 1
    )
    val serverRemovedEvent: SharedFlow<List<CountryConfig>> = _serverRemovedEvent.asSharedFlow()

    /**
     * Outcome of a single RPN reachability (ping) test, as shown in the
     * ping-test history list of [com.celzero.bravedns.ui.activity.PingTestActivity].
     */
    enum class PingTestOutcome(val id: String) {
        SUCCESS("success"),
        PARTIAL("partial"),
        FAILURE("failure");

        companion object {
            fun fromId(id: String): PingTestOutcome =
                entries.firstOrNull { it.id == id } ?: FAILURE
        }
    }

    /**
     * One recorded reachability test. Kept in-memory only (lifetime of this
     * singleton — i.e. the app process); NOT persisted. Surfaced to the UI via
     * [pingTestHistory] (newest first).
     */
    data class PingTestHistoryEntry(
        val timestamp: Long,    // when the test completed; also the unique identity
        val targets: String,    // CSV of tested targets; blank = AUTO (default probes)
        val outcome: String,    // see [PingTestOutcome.id]
        val latencyMs: Long,    // total wall-clock duration of the test
        val passed: Int,        // number of targets that were reachable
        val total: Int          // total number of targets tested (1 for AUTO)
    ) {
        fun outcomeEnum(): PingTestOutcome = PingTestOutcome.fromId(outcome)
        fun isAuto(): Boolean = targets.isBlank()
    }

    private const val MAX_PING_TEST_HISTORY = 20

    // Insertion-ordered set of recent tests (oldest first internally); guarded by
    // [pingTestHistoryMutex]. In-memory only by design — history resets when the
    // app process dies.
    private val pingTestHistorySet = LinkedHashSet<PingTestHistoryEntry>()
    private val pingTestHistoryMutex = Mutex()

    private val _pingTestHistory = MutableStateFlow<List<PingTestHistoryEntry>>(emptyList())

    /**
     * Recent ping-test results, newest first. Collect in the UI to render the
     * history list; the current value is also available immediately.
     */
    val pingTestHistory: StateFlow<List<PingTestHistoryEntry>> = _pingTestHistory.asStateFlow()

    /**
     * Records a completed reachability test into the history (capped at
     * [MAX_PING_TEST_HISTORY], deduped by timestamp). Safe to call from any
     * thread; the set mutation runs on io.
     */
    fun recordPingTest(targets: String, outcome: PingTestOutcome, latencyMs: Long, passed: Int, total: Int) {
        io {
            try {
                val entry = PingTestHistoryEntry(
                    timestamp = System.currentTimeMillis(),
                    targets = targets,
                    outcome = outcome.id,
                    latencyMs = latencyMs,
                    passed = passed,
                    total = total
                )
                val snapshot: List<PingTestHistoryEntry>
                pingTestHistoryMutex.withLock {
                    pingTestHistorySet.add(entry)
                    while (pingTestHistorySet.size > MAX_PING_TEST_HISTORY) {
                        pingTestHistorySet.remove(pingTestHistorySet.first())
                    }
                    snapshot = pingTestHistorySet.toList().sortedByDescending { it.timestamp }
                }
                _pingTestHistory.value = snapshot
                Logger.d(LOG_TAG_PROXY, "$TAG; recorded ping test: $entry")
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; error recording ping test: ${e.message}", e)
            }
        }
    }

    private val subscriptionStateMachine: SubscriptionStateMachineV2 by inject()
    private val stateObserverJob = SupervisorJob()
    private val stateObserverScope = CoroutineScope(Dispatchers.IO + stateObserverJob)
    private const val CD_DEFAULT_DNS = "tls://p0.freedns.controld.com"
    private const val CD_PRIVACY_DNS = "tls://p2.freedns.controld.com"
    private const val CD_PARENTAL_FILTER_DNS = "tls://family.freedns.controld.com"
    private const val CD_SECURITY_FILTER_DNS = "tls://p1.freedns.controld.com"

    init {
        io {
            try {
                load()
                startStateObserver()
                Logger.i(
                    LOG_TAG_PROXY,
                    "$TAG; RpnProxyManager initialized with state machine integration"
                )
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; error during initialization: ${e.message}", e)
            }
        }
    }

    enum class RpnTunMode(val id: Int) {
        NONE(Settings.AutoModeLocal),
        ANTI_CENSORSHIP(Settings.AutoModeHybrid),
        HIDE_IP(Settings.AutoModeRemote);

        companion object {
            fun fromId(id: Int) = entries.first { it.id == id }

            fun getTunModeForAuto(): Int {
                return when (rpnMode()) {
                    RpnMode.NONE -> NONE.id
                    RpnMode.ANTI_CENSORSHIP -> ANTI_CENSORSHIP.id
                    RpnMode.HIDE_IP -> HIDE_IP.id
                }
            }
        }
    }

    enum class RpnMode(val id: Int) {
        NONE(0),
        ANTI_CENSORSHIP(1),
        HIDE_IP(2);

        companion object {
            fun fromId(id: Int) = RpnMode.entries.first { it.id == id }
        }

        fun isAntiCensorship() = this == ANTI_CENSORSHIP

        fun isHideIp() = this == HIDE_IP

        fun isNone() = this == NONE
    }

    enum class RpnState(val id: Int) {
        DISABLED(0),
        PAUSED(1), // not used in the app, but kept for future use
        ENABLED(2);

        companion object {
            fun fromId(id: Int) = RpnState.entries.first { it.id == id }
        }

        fun isEnabled() = this == ENABLED
        fun isPaused() = this == PAUSED
        fun isInactive() = this == DISABLED
    }

    /**
     * Server-side DNS filter options. [id] is stable (persisted); do not reorder.
     *
     * The Go tun SetDNSConfig accepts a CSV of filter presets:
     *   "family", "security", "privacy", "default"
     * Use [tunTypesFromSet] to build the CSV for a multi-select combination and
     * [setFromCsv] to restore a persisted CSV back to a [Set] of modes.
     */
    enum class DnsMode(val id: Int, val url: String, val tunType: String) {
        // presets from go-tun, see below
        // SetDNSConfig sets the DNS filter preset configuration. v is a csv of filter presets:
        // "family", "security", "social", "privacy", "default".
        DEFAULT(0,  CD_DEFAULT_DNS, "default"),
        PRIVACY(1,  CD_PRIVACY_DNS, "privacy"),
        PARENTAL(2, CD_PARENTAL_FILTER_DNS, "family"),
        SECURITY(3, CD_SECURITY_FILTER_DNS, "security");

        companion object {
            fun fromId(id: Int): DnsMode  = entries.firstOrNull { it.id == id }  ?: DEFAULT
            fun fromUrl(url: String): DnsMode = entries.firstOrNull { it.url == url } ?: DEFAULT

            /**
             * Parses a comma-separated string of [DnsMode.tunType] values (e.g.`"privacy,family"`)
             * back into a [Set] of [DnsMode] entries. Unknown tokens are silently ignored.
             * Returns a set containing [DEFAULT] if [csv] is blank or yields no valid entries.
             */
            fun setFromCsv(csv: String): Set<DnsMode> {
                if (csv.isBlank()) return setOf(DEFAULT)
                val result = csv.split(',')
                    .mapNotNull { token -> entries.firstOrNull { it.tunType == token.trim() } }
                    .toSet()
                return result.ifEmpty { setOf(DEFAULT) }
            }

            /**
             * Converts a [Set] of [DnsMode] entries to a comma-separated string of their
             * [tunType] values suitable for [PersistentState.rpnDnsTunTypes] and for passing
             * to the Go tunnels SetDNSConfig.
             *
             * The entries are sorted by [id] so the string is deterministic.
             *
             * An empty [modes] set is treated as [DEFAULT].
             */
            fun tunTypesFromSet(modes: Set<DnsMode>): String {
                val effective = modes.ifEmpty { setOf(DEFAULT) }
                return effective.sortedBy { it.id }.joinToString(",") { it.tunType }
            }
        }
    }

    fun isRpnActive(): Boolean {
        val isEnabled = rpnState().isEnabled()
        val isActive = !rpnMode().isNone()
        return isEnabled && isActive
    }

    fun isRpnEnabled() = RpnState.fromId(persistentState.rpnState).isEnabled()

    fun rpnMode() = RpnMode.fromId(persistentState.rpnMode)

    fun rpnState() = RpnState.fromId(persistentState.rpnState)

    fun setRpnMode(mode: RpnMode) {
        if (rpnMode() == mode) {
            Logger.i(LOG_TAG_PROXY, "$TAG; rpn mode already set to ${mode.name}, skipping")
            return
        }
        persistentState.rpnMode = mode.id
        // re-publish the proxy-card label so observers pick up the transition
        persistentState.updateProxyStatus()
        Logger.i(LOG_TAG_PROXY, "$TAG; rpn mode set to ${mode.name}")
    }

    fun setRpnState(state: RpnState) {
        if (rpnState() == state) {
            Logger.i(LOG_TAG_PROXY, "$TAG; rpn state already set to ${state.name}, skipping")
            return
        }
        persistentState.rpnState = state.id
        // re-publish the proxy-card label so observers pick up the transition
        persistentState.updateProxyStatus()
        Logger.i(LOG_TAG_PROXY, "$TAG; rpn state set to ${state.name}")
    }

    fun deactivateRpn(reason: String = "manual deactivation") {
        Logger.i(LOG_TAG_PROXY, "$TAG; deactivating RPN, reason: $reason, current state: ${rpnState().name}")
        if (persistentState.rpnState == RpnState.DISABLED.id) {
            Logger.i(LOG_TAG_PROXY, "$TAG; rpn already deactivated, skipping")
            return
        }

        // no need to check the state, as user can manually deactivate RPN
        persistentState.rpnState = RpnState.DISABLED.id
        // re-publish the proxy-card label so observers pick up the transition
        persistentState.updateProxyStatus()
    }

    private suspend fun deactivateAndTeardownRpn(reason: String) {
        val wasEnabled = persistentState.rpnState != RpnState.DISABLED.id
        deactivateRpn(reason)
        if (wasEnabled || VpnController.isWinRegistered()) {
            runCatching { VpnController.unregisterWin() }
        }
        runCatching { VpnController.handleRpnProxies() }
        runCatching { RpnProxyUpdateWorker.cancel(applicationContext) }
    }

    /**
     * Stops proxying by setting the RPN mode to [RpnMode.NONE].
     *
     * This is a soft-stop: the RPN remains in [RpnState.ENABLED] so it can be
     * restarted without re-authentication. Use [deactivateRpn] for a full
     * tear-down when the subscription is revoked.
     */
    suspend fun stopProxy() {
        Logger.i(LOG_TAG_PROXY, "$TAG; stopProxy: current mode=${rpnMode()}, state=${rpnState()}")
        if (!isRpnActive()) {
            Logger.i(LOG_TAG_PROXY, "$TAG; stopProxy: already stopped, skipping")
            return
        }
        setRpnMode(RpnMode.NONE)
        deactivateRpn("user request")
        VpnController.unregisterWin()
        runCatching { VpnController.handleRpnProxies() }
        runCatching { RpnProxyUpdateWorker.cancel(applicationContext) }
        Logger.i(LOG_TAG_PROXY, "$TAG; stopProxy: proxy routing stopped (mode=NONE)")
    }

    /**
     * Restarts proxying after a [stopProxy] call.
     *
     * Returns `true` if the proxy was started, `false` if there is no valid
     * subscription (caller should surface an appropriate error).
     *
     * The mode is restored to [RpnMode.ANTI_CENSORSHIP] (the default active
     * routing mode).  This mirrors what [activateRpn] sets on first activation.
     */
    suspend fun startProxy() {
        Logger.i(LOG_TAG_PROXY, "$TAG; startProxy: current mode=${rpnMode()}, state=${rpnState()}")
        if (isRpnActive()) {
            Logger.i(LOG_TAG_PROXY, "$TAG; startProxy: proxy already running (mode=${rpnMode()})")
            VpnController.handleRpnProxies()
            return
        }
        if (!appConfig.getBraveMode().isDnsFirewallMode()) {
            appConfig.changeBraveMode(AppConfig.BraveMode.DNS_FIREWALL.mode)
        }
        setRpnMode(RpnMode.ANTI_CENSORSHIP)
        setRpnState(RpnState.ENABLED)
        VpnController.handleRpnProxies()
        Logger.i(LOG_TAG_PROXY, "$TAG; startProxy: proxy routing started (mode=ANTI_CENSORSHIP)")
    }


    /**
     * Activates the RPN proxy for the given [purchase].
     *
     * @param purchase    Purchase from Play Billing that carries the developer payload.
     * @param newPayload  Optional override payload (e.g. from a fresh server entitlement query).
     */
    suspend fun activateRpn(purchase: PurchaseDetail, newPayload: String? = null) {
        activateRpn(purchase, newPayload, autoEnableRpn = !rpnMode().isNone())
    }

    internal suspend fun activateRpn(
        purchase: PurchaseDetail,
        newPayload: String?,
        autoEnableRpn: Boolean
    ) {
        val alreadyEnabled = persistentState.rpnState == RpnState.ENABLED.id

        // Priority: explicit newPayload > purchase.payload > DB developerPayload
        val candidatePayload = when {
            !newPayload.isNullOrEmpty() -> {
                Logger.i(LOG_TAG_PROXY, "$TAG; activateRpn: using explicit newPayload")
                newPayload
            }
            purchase.payload.isNotEmpty() -> {
                Logger.i(LOG_TAG_PROXY, "$TAG; activateRpn: using purchase.payload")
                if (DEBUG) Logger.d(LOG_TAG_PROXY, "$TAG; activateRpn: purchase.payload content: ${purchase.payload}")
                purchase.payload
            }
            else -> {
                // Last resort: pull from DB developerPayload stored by the state machine
                Logger.w(LOG_TAG_PROXY, "$TAG; activateRpn: purchase.payload is empty, trying DB developerPayload")
                try {
                    val tokenRow = if (purchase.purchaseToken.isNotBlank()) {
                        subscriptionStatusRepository.getByPurchaseToken(purchase.purchaseToken)
                    } else null
                    (tokenRow ?: subscriptionStatusRepository.getCurrentSubscription())?.developerPayload.orEmpty()
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; activateRpn: failed to read DB developerPayload: ${e.message}", e)
                    ""
                }
            }
        }

        // Even if rpnState is already ENABLED, the entitlement file or in-memory
        // winConfig may be absent (app restart, storage cleared, first login on new device).
        // storeWinEntitlement is idempotent; calling it again with the same data is safe.
        if (candidatePayload.isNotEmpty()) {
            try {
                storeWinEntitlement(candidatePayload)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; activateRpn: storeWinEntitlement threw: ${e.message}", e)
                // Non-fatal: continue activation; registerProxy will use getWinEntitlement as fallback
            }
        } else {
            Logger.w(LOG_TAG_PROXY, "$TAG; activateRpn: no payload available, entitlement file will NOT be updated")
        }

        if (alreadyEnabled) {
            // RPN is already enabled; entitlement refresh was the only needed action.
            Logger.i(LOG_TAG_PROXY, "$TAG; activateRpn: rpn already activated, entitlement refreshed, skipping state change")
            return
        }

        if (!autoEnableRpn) {
            // Background reconcile/dedup must preserve an explicit manual stopProxy().
            Logger.i(LOG_TAG_PROXY, "$TAG; activateRpn: autoEnableRpn=false, preserving stopped state after entitlement refresh")
            return
        }

        // Check if current state allows RPN activation
        if (!subscriptionStateMachine.hasValidSubscription()) {
            val currentState = subscriptionStateMachine.currentMachineState()
            Logger.w(LOG_TAG_PROXY, "$TAG; activateRpn: cannot activate RPN - no valid subscription, current state: ${currentState.name}")
            return
        }

        // Additional validation, ensure purchase has required fields
        if (purchase.productId.isEmpty()) {
            Logger.e(LOG_TAG_PROXY, "$TAG; activateRpn: cannot activate RPN - purchase has empty productId")
            return
        }

        try {
            persistentState.rpnState = RpnState.ENABLED.id
            // re-publish the proxy-card label so observers pick up the transition
            persistentState.updateProxyStatus()
            Logger.i(
                LOG_TAG_PROXY,
                "$TAG; activateRpn: rpn activated, mode: ${rpnMode()}, product: ${purchase.productId}"
            )
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; activateRpn: error activating RPN: ${e.message}", e)
            // Rollback on error
            persistentState.rpnState = RpnState.DISABLED.id
            persistentState.updateProxyStatus()
            throw e
        }
    }

    suspend fun getSessionTokenFromPayload(payload: String): String {
        // "developerPayload":"{\"ws\":{\"cid\":\"aa95f04efcb19a54c7605a02e5dd0b435906b993d12bec031a60f3f1272f4f0e\",\"sessiontoken\":\"22695:4:1752256088:524537c17**c146ba3404af:023f958b6c194**fe6885d3e57322\",\"expiry\":\"2025-08-11T00:00:00.000Z\",\"status\":\"valid\"}}"
        try {
            val ws = extractWsObject(payload) ?: return ""
            // read the stored DID only; do not perform network-based identity resolution
            // while the state lock is held.
            val ent = VpnController.getEntitlementDetails(ws, billingBackendClient.peekStoredDid())
            val sessionToken = ent?.token()
            Logger.i(LOG_TAG_PROXY, "$TAG; session token parsed from payload? ${sessionToken?.isNotEmpty()}")
            return sessionToken ?: ""
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; error parsing session token from payload($payload): ${e.message}", e)
        }
        return ""
    }

    suspend fun getExpiryFromPayload(payload: String): Long? {
        if (payload.isEmpty()) return null
        try {
            val ws = extractWsObject(payload) ?: return null
            val ent = VpnController.getEntitlementDetails(ws, billingBackendClient.peekStoredDid())
            val timestamp = ent?.expiry()
            Logger.i(LOG_TAG_PROXY, "$TAG; expiry parsed from payload: $timestamp")
            return timestamp
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; error parsing expiry from payload: ${e.message}")
        }
        return null
    }

    suspend fun getEntitlementDetails(): RpnEntitlement? {
        val entitlement = getWinEntitlement()
        if (entitlement == null) {
            // read-only: refresh is owned by the watchdog / registerProxy
            Logger.d(LOG_TAG_PROXY, "$TAG; getEntitlementDetails: no local entitlement stored")
            return null
        }

        return try {
            VpnController.getEntitlementDetails(entitlement, billingBackendClient.peekStoredDid())
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; getEntitlementDetails: ${e.message}")
            null
        }
    }

    suspend fun getIsTestEntitlement(retryAttempt: Int = 0): Boolean {
        return try {
            val localEntitlement = getWinEntitlement()
            if (localEntitlement == null) {
                Logger.d(LOG_TAG_PROXY, "$TAG; getIsTestEntitlement: no local entitlement stored, falling back to appTestMode, attempt: $retryAttempt")
                return persistentState.appTestMode
            }
            val entitlement = VpnController.getEntitlementDetails(localEntitlement, billingBackendClient.peekStoredDid())
            // RpnEntitlement.test() returns Boolean: true = test, false = production
            if (entitlement == null) {
                Logger.d(LOG_TAG_PROXY, "$TAG; getIsTestEntitlement: entitlement details unavailable, falling back to appTestMode, attempt: $retryAttempt")
                return persistentState.appTestMode
            }
            entitlement.test()
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; getIsTestEntitlement: ${e.message}")
            persistentState.appTestMode
        }
    }


    suspend fun consumePurchaseIfTest() {
        val mname = "consumePurchaseInTest"
        val purchase = subscriptionStateMachine.getSubscriptionData()?.purchaseDetail
        if (purchase == null) {
            Logger.w(LOG_IAB, "$TAG $mname: no purchase to consume")
            return
        }
        Logger.i(LOG_IAB, "$TAG $mname: consuming purchase token=${purchase.purchaseToken.take(8)}")
        if (!getIsTestEntitlement()) {
            Logger.i(LOG_IAB, "$TAG; $mname: not test entitlement - skipping")
            return
        }

        callConsumeApi(purchase)
    }

    private suspend fun callConsumeApi(purchase: PurchaseDetail) {
        val mname = "callConsumeApi"
        if (purchase.accountId.isBlank()) {
            Logger.e(LOG_IAB, "$TAG; $mname: accountId blank for token=${purchase.purchaseToken.take(8)}, skipping")
            return
        }
        val sku = purchase.productId
        Logger.i(LOG_IAB, "$TAG; $mname: delegating to BillingServerRepository for " +
                "token=${purchase.purchaseToken.take(8)}, sku=$sku, accLen=${purchase.accountId.length}")
        val deviceId = resolveDeviceIdForServerCalls(purchase.accountId, "callConsumeApi", surfacing = false)
        if (deviceId == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; $mname: did unavailable, consume will retry next cycle")
            return
        }
        val success = billingBackendClient.consumePurchase(purchase.accountId, deviceId, sku, purchase.purchaseToken)
        if (success) {
            Logger.i(LOG_IAB, "$TAG; $mname: consume succeeded for token=${purchase.purchaseToken.take(8)}")
        } else {
            Logger.w(LOG_IAB, "$TAG; $mname: consume failed for token=${purchase.purchaseToken.take(8)} (will retry next cycle)")
        }
    }

    /**
     * Resolves the DID bound to [cid] for server calls, minting one if missing; null when
     * unresolvable. Only [surfacing] flows (user-initiated) post sticky errors; periodic
     * paths stay silent so a recoverable DID failure cannot strand the user in an alert loop.
     */
    private suspend fun resolveDeviceIdForServerCalls(
        cid: String,
        caller: String,
        surfacing: Boolean
    ): String? = InAppBillingHandler.resolveDidForServerCalls(cid, caller, surfacing)

    /**
     * Represents the outcome of a full RPN reset operation.
     */
    sealed class ResetResult {
        /** All steps completed successfully. */
        object Success : ResetResult()
        /** One of the required steps failed; [reason] is a human-readable description. */
        data class Failure(val reason: String) : ResetResult()
    }

    /** Outcome of non-destructive expired-entitlement recovery via `POST /g/ack`. */
    sealed class EntitlementRecoveryResult {
        data class Recovered(
            val tunnelRegistered: Boolean,
            internal val deviceId: String = "",
            internal val wsBytes: ByteArray? = null
        ) : EntitlementRecoveryResult()
        data class StillExpired(val reason: String) : EntitlementRecoveryResult()
        data class Failed(val reason: String) : EntitlementRecoveryResult()
    }

    private fun isExpiredOrCancelledAckError(message: String): Boolean =
        message.equals("Client error: 400", ignoreCase = true) ||
            message.contains("expired", ignoreCase = true) ||
            message.contains("cancel", ignoreCase = true)

    private fun skuForProductType(productType: String): String =
        if (productType == BillingClient.ProductType.INAPP) {
            InAppBillingHandler.ONE_TIME_PRODUCT_ID
        } else {
            InAppBillingHandler.STD_PRODUCT_ID
        }

    /**
     * True when the machine is in [SubscriptionStateMachineV2.SubscriptionState.Expired]
     * with a persisted non-revoked subscription row (excludes `NoPurchase` and `Revoked`).
     */
    fun hasExpiredSubscription(): Boolean {
        val state = subscriptionStateMachine.currentMachineState()
        val row = subscriptionStateMachine.getSubscriptionData()?.subscriptionStatus
        return state.isExpired &&
            row != null &&
            row.status != SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
    }

    /**
     * Non-destructive entitlement recovery for expired / Play-vs-server mismatched subscriptions.
     * Calls `POST /g/ack` first, falls back to `GET /g/ack` only when `POST /g/ack` succeeds
     * without a usable current `ws` payload, preserves user server selections and settings,
     * restores the state machine out of `Expired`, and enables/registers RPN when a tunnel exists.
     */
    suspend fun resyncExpiredEntitlement(): EntitlementRecoveryResult =
        entitlementRecoveryMutex.withLock {
            recoverEntitlementLocked(registerTunnel = true, resetIdentity = false)
        }

    /** Caller must hold [entitlementRecoveryMutex]. */
    private suspend fun recoverEntitlementLocked(
        registerTunnel: Boolean,
        resetIdentity: Boolean
    ): EntitlementRecoveryResult {
        val caller = if (resetIdentity) "resetAndRefetchRpn" else "recoverExpiredEntitlement"
        val playSub = InAppBillingHandler.queryPlayActivePurchase()
        val dbSub = try {
            subscriptionStatusRepository.getCurrentSubscription()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; $caller: failed to read subscription: ${e.message}", e)
            return EntitlementRecoveryResult.Failed("Failed to read subscription details")
        }

        val purchaseToken = playSub?.purchaseToken?.takeIf { it.isNotBlank() }
            ?: dbSub?.purchaseToken.orEmpty()
        val matchingDbSub = when {
            purchaseToken.isBlank() -> null
            dbSub?.purchaseToken == purchaseToken -> dbSub
            else -> runCatching {
                subscriptionStatusRepository.getByPurchaseToken(purchaseToken)
            }.getOrNull()
        }

        val revokedByRow = dbSub?.status == SubscriptionStatus.SubscriptionState.STATE_REVOKED.id &&
            dbSub.purchaseToken == purchaseToken
        val revokedByToken = matchingDbSub?.status == SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
        if (revokedByRow || revokedByToken) {
            return EntitlementRecoveryResult.Failed("Subscription was revoked")
        }

        if (purchaseToken.isBlank()) {
            return EntitlementRecoveryResult.StillExpired("No active subscription found")
        }

        val accountId = playSub?.accountId?.takeIf { it.isNotBlank() }
            ?: matchingDbSub?.accountId?.takeIf { it.isNotBlank() }
            ?: dbSub?.accountId.orEmpty()
        if (accountId.isBlank()) {
            return EntitlementRecoveryResult.StillExpired("Account information is incomplete")
        }

        val productId = playSub?.productId?.takeIf { it.isNotBlank() }
            ?: matchingDbSub?.productId.orEmpty()
        val productType = playSub?.productType ?: if (SubscriptionStateMachineV2.isInAppProduct(productId)) {
            BillingClient.ProductType.INAPP
        } else {
            BillingClient.ProductType.SUBS
        }
        val orderId = playSub?.orderId?.takeIf { it.isNotBlank() } ?: matchingDbSub?.orderId.orEmpty()
        val purchaseTimeMillis = playSub?.purchaseTimeMillis?.takeIf { it > 0L }
            ?: matchingDbSub?.purchaseTime ?: 0L
        val isAutoRenewing = playSub?.isAutoRenewing ?: when {
            SubscriptionStateMachineV2.isInAppProduct(productId) -> false
            matchingDbSub?.status == SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id -> false
            else -> true
        }

        val deviceId = (if (resetIdentity) {
            InAppBillingHandler.rebindDidForCid(accountId, caller)
        } else {
            resolveDeviceIdForServerCalls(accountId, caller, surfacing = true)
        }) ?: return EntitlementRecoveryResult.Failed("Device registration failed; try again later")

        val (ackOk, ackPayload) = try {
            billingBackendClient.acknowledgePurchase(accountId, deviceId, purchaseToken, productType)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; $caller: ack failed: ${e.message}", e)
            return EntitlementRecoveryResult.Failed(e.message ?: "Network error")
        }

        if (!ackOk) {
            return when {
                ackPayload == BillingBackendClient.ACK_MARKER_UNAUTHORIZED -> {
                    InAppBillingHandler.handleUnauthorized401(
                        ServerApiError.Operation.ACKNOWLEDGE, accountId, deviceId
                    )
                    EntitlementRecoveryResult.Failed("Device authorization failed; try again later")
                }
                ackPayload == BillingBackendClient.ACK_MARKER_CONFLICT -> {
                    InAppBillingHandler.handleConflict409(
                        ServerApiError.Operation.ACKNOWLEDGE,
                        accountId,
                        deviceId,
                        purchaseToken,
                        skuForProductType(productType),
                        ackPayload
                    )
                    EntitlementRecoveryResult.Failed("Conflicting subscription record")
                }
                isExpiredOrCancelledAckError(ackPayload) -> EntitlementRecoveryResult.StillExpired(
                    ackPayload.ifBlank { "Subscription is no longer active" }
                )
                else -> EntitlementRecoveryResult.Failed(
                    ackPayload.ifBlank { "Failed to sync entitlement" }
                )
            }
        }

        val candidateDetail = PurchaseDetail(
            productId = productId.ifBlank { skuForProductType(productType) },
            planId = matchingDbSub?.planId.orEmpty(),
            productTitle = matchingDbSub?.productTitle.orEmpty(),
            planTitle = matchingDbSub?.productTitle.orEmpty(),
            state = matchingDbSub?.state ?: 1,
            purchaseToken = purchaseToken,
            productType = productType,
            purchaseTime = "",
            purchaseTimeMillis = purchaseTimeMillis,
            isAutoRenewing = isAutoRenewing,
            accountId = accountId,
            deviceId = SubscriptionStatus.DEVICE_ID_INDICATOR,
            payload = "",
            expiryTime = matchingDbSub?.billingExpiry ?: 0L,
            status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id,
            windowDays = matchingDbSub?.windowDays ?: 0,
            orderId = orderId
        )

        val ackWsBytes = if (isPayloadUsable(ackPayload) && isPayloadEntitlementCurrent(ackPayload)) {
            extractWsObject(ackPayload)
        } else {
            null
        }
        var freshPayload = if (ackWsBytes != null) ackPayload else ""
        var freshExpiry = if (ackWsBytes != null) {
            runCatching { parseWsExpiryMs(JSONObject(String(ackWsBytes))) ?: 0L }.getOrDefault(0L)
        } else {
            0L
        }
        var freshWindowDays = matchingDbSub?.windowDays ?: 0
        if (freshPayload.isNotEmpty() &&
            productType == BillingClient.ProductType.INAPP &&
            freshExpiry <= System.currentTimeMillis()
        ) {
            freshPayload = ""
            freshExpiry = 0L
        }

        if (freshPayload.isEmpty()) {
            val queryResult = try {
                billingBackendClient.queryEntitlement(accountId, deviceId, candidateDetail, purchaseToken)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "$TAG; $caller: follow-up query failed: ${e.message}")
                return EntitlementRecoveryResult.Failed(e.message ?: "Failed to fetch entitlement")
            }
            when (queryResult) {
                is QueryEntitlementResult.Success -> {
                    freshPayload = queryResult.purchase.payload
                    freshExpiry = queryResult.purchase.expiryTime
                    if (queryResult.purchase.windowDays > 0) {
                        freshWindowDays = queryResult.purchase.windowDays
                    }
                }
                is QueryEntitlementResult.Unauthorized -> {
                    InAppBillingHandler.handleUnauthorized401(
                        ServerApiError.Operation.ACKNOWLEDGE, accountId, deviceId
                    )
                    return EntitlementRecoveryResult.Failed("Device authorization failed; try again later")
                }
                is QueryEntitlementResult.Conflict -> {
                    InAppBillingHandler.handleConflict409(
                        ServerApiError.Operation.ACKNOWLEDGE,
                        accountId,
                        deviceId,
                        purchaseToken,
                        skuForProductType(productType),
                        "Conflict: 409"
                    )
                    return EntitlementRecoveryResult.Failed("Conflicting subscription record")
                }
                is QueryEntitlementResult.Expired -> {
                    runCatching { subscriptionStateMachine.subscriptionExpired(purchaseToken) }
                    return EntitlementRecoveryResult.StillExpired("Subscription is no longer active")
                }
                is QueryEntitlementResult.Failure,
                is QueryEntitlementResult.Transient ->
                    return EntitlementRecoveryResult.Failed("Failed to fetch entitlement from server")
            }
        }

        if (freshPayload.isEmpty()) {
            return EntitlementRecoveryResult.StillExpired("Server returned an empty entitlement")
        }
        if (!isPayloadUsable(freshPayload) || !isPayloadEntitlementCurrent(freshPayload)) {
            return EntitlementRecoveryResult.StillExpired("Server did not return an active entitlement")
        }

        val wasExpired = subscriptionStateMachine.currentMachineState().isExpired ||
            dbSub?.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id ||
            matchingDbSub?.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id

        val wsBytes = ackWsBytes ?: extractWsObject(freshPayload)
        val commitError = withContext(NonCancellable) {
            if (resetIdentity) {
                runCatching {
                    val folder = getRpnFolder() ?: return@runCatching
                    val stateFile = File(folder, getConfigFileName(WIN_ID))
                    winFileMutex.withLock {
                        if (stateFile.exists()) stateFile.delete()
                    }
                }.onFailure { e ->
                    Logger.w(LOG_TAG_PROXY, "$TAG; $caller: failed clearing stale win_state.json: ${e.message}")
                }
            }
            try {
                storeWinEntitlement(freshPayload)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; $caller: storeWinEntitlement failed: ${e.message}", e)
                return@withContext "Failed to store new entitlement"
            }

            val now = System.currentTimeMillis()
            val restoredExpiry = when {
                freshExpiry > now && freshExpiry != Long.MAX_VALUE -> freshExpiry
                productType == BillingClient.ProductType.SUBS -> Long.MAX_VALUE
                else -> matchingDbSub?.billingExpiry ?: 0L
            }
            val restoredDetail = candidateDetail.copy(
                payload = freshPayload,
                expiryTime = restoredExpiry,
                isAutoRenewing = isAutoRenewing,
                status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id,
                windowDays = freshWindowDays
            )

            if (!resetIdentity || wasExpired || dbSub == null || matchingDbSub == null ||
                !subscriptionStateMachine.hasValidSubscription()
            ) {
                if (!subscriptionStateMachine.recoverExpiredSubscription(restoredDetail)) {
                    return@withContext "Unable to restore subscription state"
                }
                if (!appConfig.getBraveMode().isDnsFirewallMode()) {
                    appConfig.changeBraveMode(AppConfig.BraveMode.DNS_FIREWALL.mode)
                }
                setRpnMode(RpnMode.ANTI_CENSORSHIP)
                setRpnState(RpnState.ENABLED)
            } else {
                try {
                    val refreshed = subscriptionStateMachine.refreshPayloadForToken(
                        purchaseToken, freshPayload, restoredDetail
                    )
                    if (!refreshed) {
                        runCatching {
                            subscriptionStatusRepository.updateDeveloperPayload(
                                matchingDbSub.id, freshPayload, System.currentTimeMillis()
                            )
                        }.onFailure { e ->
                            Logger.w(LOG_TAG_PROXY, "$TAG; $caller: DB payload update failed (non-fatal): ${e.message}")
                        }
                    }
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; $caller: state machine update failed (non-fatal): ${e.message}")
                }
            }
            null
        }
        if (commitError != null) {
            return EntitlementRecoveryResult.Failed(commitError)
        }

        if (!registerTunnel || !VpnController.hasTunnel()) {
            return EntitlementRecoveryResult.Recovered(
                tunnelRegistered = false,
                deviceId = deviceId,
                wsBytes = wsBytes
            )
        }

        val entitlementBytes = wsBytes ?: getWinEntitlement()
        val registered = if (entitlementBytes != null && entitlementBytes.isNotEmpty()) {
            try {
                registerOrUpdateUnderLock(
                    entitlementBytes,
                    serverVerifiedFresh = true,
                    deviceId = deviceId,
                    forceReRegister = true,
                    freshEntitlement = true
                )
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; $caller: registration failed: ${e.message}", e)
                false
            }
        } else {
            false
        }
        if (registered) {
            val cachedServers = runCatching { getCachedWinServers() }.getOrDefault(emptyList())
            if (cachedServers.none { !it.id.equals(AUTO_SERVER_ID, true) }) {
                val servers = runCatching { fetchAndConstructWinLocations().first }.getOrDefault(emptySet())
                if (servers.isNotEmpty()) {
                    runCatching { syncWinServers(servers) }
                }
            }
            runCatching { VpnController.handleRpnProxies() }
        }
        return EntitlementRecoveryResult.Recovered(
            tunnelRegistered = registered,
            deviceId = deviceId,
            wsBytes = wsBytes
        )
    }

    /**
     * Performs a full 5-step clean-slate RPN reset: recovers identity & entitlement via
     * [recoverEntitlementLocked], re-registers WIN in the tunnel, clears user selections
     * and RPN preferences, stops remote services, and syncs the server list.
     */
    suspend fun resetAndRefetchRpn(): ResetResult = entitlementRecoveryMutex.withLock {
        Logger.i(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: starting 5-step clean-slate reset")

        val recovery = when (val res = recoverEntitlementLocked(registerTunnel = false, resetIdentity = true)) {
            is EntitlementRecoveryResult.StillExpired -> return@withLock ResetResult.Failure(res.reason)
            is EntitlementRecoveryResult.Failed -> return@withLock ResetResult.Failure(res.reason)
            is EntitlementRecoveryResult.Recovered -> res
        }
        val deviceId = recovery.deviceId

        val entitlementBytes = recovery.wsBytes ?: getWinEntitlement()
        if (entitlementBytes == null || entitlementBytes.isEmpty()) {
            Logger.e(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: entitlement bytes unavailable after store, cannot register")
            return@withLock ResetResult.Failure("Failed to register with tunnel")
        }

        val registered = try {
            registerOrUpdateUnderLock(
                entitlementBytes,
                serverVerifiedFresh = true,
                deviceId = deviceId,
                forceReRegister = true,
                freshEntitlement = true
            )
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: tunnel registration failed: ${e.message}", e)
            return@withLock ResetResult.Failure("Failed to register with tunnel")
        }
        if (!registered) {
            Logger.e(
                LOG_TAG_PROXY,
                "$TAG; resetAndRefetchRpn: tunnel registration failed (timed out or tunnel returned null after ${WIN_REGISTRATION_TIMEOUT_MS}ms)"
            )
            return@withLock ResetResult.Failure("Failed to register with tunnel")
        }
        Logger.i(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: re-registered with tunnel")

        // Clear all user-specific server state (selections, favourites, selection counts)
        // before syncing so the rebuilt cache starts from a clean slate.
        try {
            countryConfigRepo.resetUserSelections()
            // Mirror the DB reset into the in-memory cache immediately so nothing races
            // between the DB write and the cache rebuild inside syncWinServers().
            winCacheMutex.withLock {
                winServersCache.forEach { server ->
                    if (!server.id.equals(AUTO_SERVER_ID, true)) {
                        server.isEnabled = false
                        server.isFavourite = false
                    }
                }
            }
            Logger.i(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: user selections cleared from DB and cache")
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: resetUserSelections failed (non-fatal): ${e.message}")
        }

        // Restore configuration persistent-state values to their defaults.
        persistentState.rpnDnsTunTypes = DnsMode.DEFAULT.tunType
        persistentState.rpnConfigHandlingManual = false
        persistentState.rpnAlwaysChangeIdentity = false
        persistentState.rpnPort = 0
        persistentState.clearNonAutoRemoteServicePorts()
        VpnController.stopAllRemoteServices()
        Logger.i(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: persistent-state config restored to defaults")

        val (servers, _) = fetchAndConstructWinLocations()

        if (servers.isNotEmpty()) {
            syncWinServers(servers)
            Logger.i(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: synced ${servers.size} servers")
        } else {
            Logger.w(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: no servers returned after reset")
        }

        runCatching { VpnController.handleRpnProxies() }

        Logger.i(LOG_TAG_PROXY, "$TAG; resetAndRefetchRpn: complete, servers=${servers.size}")
        ResetResult.Success
    }

    /**
     * Update both billingExpiry and accountExpiry for the current active subscription.
     *
     * Use this after a successful acknowledgement from the server that returns updated
     * expiry values for the billing period and the account-access period.
     *
     * @param newBillingExpiry  New billing-period expiry epoch-millis (0 = no change).
     * @param newAccountExpiry  New account-access expiry epoch-millis (0 = no change).
     * @return `true` if all requested updates succeeded.
     */
    suspend fun updateBillingAndAccountExpiry(
        newBillingExpiry: Long,
        newAccountExpiry: Long,
        purchaseToken: String = ""
    ): Boolean {
        if (newBillingExpiry <= 0L && newAccountExpiry <= 0L) {
            Logger.w(LOG_TAG_PROXY, "$TAG; updateBillingAndAccountExpiry: both values are 0, skipping")
            return false
        }
        return try {
            val current = if (purchaseToken.isNotBlank()) {
                subscriptionStatusRepository.getByPurchaseToken(purchaseToken)
                    ?: subscriptionStatusRepository.getCurrentSubscription()
            } else {
                subscriptionStatusRepository.getCurrentSubscription()
            }
            if (current == null) {
                Logger.w(LOG_TAG_PROXY, "$TAG; updateBillingAndAccountExpiry: no active subscription found")
                return false
            }
            val now = System.currentTimeMillis()
            var ok = true
            if (newBillingExpiry > 0L) {
                val r = subscriptionStatusRepository.updateBillingExpiry(current.id, newBillingExpiry, now)
                if (r <= 0) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; updateBillingAndAccountExpiry: billingExpiry update failed for id=${current.id}")
                    ok = false
                }
            }
            if (newAccountExpiry > 0L) {
                val r = subscriptionStatusRepository.updateAccountExpiry(current.id, newAccountExpiry, now)
                if (r <= 0) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; updateBillingAndAccountExpiry: accountExpiry update failed for id=${current.id}")
                    ok = false
                }
            }
            if (ok) Logger.i(LOG_TAG_PROXY, "$TAG; updateBillingAndAccountExpiry: billing=$newBillingExpiry, account=$newAccountExpiry for id=${current.id}")
            ok
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; updateBillingAndAccountExpiry: error: ${e.message}", e)
            false
        }
    }

    /**
     * Extracts the "ws" JSON object from a payload string.
     *
     * The payload can arrive in two shapes:
     *
     * Shape 1 – full purchase originalJson (from Play Billing's Purchase.getOriginalJson()).
     *   The "ws" object is nested inside the "developerPayload" string value which is itself
     *   a JSON string that must be parsed a second time:
     *   { ..., "developerPayload": "{\"ws\":{...}}", ... }
     *
     * Shape 2 – already-extracted developerPayload string stored in the DB.
     *   The "ws" object is top-level inside this string:
     *   { "ws": { "cid": "...", "sessiontoken": "...", "expiry": "...", ... } }
     *
     * Both shapes are handled: try top-level "ws" first; if absent, look inside
     * "developerPayload" for a nested "ws".
     */
    fun extractWsObject(payload: String): ByteArray? {
        if (payload.isEmpty()) return null
        return try {
            val json = JSONObject(payload)

            // Shape 2: "ws" is top-level (already-extracted developerPayload).
            val ws = json.optJSONObject("ws")
            if (ws != null) return ws.toString().toByteArray()

            // Shape 1: "ws" is embedded inside the "developerPayload" string value.
            val devPayloadStr = json.optString("developerPayload", "")
            if (devPayloadStr.isNotEmpty()) {
                val devPayloadJson = JSONObject(devPayloadStr)
                val wsFromDev = devPayloadJson.optJSONObject("ws")
                if (wsFromDev != null) return wsFromDev.toString().toByteArray()
            }

            Logger.w(LOG_TAG_PROXY, "$TAG; extractWsObject: ws not found in payload")
            null
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; extractWsObject: failed to parse payload ($payload): ${e.message}")
            null
        }
    }

    suspend fun storeWinEntitlement(payload: String) {
        // Store the win entitlement in a file and the path in serverResponsePath
        if (payload.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; storeWinEntitlement: payload is empty, skipping")
            return
        }

        try {
            // Use extractWsObject to handle both payload shapes:
            // Shape 1: full purchase originalJson  → ws nested inside developerPayload
            // Shape 2: already-extracted payload   → ws is top-level
            val ws = extractWsObject(payload)
            if (ws == null) {
                Logger.e(LOG_TAG_PROXY, "$TAG; storeWinEntitlement: ws object not found in payload")
                if (DEBUG) Logger.d(LOG_TAG_PROXY, "$TAG; storeWinEntitlement: payload content: $payload")
                return
            }

            val fileName = getJsonResponseFileName(WIN_ID)
            val folder = getRpnFolder()
            if (folder == null) {
                Logger.e(LOG_TAG_PROXY, "$TAG; storeWinEntitlement: failed to get rpn folder")
                return
            }

            val file = File(folder, fileName)
            // Serialize against concurrent migrateOneRpnFile / updateWinConfigState writers
            // targeting the same internal path (EncryptedFileManager.write is non-atomic
            // delete-then-write; interleaving can leave a corrupt/missing file or let stale
            // migration bytes overwrite fresh payment bytes).
            val res = winFileMutex.withLock {
                try {
                    EncryptedFileManager.write(applicationContext, ws, file)
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; storeWinEntitlement: exception writing file: ${e.message}", e)
                    false
                }
            }

            if (!res) {
                Logger.e(LOG_TAG_PROXY, "$TAG; storeWinEntitlement: failed to write file: ${file.absolutePath}")
                return
            }

            // update the winConfig with the file path
            val winProxy = try {
                db.getProxyById(WIN_ID)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; storeWinEntitlement: failed to get win proxy from DB: ${e.message}", e)
                null
            }

            val ll = if (winProxy != null) {
                winProxy.serverResPath = file.absolutePath
                try {
                    db.update(winProxy)
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; storeWinEntitlement: failed to update win proxy: ${e.message}", e)
                    -1
                }
            } else {
                // insert a new proxy entry if it doesn't exist
                val newWinProxy = RpnProxy(
                    id = WIN_ID,
                    name = WIN_NAME,
                    configPath = "",
                    serverResPath = file.absolutePath,
                    isActive = true,
                    isLockdown = false,
                    createdTs = System.currentTimeMillis(),
                    modifiedTs = System.currentTimeMillis(),
                    misc = "",
                    tunId = "",
                    latency = 0,
                    lastRefreshTime = System.currentTimeMillis()
                )
                try {
                    db.insert(newWinProxy).toInt()
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; storeWinEntitlement: failed to insert win proxy: ${e.message}", e)
                    -1
                }
            }
            if (ll < 0) {
                Logger.w(LOG_TAG_PROXY, "$TAG; error updating win proxy in db, result: $ll")
            } else {
                Logger.i(LOG_TAG_PROXY, "$TAG; win proxy updated in db, result: $ll")
            }
            Logger.i(LOG_TAG_PROXY, "$TAG; win entitlement stored in file: $fileName, result: $res")
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; error storing win configs: ${e.message}", e)
        }
    }

    fun getRpnProductId(): String {
        return subscriptionStateMachine.getSubscriptionData()?.purchaseDetail?.productId.orEmpty()
    }

    enum class RpnType(val id: Int) {
        EXIT(0),
        WIN(1);

        companion object {
            fun fromId(id: Int) = entries.first { it.id == id }
        }
    }

    data class RpnProps(val id: String, val status: Int, val type: String, val addr: String, val created: Long, val expires: Long, val who: String, val locations: RpnServers) {
        override fun toString(): String {
            val cts = getTime(created)
            val ets = getTime(expires)
            val s = applicationContext.getString(UIUtils.getProxyStatusStringRes(status))
            return "id = $id\nstatus = $s\ntype = $type\naddr = $addr\ncreated = $cts\nexpires = $ets\nwho = $who\nlocations = $locations"
        }
    }

    // win update() outcome: null is success (previous state stands), only errors retry
    sealed class WinUpdateResult {
        data class Updated(val bytes: ByteArray) : WinUpdateResult()
        object NoChange : WinUpdateResult()
        data class Failed(val reason: String?) : WinUpdateResult()
    }

    private fun getTime(time: Long): String {
        return  Utilities.convertLongToTime(time, Constants.TIME_FORMAT_4)
    }

    suspend fun load(): Int {
        // need to read the filepath from database and load the file
        // there will be an entry in the database for each RPN proxy

        // One-time relocation of WIN encrypted files from external to internal storage.
        // Runs before we iterate the proxies so the DB paths are already repointed by
        // the time the load loop reads them. Failures are swallowed internally and do
        // not block startup.
        try {
            migrateRpnFilesToInternalIfNeeded()
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; load: rpn storage migration threw, continuing: ${e.message}", e)
        }

        val rp = try {
            db.getAllProxies()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; init load, failed to get proxies from DB: ${e.message}", e)
            emptyList()
        }
        Logger.i(LOG_TAG_PROXY, "$TAG; init load, db size: ${rp.size}")
        rp.forEach {
            try {
                if (it.configPath.isEmpty() && it.id != WIN_ID) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; load, config path is empty for ${it.name}")
                    return@forEach
                }

                val cfgFile = File(it.configPath)
                if (!cfgFile.exists() && it.id != WIN_ID) { // win proxy is handled differently
                    Logger.w(LOG_TAG_PROXY, "$TAG; load, file not found: ${it.configPath} for ${it.name}")
                    return@forEach
                }
                when (it.id) {
                    WIN_ID -> {
                        // read the win entitlement file
                        if (it.serverResPath.isEmpty()) {
                            Logger.w(LOG_TAG_PROXY, "$TAG; load, win serverResPath is empty")
                            return@forEach
                        }
                        val entitlementFile = File(it.serverResPath)
                        val entitlement = winFileMutex.withLock {
                            if (entitlementFile.exists()) {
                                try {
                                    EncryptedFileManager.readByteArray(applicationContext, entitlementFile)
                                } catch (e: EncryptionException.DecryptionFailed) {
                                    // Keyset mismatch (signing-key change / keyset reset / cross-file
                                    // cascade). Delete the orphaned file so it is not re-read and
                                    // re-failed on every load; registerProxy will re-derive it from
                                    // the DB payload / server on the next registration cycle.
                                    Logger.w(LOG_TAG_PROXY, "$TAG; load, win entitlement file (key mismatch), deleting: ${entitlementFile.absolutePath}", e)
                                    if (!entitlementFile.delete()) {
                                        Logger.w(LOG_TAG_PROXY, "$TAG; load, failed to delete win entitlement file (key mismatch): ${entitlementFile.absolutePath}")
                                    }
                                    byteArrayOf()
                                } catch (e: Exception) {
                                    Logger.e(LOG_TAG_PROXY, "$TAG; load, error reading win entitlement file: ${e.message}")
                                    byteArrayOf()
                                }
                            } else {
                                Logger.w(LOG_TAG_PROXY, "$TAG; load, win entitlement file not found: ${it.serverResPath}")
                                byteArrayOf()
                            }
                        }

                        Logger.i(LOG_TAG_PROXY, "$TAG; load, win entitlement loaded, size: ${entitlement.size} bytes")

                        val state = winFileMutex.withLock {
                            if (cfgFile.exists()) {
                                try {
                                    EncryptedFileManager.readByteArray(applicationContext, cfgFile)
                                } catch (e: EncryptionException.DecryptionFailed) {
                                    // Same keyset-mismatch handling as the entitlement file: delete
                                    // the orphaned state file so the next registration rewrites it.
                                    Logger.w(LOG_TAG_PROXY, "$TAG; load, win state file (key mismatch), deleting: ${cfgFile.absolutePath}", e)
                                    if (!cfgFile.delete()) {
                                        Logger.w(LOG_TAG_PROXY, "$TAG; load, failed to delete win state file (key mismatch): ${cfgFile.absolutePath}")
                                    }
                                    byteArrayOf()
                                } catch (e: Exception) {
                                    Logger.e(LOG_TAG_PROXY, "$TAG; load, error reading win state file (${cfgFile.absolutePath}): ${e.message}")
                                    byteArrayOf()
                                }
                            } else {
                                Logger.d(LOG_TAG_PROXY, "$TAG; load, win state file not found: ${it.configPath}")
                                byteArrayOf()
                            }
                        }

                        Logger.i(LOG_TAG_PROXY, "$TAG; load, win state loaded, size: ${state.size} bytes")
                    }
                }
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "$TAG; err loading rpn proxy: ${it.name}, ${e.message}")
            }
        }

        // Populate WIN servers cache from DB at startup
        try {
            // Ensure AUTO server exists in database
            ensureAutoServerExists()

            val dbServers = countryConfigRepo.getAllConfigs()
            winCacheMutex.withLock {
                winServersCache.clear()
                winServersCache.addAll(dbServers)
            }
            Logger.i(LOG_TAG_PROXY, "$TAG; load: cached ${dbServers.size}, WIN servers from DB (AUTO server ensured)")
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; load: failed to cache WIN servers: ${e.message}")
        }

        return rp.size
    }

    // This function is also called from RpnProxiesUpdateWorker
    suspend fun registerProxy(type: RpnType): Boolean {
        return registerProxy(type, forceReRegister = false)
    }

    suspend fun registerProxy(type: RpnType, forceReRegister: Boolean): Boolean {
        // in case of update failure, call register with null
        Logger.i(LOG_TAG_PROXY, "$TAG; registerProxy: ENTER, type=$type")
        when (type) {
            RpnType.WIN -> {
                // check if state is there if not, fetch the entitlement
                var entitlementBytes = getWinEntitlement() // fetch existing win entitlement
                Logger.i(LOG_TAG_PROXY, "$TAG; registerProxy: entitlement sz=${entitlementBytes?.size ?: "null"}")
                var isEntitlementBytesAvailable = entitlementBytes != null && entitlementBytes.isNotEmpty()
                var entitlementFromServer = false
                // an expired-but-present entitlement also triggers a server query
                val entitlementStale = isEntitlementBytesAvailable &&
                        !isWsBytesEntitlementCurrent(entitlementBytes)
                if (entitlementStale) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; registerProxy: stored entitlement is expired, querying server entitlement")
                }
                if (!isEntitlementBytesAvailable || entitlementStale) {
                    Logger.w(
                        LOG_TAG_PROXY, "$TAG; registerProxy: state/entitlement payload is empty, querying server entitlement")
                    val sub = try {
                        subscriptionStatusRepository.getCurrentSubscription()
                    } catch (_: Exception) {
                        null
                    }
                    val accountId = sub?.accountId.orEmpty()
                    Logger.i(LOG_TAG_PROXY, "$TAG; registerProxy: server-entitlement sub=${if (sub != null) "present" else "null"}, accountIdLen=${accountId.length}, purchaseTokenLen=${sub?.purchaseToken?.length ?: 0}")
                    // sub.deviceId holds only the sentinel indicator "pip/identity.json"
                    val deviceId = if (accountId.isNotEmpty()) {
                        resolveDeviceIdForServerCalls(accountId, "registerProxy", surfacing = false).orEmpty()
                    } else ""
                    val purchaseToken = sub?.purchaseToken.orEmpty()
                    if (accountId.isNotEmpty() && purchaseToken.isNotEmpty() && deviceId.isNotEmpty()) {
                        Logger.i(
                            LOG_TAG_PROXY,
                            "$TAG; registerProxy: accountId+purchaseToken present, calling queryEntitlementFromServer"
                        )
                        try {
                            val fakePurchase = PurchaseDetail(
                                productId = sub?.productId.orEmpty(),
                                planId = sub?.planId.orEmpty(),
                                productTitle = sub?.productTitle.orEmpty(),
                                planTitle = sub?.productTitle.orEmpty(),
                                state = sub?.state ?: 0,
                                purchaseToken = purchaseToken,
                                productType = if (SubscriptionStateMachineV2.isInAppProduct(sub?.productId.orEmpty())) {
                                    BillingClient.ProductType.INAPP
                                } else {
                                    BillingClient.ProductType.SUBS
                                },
                                purchaseTime = "",
                                purchaseTimeMillis = sub?.purchaseTime ?: 0L,
                                isAutoRenewing = false,
                                accountId = accountId,
                                // Store only the sentinel
                                // Callers that need the actual ID use billingBackendClient.reconcileDidForCid(cid).
                                deviceId = if (deviceId.isNotBlank()) SubscriptionStatus.DEVICE_ID_INDICATOR else "",
                                payload = "",
                                expiryTime = sub?.billingExpiry ?: 0L,
                                status = sub?.status ?: 0,
                                windowDays = sub?.windowDays ?: 0,
                                orderId = sub?.orderId.orEmpty()
                            )
                            val updated = InAppBillingHandler.queryEntitlementFromServer(
                                accountId,
                                deviceId,
                                fakePurchase
                            )
                            Logger.i(
                                LOG_TAG_PROXY,
                                "$TAG; registerProxy: queryEntitlementFromServer returned payloadLen=${updated.payload.length}"
                            )
                            if (updated.payload.isNotEmpty()) {
                                Logger.i(
                                    LOG_TAG_PROXY,
                                    "$TAG; registerProxy: server query succeeded, storing entitlement"
                                )
                                // Same keyset-mismatch fallback as the DB-payload branch:
                                // capture the in-memory entitlement bytes before the
                                // encrypted-disk round-trip so registration can proceed
                                // even when the read-back fails after an install/update.
                                val wsBytes = extractWsObject(updated.payload)
                                storeWinEntitlement(updated.payload)
                                entitlementBytes = wsBytes ?: getWinEntitlement()
                                if (entitlementBytes == null || entitlementBytes.isEmpty()) {
                                    Logger.w(
                                        LOG_TAG_PROXY,
                                        "$TAG; registerProxy: no entitlement bytes after server re-store (payloadLen=${updated.payload.length})"
                                    )
                                }
                                entitlementFromServer = isWsBytesEntitlementCurrent(wsBytes)
                            } else {
                                Logger.w(
                                    LOG_TAG_PROXY,
                                    "$TAG; registerProxy: server query returned empty payload, cannot recover entitlement"
                                )
                            }
                        } catch (e: Exception) {
                            Logger.e(
                                LOG_TAG_PROXY,
                                "$TAG; registerProxy: server entitlement query failed: ${e.message}",
                                e
                            )
                        }
                    } else {
                        Logger.w(
                            LOG_TAG_PROXY,
                            "$TAG; registerProxy: accountId, purchaseToken or did empty, skipping server entitlement query " +
                                "(accountIdEmpty=${accountId.isEmpty()}, purchaseTokenEmpty=${purchaseToken.isEmpty()}, didEmpty=${deviceId.isEmpty()})"
                        )
                    }
                }
                isEntitlementBytesAvailable = entitlementBytes != null && entitlementBytes.isNotEmpty()

                val registrationBytes = entitlementBytes
                if (!isEntitlementBytesAvailable || registrationBytes == null || registrationBytes.isEmpty()) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; registerProxy: win entitlement unavailable after all recovery attempts, cannot register")
                    return false
                }

                Logger.i(LOG_TAG_PROXY, "$TAG; registerProxy: calling VpnController.isWinRegistered()")
                var ok = true
                var storedDid = billingBackendClient.peekStoredDid()
                var recoveryCid = ""
                var recoverySource = "none"
                if (storedDid.isBlank()) {
                    val entitlementCid = try {
                        JSONObject(String(registrationBytes)).optString("cid").trim()
                    } catch (e: Exception) {
                        Logger.w(LOG_TAG_PROXY, "$TAG; registerProxy: entitlement cid parse failed: ${e.message}")
                        ""
                    }
                    if (entitlementCid.isNotBlank()) {
                        recoveryCid = entitlementCid
                        recoverySource = "entitlement"
                    } else {
                        val sub = try {
                            subscriptionStatusRepository.getCurrentSubscription()
                        } catch (e: Exception) {
                            Logger.w(LOG_TAG_PROXY, "$TAG; registerProxy: did-recovery sub read failed: ${e.message}")
                            null
                        }
                        recoveryCid = sub?.accountId.orEmpty()
                        if (recoveryCid.isNotBlank()) recoverySource = "subscription"
                    }
                    if (recoveryCid.isNotBlank()) {
                        storedDid = resolveDeviceIdForServerCalls(recoveryCid, "registerProxy", surfacing = false).orEmpty()
                        Logger.i(
                            LOG_TAG_PROXY,
                            "$TAG; registerProxy: stored did blank, recovery source=$recoverySource " +
                                "cid=${recoveryCid.take(8)} " +
                                "resolved=${storedDid.isNotEmpty()}"
                        )
                    } else {
                        Logger.w(
                            LOG_TAG_PROXY,
                            "$TAG; registerProxy: stored did blank, no purchase cid available for recovery"
                        )
                    }
                }
                val payloadCid = if (recoveryCid.isNotBlank()) {
                    recoveryCid
                } else {
                    val firestackCid = if (storedDid.isBlank()) {
                        ""
                    } else {
                        try {
                            VpnController.getEntitlementDetails(registrationBytes, storedDid)?.cid()
                        } catch (e: Exception) {
                            Logger.w(LOG_TAG_PROXY, "$TAG; registerProxy: payload cid parse failed: ${e.message}")
                            null
                        }.orEmpty()
                    }
                    firestackCid.ifBlank {
                        try {
                            JSONObject(String(registrationBytes)).optString("cid").trim()
                        } catch (_: Exception) {
                            ""
                        }
                    }
                }

                // bind the DID to the entitlement CID before registration.
                val didResult = billingBackendClient.didForCid(payloadCid, mintIfMissing = true)
                val deviceId = when {
                    didResult.isSuccess -> didResult.deviceId
                    didResult.errorCode == BillingBackendClient.DID_REBIND_REFUSED -> {
                        resolveDeviceIdForServerCalls(payloadCid, "registerProxy", surfacing = true)
                            ?: return false
                    }
                    else -> {
                        Logger.e(
                            LOG_TAG_PROXY,
                            "$TAG; registerProxy: no did bound to the entitlement's cid " +
                                "(cid=${payloadCid.take(8)}, code=${didResult.errorCode}); refusing WIN " +
                                "registration rather than sending a pair the server will reject"
                        )
                        if (payloadCid.isBlank() || didResult.errorCode != 401) {
                            InAppBillingHandler.postDeviceNotRegisteredError(payloadCid, didResult.errorCode)
                        }
                        return false
                    }
                }
                Logger.i(
                    LOG_TAG_PROXY,
                    "$TAG; registerProxy: did resolved len=${deviceId.length} (payloadCidLen=${payloadCid.length}, ent bytes=${registrationBytes.size})"
                )
                val finalBytes = registrationBytes
                if (!entitlementFromServer) {
                    val expiryMs = try {
                        parseWsExpiryMs(JSONObject(String(finalBytes)))
                    } catch (e: Exception) {
                        null
                    }
                    if (expiryMs != null && expiryMs <= System.currentTimeMillis()) {
                        Logger.w(LOG_TAG_PROXY, "$TAG; registerProxy: stored entitlement expired (expiry=$expiryMs) and no server refresh in hand; refusing registration")
                        return false
                    }
                }
                ok = registerOrUpdateUnderLock(
                    finalBytes,
                    serverVerifiedFresh = entitlementFromServer,
                    deviceId = deviceId,
                    forceReRegister = forceReRegister,
                    freshEntitlement = entitlementFromServer
                )
                if (!ok) return false
                // Fetch servers from API and sync to database and cache
                val (servers, removedSelectedIds) = fetchAndConstructWinLocations()
                if (servers.isEmpty()) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; no win servers found, retry")
                    retryLocationFetch()
                } else {
                    syncWinServers(servers)
                    // Notify about removed servers if any were selected
                    if (removedSelectedIds.isNotEmpty()) {
                        Logger.w(LOG_TAG_PROXY, "$TAG; ${removedSelectedIds.size} selected servers were removed from the list")
                        // Notification will be shown by ServerSelectionFragment when it detects the change
                    }
                }
                return ok
            }

            else -> {
                Logger.e(LOG_TAG_PROXY, "$TAG; err; invalid type for register: $type")
                return false
            }
        }
    }

    /**
     * Calls [VpnController.registerAndFetchWinConfig] bounded by [WIN_REGISTRATION_TIMEOUT_MS].
     * Returns the registration bytes, or null on timeout / tunnel failure. On a null return
     * the caller must distinguish "concurrent call already registered WIN" (re-check
     * [VpnController.isWinRegistered]) from a genuine failure.
     *
     * Holds no lock: a timeout here never blocks other callers.
     */
    private suspend fun registerAndFetchWinWithTimeout(
        entitlementBytes: ByteArray?,
        stateBytes: ByteArray?,
        deviceId: String,
        label: String
    ): ByteArray? {
        val start = System.currentTimeMillis()
        // withTimeout cannot cancel a blocked JNI call; callers hold winRegistrationMutex across this (pre-existing)
        val result = try {
            withTimeout(WIN_REGISTRATION_TIMEOUT_MS.milliseconds) {
                VpnController.registerAndFetchWinConfig(entitlementBytes, stateBytes, deviceId)
            }
        } catch (e: TimeoutCancellationException) {
            Logger.e(
                LOG_TAG_PROXY,
                "$TAG; registerProxy: $label registerAndFetchWinConfig timed out after ${WIN_REGISTRATION_TIMEOUT_MS}ms (non-fatal for other callers): ${e.message}",
                e
            )
            null
        }
        Logger.i(
            LOG_TAG_PROXY,
            "$TAG; registerProxy: $label registerAndFetchWinConfig returned ${result?.size ?: "null"} bytes in ${System.currentTimeMillis() - start}ms"
        )
        return result
    }

    private suspend fun registerOrUpdateUnderLock(
        entitlementBytes: ByteArray,
        serverVerifiedFresh: Boolean,
        deviceId: String,
        forceReRegister: Boolean = false,
        freshEntitlement: Boolean = false
    ): Boolean {
        var ok = true
        winRegistrationMutex.withLock {
            // re-check: a concurrent caller may have just refreshed
            val registered = VpnController.isWinRegistered()
            val stale = registered && isTunnelEntitlementStale()
            if (registered && !stale && !forceReRegister) {
                Logger.i(LOG_TAG_PROXY, "$TAG; registerOrUpdateUnderLock: WIN registered with a current entitlement, skipping")
                return@withLock
            }
            if (registered && stale && !serverVerifiedFresh && !forceReRegister) {
                Logger.w(LOG_TAG_PROXY, "$TAG; registerOrUpdateUnderLock: WIN stale but no server-verified fresh entitlement in hand; leaving registration untouched")
                return@withLock
            }
            val label = if (registered) "refresh" else "first"
            var unregisterFailed = false
            if (registered) {
                try {
                    VpnController.unregisterWin()
                    Logger.i(LOG_TAG_PROXY, "$TAG; registerOrUpdateUnderLock($label): unregistered stale WIN")
                } catch (e: Exception) {
                    unregisterFailed = true
                    Logger.w(LOG_TAG_PROXY, "$TAG; registerOrUpdateUnderLock($label): unregister failed (non-fatal): ${e.message}")
                }
            }
            val stateBytes = if (freshEntitlement) null else getWinExistingStateData()
            val regBytes = registerAndFetchWinWithTimeout(entitlementBytes, stateBytes, deviceId, label)
            if (regBytes == null && (unregisterFailed || !VpnController.isWinRegistered())) {
                Logger.e(LOG_TAG_PROXY, "$TAG; registerOrUpdateUnderLock($label): registration failed (bytes null)")
                ok = false
                return@withLock
            }
            if (regBytes != null) {
                ok = updateWinConfigState(regBytes)
            }
        }
        return ok
    }

    /** Outcome of [refreshWinEntitlement]; callers own deactivation/enablement decisions. */
    private sealed interface WinRefreshOutcome {
        data object Fresh : WinRefreshOutcome

        data object StillStale : WinRefreshOutcome

        data class ServerExpired(val token: String) : WinRefreshOutcome

        data object Unverified : WinRefreshOutcome
    }

    /** Verdicts from the entitlement server after explicit outcome mapping (no fail-safe collapse). */
    private sealed interface WinServerVerdict {
        data class Current(val purchase: PurchaseDetail) : WinServerVerdict

        data object ServerExpired : WinServerVerdict

        data object Unverified : WinServerVerdict
    }

    // explicit server verdicts; queryEntitlementFromServer's fail-safe pass-through must not feed decisions
    private suspend fun queryWinEntitlementVerdict(
        accountId: String,
        deviceId: String,
        purchaseDetail: PurchaseDetail
    ): WinServerVerdict {
        return try {
            when (val result = billingBackendClient.queryEntitlement(accountId, deviceId, purchaseDetail, purchaseDetail.purchaseToken)) {
                is QueryEntitlementResult.Success -> {
                    val p = result.purchase
                    when {
                        p.payload.isNotEmpty() && isPayloadEntitlementCurrent(p.payload) ->
                            WinServerVerdict.Current(p)
                        isPayloadDefinitivelyExpired(p.payload) ->
                            WinServerVerdict.ServerExpired
                        else -> {
                            Logger.w(
                                LOG_TAG_PROXY,
                                "$TAG; queryWinEntitlementVerdict: HTTP 200 without valid or definitively expired payload for token=${purchaseDetail.purchaseToken.take(8)}"
                            )
                            WinServerVerdict.Unverified
                        }
                    }
                }
                is QueryEntitlementResult.Expired -> WinServerVerdict.ServerExpired
                is QueryEntitlementResult.Unauthorized -> {
                    Logger.w(LOG_TAG_PROXY, "$TAG; queryWinEntitlementVerdict: 401 for token=${purchaseDetail.purchaseToken.take(8)}")
                    InAppBillingHandler.handleUnauthorized401(
                        com.celzero.bravedns.iab.ServerApiError.Operation.ACKNOWLEDGE, accountId, deviceId
                    )
                    WinServerVerdict.Unverified
                }
                else -> {
                    Logger.w(LOG_TAG_PROXY, "$TAG; queryWinEntitlementVerdict: not definitive for token=${purchaseDetail.purchaseToken.take(8)}")
                    WinServerVerdict.Unverified
                }
            }
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; queryWinEntitlementVerdict: server query failed: ${e.message}")
            WinServerVerdict.Unverified
        }
    }

    // local entitlement first, else explicit server verdict; store, optionally restore the machine, then re-register (never speculatively)
    private suspend fun refreshWinEntitlement(
        label: String,
        forceServerQuery: Boolean,
        restoreMachine: Boolean
    ): WinRefreshOutcome {
        val purchaseDetail = getEffectivePurchaseDetail() ?: run {
            Logger.w(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): no purchase detail, cannot refresh")
            return WinRefreshOutcome.StillStale
        }
        val accountId = purchaseDetail.accountId
        if (accountId.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): accountId empty, cannot refresh")
            return WinRefreshOutcome.StillStale
        }
        val deviceId = resolveDeviceIdForServerCalls(accountId, "refreshWinEntitlement($label)", surfacing = false)
            ?: return WinRefreshOutcome.StillStale

        var entitlementBytes: ByteArray? = null
        var freshPurchase: PurchaseDetail? = null
        if (!forceServerQuery && isLocalEntitlementValid()) {
            entitlementBytes = getWinEntitlement()
        }

        if (entitlementBytes == null) {
            Logger.i(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): local entitlement stale, querying server")
            when (val verdict = queryWinEntitlementVerdict(accountId, deviceId, purchaseDetail)) {
                is WinServerVerdict.Current -> {
                    freshPurchase = verdict.purchase
                    try {
                        storeWinEntitlement(verdict.purchase.payload)
                    } catch (e: Exception) {
                        Logger.w(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): storeWinEntitlement failed: ${e.message}")
                        return WinRefreshOutcome.StillStale
                    }
                    try {
                        val refreshed = subscriptionStateMachine.refreshPayloadForToken(
                            purchaseDetail.purchaseToken, verdict.purchase.payload, verdict.purchase
                        )
                        if (!refreshed) {
                            val targetRow = if (purchaseDetail.purchaseToken.isNotBlank()) {
                                subscriptionStatusRepository.getByPurchaseToken(purchaseDetail.purchaseToken)
                            } else null
                            (targetRow ?: subscriptionStatusRepository.getCurrentSubscription())?.let { sub ->
                                subscriptionStatusRepository.updateDeveloperPayload(
                                    sub.id, verdict.purchase.payload, System.currentTimeMillis()
                                )
                            }
                        }
                    } catch (e: Exception) {
                        Logger.w(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): payload persist failed (non-fatal): ${e.message}")
                    }
                    // prefer the server-verified bytes; the file read-back may hold stale data if the store failed
                    entitlementBytes = extractWsObject(verdict.purchase.payload) ?: getWinEntitlement()
                    if (entitlementBytes == null) {
                        Logger.w(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): entitlement bytes unavailable after store")
                        return WinRefreshOutcome.StillStale
                    }
                }
                WinServerVerdict.ServerExpired -> {
                    Logger.i(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): server entitlement missing or expired")
                    return WinRefreshOutcome.ServerExpired(purchaseDetail.purchaseToken)
                }
                WinServerVerdict.Unverified -> return WinRefreshOutcome.Unverified
            }
        }

        if (restoreMachine) {
            val fp = freshPurchase ?: run {
                Logger.w(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): restore requested without a server-fetched purchase")
                return WinRefreshOutcome.StillStale
            }
            // entitlement responses carry isAutoRenewing=false, so SUBS restores land in Cancelled — accept it
            val restored = try {
                subscriptionStateMachine.restoreSubscription(fp)
                val state = subscriptionStateMachine.currentMachineState()
                state is SubscriptionStateMachineV2.SubscriptionState.Active ||
                        state is SubscriptionStateMachineV2.SubscriptionState.Cancelled
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): machine restore failed: ${e.message}")
                false
            }
            if (!restored) {
                Logger.w(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): machine did not leave the expired state")
                return WinRefreshOutcome.StillStale
            }
            // sync the fresh payload onto the restored row
            try {
                subscriptionStateMachine.refreshPayloadForToken(fp.purchaseToken, fp.payload, fp)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): post-restore payload sync failed (non-fatal): ${e.message}")
            }
        }

        // RPN may have been disabled during the fetch
        if (!isRpnEnabled()) {
            Logger.i(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): rpn disabled while refreshing, aborting")
            return WinRefreshOutcome.StillStale
        }

        val bytes = entitlementBytes
        val serverVerified = freshPurchase != null
        return if (registerOrUpdateUnderLock(
                bytes,
                serverVerifiedFresh = serverVerified,
                deviceId = deviceId,
                freshEntitlement = serverVerified
            )
        ) {
            if (isTunnelEntitlementStale()) {
                val tunnelExpiry = try {
                    VpnController.getActiveEntitlement()?.expiry()
                } catch (_: Exception) {
                    null
                }
                val wsExpiry = try {
                    parseWsExpiryMs(JSONObject(String(bytes)))
                } catch (_: Exception) {
                    null
                }
                Logger.e(
                    LOG_TAG_PROXY,
                    "$TAG; refreshWinEntitlement($label): tunnel STILL stale after fresh register " +
                        "(tunnelExpiry=$tunnelExpiry, registeredWsExpiry=$wsExpiry, now=${System.currentTimeMillis()}); " +
                        "not retrying this cycle"
                )
                return WinRefreshOutcome.StillStale
            }
            Logger.i(LOG_TAG_PROXY, "$TAG; refreshWinEntitlement($label): tunnel holds a current entitlement")
            WinRefreshOutcome.Fresh
        } else {
            WinRefreshOutcome.StillStale
        }
    }

    suspend fun retryLocationFetch() {
        for (i in 1..5) {
            Logger.i(LOG_TAG_PROXY, "$TAG; retrying to fetch win properties, attempt: $i")
            val (servers, removedSelectedIds) = fetchAndConstructWinLocations()
            if (servers.isNotEmpty()) {
                Logger.i(LOG_TAG_PROXY, "$TAG; win servers found after retry, attempt: $i, size: ${servers.size}")
                syncWinServers(servers)
                // Notify about removed servers if any were selected
                if (removedSelectedIds.isNotEmpty()) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; retryLocationFetch: ${removedSelectedIds.size} selected servers were removed")
                }
                break
            }
            delay(1000L.milliseconds)
        }
    }

    /**
     * Get all WIN servers.
     * Prefers in-memory cache; falls back to DB; if empty (or only the synthetic AUTO entry
     * exists), fetches from the tunnel API, syncs DB, and updates cache.
     *
     * **Important:** AUTO is a local synthetic entry created by [ensureAutoServerExists].
     */
    /**
     * Returns real WIN servers from in-memory cache or DB only; never calls the tunnel.
     * Used when RPN is stopped or subscription is expired.
     */
    suspend fun getCachedWinServers(): List<CountryConfig> {
        winCacheMutex.withLock {
            val realCached = winServersCache.filter { !it.id.equals(AUTO_SERVER_ID, true) }
            if (realCached.isNotEmpty()) {
                return winServersCache.toList()
            }
        }

        val dbServers = countryConfigRepo.getAllConfigs()
        val realDbServers = dbServers.filter { !it.id.equals(AUTO_SERVER_ID, true) }
        if (realDbServers.isNotEmpty()) {
            winCacheMutex.withLock {
                winServersCache.clear()
                winServersCache.addAll(dbServers)
            }
            return dbServers
        }

        return emptyList()
    }

    suspend fun getWinServers(): List<CountryConfig> {
        // Return cached list only if it contains real (non-AUTO) servers.
        winCacheMutex.withLock {
            val realCached = winServersCache.filter { !it.id.equals(AUTO_SERVER_ID, true) }
            if (realCached.isNotEmpty()) {
                Logger.v(LOG_TAG_PROXY, "$TAG; returning cached win servers, size: ${winServersCache.size} (real=${realCached.size})")
                return winServersCache.toList()
            }
        }

        // Try DB, same rule: only use it when real (non-AUTO) rows exist.
        val dbServers = countryConfigRepo.getAllConfigs()
        val realDbServers = dbServers.filter { !it.id.equals(AUTO_SERVER_ID, true) }
        if (realDbServers.isNotEmpty()) {
            winCacheMutex.withLock {
                winServersCache.clear()
                winServersCache.addAll(dbServers)
            }
            Logger.v(LOG_TAG_PROXY, "$TAG; loaded ${dbServers.size} win servers from DB into cache (real=${realDbServers.size})")
            return dbServers
        }

        // Cache and DB contain only AUTO (or are completely empty) -  fetch real data from tunnel.
        Logger.w(LOG_TAG_PROXY, "$TAG; no real servers in cache/DB (only AUTO or empty), fetching win servers from tun")
        val (apiServers, removedSelectedIds) = fetchAndConstructWinLocations()
        if (apiServers.isNotEmpty()) {
            syncWinServers(apiServers)
            if (removedSelectedIds.isNotEmpty()) {
                Logger.w(LOG_TAG_PROXY, "$TAG; getWinServers: ${removedSelectedIds.size} selected servers were removed")
            }
        } else {
            Logger.w(LOG_TAG_PROXY, "$TAG; getWinServers: tunnel returned no servers (win props null/empty)")
        }
        // Return whatever is now in the cache (may still be AUTO-only if tunnel failed).
        // The caller (ServerSelectionFragment) will detect the absence of real servers
        // and show an appropriate error to the user.
        return winCacheMutex.withLock { winServersCache.toList() }
    }

    suspend fun getWinEntitlement(): ByteArray? {
        val proxy = db.getProxyById(WIN_ID) ?: return null
        val file = File(proxy.serverResPath)
        return winFileMutex.withLock {
            if (!file.exists()) return@withLock null
            try {
                val bytes = EncryptedFileManager.readByteArray(applicationContext, file)
                if (bytes.isNotEmpty()) {
                    if (DEBUG) Logger.d(LOG_TAG_PROXY, "$TAG; getWinEntitlement: read entitlement bytes from file, bytes: $bytes, len: ${bytes.size}")
                    bytes
                } else null
            } catch (e: EncryptionException.DecryptionFailed) {
                // entitlement file (key mismatch, see getWinExistingStateData). Delete so
                // storeWinEntitlement() can write a fresh one; returning null makes the caller
                // fall back to DB / server recovery.
                Logger.w(LOG_TAG_PROXY, "$TAG; getWinEntitlement: entitlement file (key mismatch), deleting: ${file.absolutePath}", e)
                if (!file.delete()) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; getWinEntitlement: failed to delete file (key mismatch): ${file.absolutePath}")
                }
                null
            } catch (e: EncryptionException) {
                // File is corrupted, encrypted with an invalidated key, or unreadable.
                // Return null so the caller falls back to fetching fresh entitlement from the API.
                Logger.w(LOG_TAG_PROXY, "$TAG; getWinEntitlement: encrypted file unreadable (${e::class.simpleName}), returning null", e)
                null
            }
        }
    }

    private val wsOffsetRegex = Regex("([+-])(\\d{2}):(\\d{2})$")

    private fun parseWsExpiryMs(ws: JSONObject): Long? {
        val raw = ws.optString("expiry", "")
        if (raw.isBlank()) return null
        return try {
            val body = raw.trim()
            // offset must be stripped before the fraction, or it is lost
            val offsetMatch = wsOffsetRegex.find(body)
            val offsetMillis = if (offsetMatch != null) {
                val sign = if (offsetMatch.groupValues[1] == "+") 1L else -1L
                sign * (offsetMatch.groupValues[2].toLong() * 60 + offsetMatch.groupValues[3].toLong()) * 60_000L
            } else 0L
            var dateTime = if (offsetMatch != null) body.removeSuffix(offsetMatch.value) else body.removeSuffix("Z")
            dateTime = dateTime.substringBefore('.')
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsed = fmt.parse(dateTime) ?: return null
            parsed.time - offsetMillis
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; parseWsExpiryMs: unparseable expiry '$raw': ${e.message}")
            null
        }
    }

    // pure-Kotlin ws freshness check (works with the tunnel down): parses, has sessiontoken, not expired, expiry in the future
    internal fun isWsBytesEntitlementCurrent(wsBytes: ByteArray?): Boolean {
        if (wsBytes == null || wsBytes.isEmpty()) return false
        return try {
            val ws = JSONObject(String(wsBytes))
            if (ws.optString("sessiontoken", "").isBlank()) return false
            if (ws.optString("status", "").equals("expired", ignoreCase = true)) return false
            val expiryMs = parseWsExpiryMs(ws) ?: return false
            expiryMs > System.currentTimeMillis()
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; isWsBytesEntitlementCurrent: failed to parse ws: ${e.message}")
            false
        }
    }

    /** [isWsBytesEntitlementCurrent] for a raw payload string (either payload shape). */
    internal fun isPayloadEntitlementCurrent(payload: String): Boolean {
        if (payload.isBlank()) return false
        return isWsBytesEntitlementCurrent(extractWsObject(payload))
    }

    /** True only when [payload] parses to a ws object whose status is expired or expiry is in the past. */
    internal fun isPayloadDefinitivelyExpired(payload: String): Boolean {
        val wsBytes = extractWsObject(payload) ?: return false
        if (wsBytes.isEmpty()) return false
        return try {
            val ws = JSONObject(String(wsBytes))
            if (ws.optString("status", "").equals("expired", ignoreCase = true)) return true
            val expiryMs = parseWsExpiryMs(ws) ?: return false
            expiryMs <= System.currentTimeMillis()
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; isPayloadDefinitivelyExpired: failed to parse ws: ${e.message}")
            false
        }
    }

    // entitlement ws bytes: file first, else DB developerPayload; null when neither parses
    private suspend fun localEntitlementWsBytes(): ByteArray? {
        val fileBytes = try {
            getWinEntitlement()
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; localEntitlementWsBytes: entitlement read failed: ${e.message}")
            null
        }
        if (fileBytes != null && fileBytes.isNotEmpty()) return fileBytes
        val dbPayload = try {
            subscriptionStatusRepository.getCurrentSubscription()?.developerPayload
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; localEntitlementWsBytes: DB payload read failed: ${e.message}")
            null
        }
        return extractWsObject(dbPayload.orEmpty())
    }

    // true when the locally stored entitlement is current (tunnel-independent)
    suspend fun isLocalEntitlementValid(): Boolean {
        return isWsBytesEntitlementCurrent(localEntitlementWsBytes())
    }

    /** True when the tunnel's active WIN entitlement is expired or reports status=expired; false when unknown (no tunnel / no entitlement). */
    private suspend fun isTunnelEntitlementStale(): Boolean {
        val active = try {
            VpnController.getActiveEntitlement()
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; isTunnelEntitlementStale: ${e.message}")
            null
        } ?: return false
        return try {
            val expiry = active.expiry()
            // non-positive expiry is an unreadable reading, not proof of expiry
            if (expiry <= 0L) {
                Logger.w(LOG_TAG_PROXY, "$TAG; isTunnelEntitlementStale: non-positive active expiry ($expiry), treating as unknown")
                false
            } else {
                expiry <= System.currentTimeMillis() ||
                        active.status().equals("expired", ignoreCase = true)
            }
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; isTunnelEntitlementStale: ${e.message}")
            false
        }
    }

    // true when the entitlement file is older than maxAgeMs or missing
    suspend fun isLocalEntitlementFileOlderThan(maxAgeMs: Long): Boolean {
        val proxy = try {
            db.getProxyById(WIN_ID)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; isLocalEntitlementFileOlderThan: db read failed: ${e.message}")
            return true
        }
        val file = proxy?.serverResPath?.takeIf { it.isNotEmpty() }?.let { File(it) }
        if (file == null || !file.exists()) return true
        return System.currentTimeMillis() - file.lastModified() > maxAgeMs
    }

    /**
     * Get current subscription data including purchase details and status.
     * Used by UI fragments to display subscription information.
     */
    fun getSubscriptionData(): SubscriptionStateMachineV2.SubscriptionData? {
        return try {
            subscriptionStateMachine.getSubscriptionData()
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; error getting subscription data: ${e.message}", e)
            null
        }
    }

    /**
     * Get current subscription state.
     * Used by UI to display the current state of the subscription.
     */
    fun getSubscriptionState(): SubscriptionStateMachineV2.SubscriptionState {
        return subscriptionStateMachine.currentMachineState()
    }

    fun getCurrentSubscription(): SubscriptionStateMachineV2.SubscriptionData? {
        return subscriptionStateMachine.getSubscriptionData()
    }

    /** Returns true when the stored WIN entitlement matches the subscription payload. */
    private suspend fun isEntitlementCurrentFor(status: SubscriptionStatus): Boolean {
        return try {
            val stored = getWinEntitlement() ?: return false
            val expected = extractWsObject(status.developerPayload) ?: return false
            stored.contentEquals(expected)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; isEntitlementCurrentFor: comparison failed: ${e.message}")
            false
        }
    }

    /**
     * Returns the best available [PurchaseDetail] for the current subscription.
     * Returns `null` only when there is no subscription data at all.
     */
    fun getEffectivePurchaseDetail(): PurchaseDetail? {
        val data = subscriptionStateMachine.getSubscriptionData() ?: return null
        return data.purchaseDetail
            ?: data.subscriptionStatus
                .takeIf { it.purchaseToken.isNotEmpty() }
                ?.let {
                    Logger.i(LOG_TAG_PROXY, "$TAG; getEffectivePurchaseDetail: reconstructing from subscriptionStatus (token=${it.purchaseToken.take(8)})")
                    subscriptionStateMachine.createPurchaseDetailFromSubscription(it)
                }
    }

    suspend fun updateCancelledSubscription(accountId: String, purchaseToken: String): Boolean {
        if (purchaseToken.isEmpty() || accountId.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; err; purchaseToken is empty")
            return false
        }
        // TODO: perform the validation of purchaseToken and accountId with the subscription data
        handleUserCancellation(purchaseToken)
        val row = subscriptionStatusRepository.getByPurchaseToken(purchaseToken)
        val cancelled = row != null &&
            (row.status == SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id ||
                row.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id ||
                row.status == SubscriptionStatus.SubscriptionState.STATE_REVOKED.id)
        if (!cancelled) {
            Logger.e(LOG_TAG_PROXY, "$TAG; updateCancelledSubscription: row not cancelled after event (token=${purchaseToken.take(8)}, status=${row?.status})")
        }
        return cancelled
    }

    suspend fun updateRevokedSubscription(accountId: String, purchaseToken: String): Boolean {
        if (purchaseToken.isEmpty() || accountId.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; err; purchaseToken is empty")
            return false
        }
        handleSubscriptionRevoked(purchaseToken)
        // revoked or expired are both terminal states and count as success.
        val row = subscriptionStatusRepository.getByPurchaseToken(purchaseToken)
        val revoked = row != null &&
            (row.status == SubscriptionStatus.SubscriptionState.STATE_REVOKED.id ||
                row.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id)
        if (!revoked) {
            Logger.e(LOG_TAG_PROXY, "$TAG; updateRevokedSubscription: row not revoked/expired after event (token=${purchaseToken.take(8)}, status=${row?.status})")
        }
        return revoked
    }

    data class LinkedPurchaseReactivationResult(
        val reactivated: Boolean = false,
        val rowId: Int? = null
    )

    /**
     * Called when a purchase revocation error from the server includes a [linkedToken]
     * (the Google Play purchase token of an older, superseded purchase).
     *
     * This method:
     * 1. Looks up [linkedToken] in the local DB.
     * 2. Issues a `/g/ack` query for [linkedToken].
     * 3. If the server confirms the linked purchase is valid, reactivates it through the
     *    state machine and re-enables RPN access only when no other valid or pending purchase
     *    is current. The state lock protects the final check and entitlement activation.
     *
     * @return The success result and the row ID obtained before reactivation; no second DB read
     *         is needed to protect that row from an expiry sweep.
     */
    suspend fun tryReactivateLinkedPurchase(
        accountId: String,
        deviceId: String,
        linkedToken: String,
    ): LinkedPurchaseReactivationResult {
        val mname = "tryReactivateLinkedPurchase"
        if (linkedToken.isBlank() || accountId.isBlank() || deviceId.isBlank()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; $mname: blank accountId, deviceId or linkedToken, skipping")
            return LinkedPurchaseReactivationResult()
        }
        val current = subscriptionStateMachine.getSubscriptionData()?.subscriptionStatus
        if (current?.purchaseToken != linkedToken &&
            ((subscriptionStateMachine.hasValidSubscription() &&
                !SubscriptionStateMachineV2.hasExpiredInAppBillingWindow(current, System.currentTimeMillis())) ||
                subscriptionStateMachine.currentMachineState() == SubscriptionStateMachineV2.SubscriptionState.ServerAckPending)
        ) {
            Logger.i(LOG_TAG_PROXY, "$TAG; $mname: another purchase is current; skipping linked reactivation")
            return LinkedPurchaseReactivationResult()
        }

        // 1. Look up the linked purchase token in the local DB.
        val linkedSub = try {
            subscriptionStatusRepository.getByPurchaseToken(linkedToken)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; $mname: DB lookup failed for linkedToken=${linkedToken.take(8)}: ${e.message}", e)
            return LinkedPurchaseReactivationResult()
        }

        if (linkedSub == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; $mname: linkedToken=${linkedToken.take(8)} not found in DB, cannot reactivate")
            return LinkedPurchaseReactivationResult()
        }

        // 2. Build a PurchaseDetail from the DB row and query /g/ack for the linked token.
        val linkedPurchaseDetail = subscriptionStateMachine.createPurchaseDetailFromSubscription(linkedSub)
        val result = try {
            billingBackendClient.queryEntitlement(accountId, deviceId, linkedPurchaseDetail, linkedToken)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; $mname: entitlement query failed for linkedToken=${linkedToken.take(8)}: ${e.message}", e)
            return LinkedPurchaseReactivationResult()
        }

        // 3. If the server confirms the linked purchase, reactivate it.
        return when (result) {
            is QueryEntitlementResult.Success -> {
                val updatedPurchase = result.purchase
                Logger.i(LOG_TAG_PROXY, "$TAG; $mname: linkedToken=${linkedToken.take(8)} confirmed valid by server; reactivating")
                try {
                    val reactivated = subscriptionStateMachine.reactivateLinkedPurchase(updatedPurchase)
                    Logger.i(LOG_TAG_PROXY, "$TAG; $mname: reactivation result=$reactivated for linkedToken=${linkedToken.take(8)}, product=${updatedPurchase.productId}")
                    LinkedPurchaseReactivationResult(reactivated, linkedSub.id.takeIf { reactivated })
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; $mname: reactivation state update failed for linkedToken=${linkedToken.take(8)}: ${e.message}", e)
                    LinkedPurchaseReactivationResult()
                }
            }
            is QueryEntitlementResult.Failure -> {
                Logger.w(LOG_TAG_PROXY, "$TAG; $mname: linkedToken=${linkedToken.take(8)} also invalid per server (no linkedPurchaseId in response)")
                LinkedPurchaseReactivationResult()
            }
            is QueryEntitlementResult.Transient -> {
                Logger.w(LOG_TAG_PROXY, "$TAG; $mname: transient failure querying linkedToken=${linkedToken.take(8)}, not reactivating (fail-safe)")
                LinkedPurchaseReactivationResult()
            }
            is QueryEntitlementResult.Unauthorized -> {
                Logger.e(LOG_TAG_PROXY, "$TAG; $mname: 401 unauthorized for linkedToken=${linkedToken.take(8)}")
                InAppBillingHandler.handleUnauthorized401(
                    com.celzero.bravedns.iab.ServerApiError.Operation.ACKNOWLEDGE, accountId, deviceId
                )
                LinkedPurchaseReactivationResult()
            }
            is QueryEntitlementResult.Conflict -> {
                Logger.w(LOG_TAG_PROXY, "$TAG; $mname: 409 conflict for linkedToken=${linkedToken.take(8)}")
                LinkedPurchaseReactivationResult()
            }
            else -> {
                Logger.w(LOG_TAG_PROXY, "$TAG; $mname: unhandled result type for linkedToken=${linkedToken.take(8)}")
                LinkedPurchaseReactivationResult()
            }
        }
    }

    /**
     * Called from [SubscriptionStateMachineV2.handlePaymentSuccessful] after the DB row is
     * written and the state machine has been updated.
     *
     * Responsibilities:
     *  1. Ensure a valid developer payload (entitlement token) is stored on disk so that
     *     [registerProxy] can find it even on subsequent app launches.
     *  2. If the purchase payload is absent or stale, query a fresh one from the server.
     *  3. Always call [activateRpn] to persist the entitlement file and set rpnState.
     */
    suspend fun processRpnPurchase(purchase: PurchaseDetail?, existingSubs: SubscriptionStatus): Boolean {
        return processRpnPurchase(purchase, existingSubs, autoEnableRpn = true)
    }

    suspend fun processRpnPurchase(
        purchase: PurchaseDetail?,
        existingSubs: SubscriptionStatus,
        autoEnableRpn: Boolean
    ): Boolean {
        if (purchase == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; processRpnPurchase: no purchase to process")
            try {
                subscriptionStateMachine.subscriptionExpired(
                    existingSubs.purchaseToken.takeIf { it.isNotBlank() }
                )
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; processRpnPurchase: error notifying state machine: ${e.message}", e)
            }
            return false
        }

        if (purchase.productId.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; processRpnPurchase: productId empty")
            try { subscriptionStateMachine.purchaseFailed("Empty product ID", null) } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; processRpnPurchase: error notifying state machine: ${e.message}", e)
            }
            return false
        }

        val accExpiry     = existingSubs.accountExpiry
        val billingExpiry = existingSubs.billingExpiry

        Logger.d(LOG_TAG_PROXY, "$TAG; processRpnPurchase: billingExpiry=$billingExpiry, accExpiry=$accExpiry, " +
                "payload?=${purchase.payload.isNotEmpty()}, dbPayload?=${existingSubs.developerPayload.isNotEmpty()}")

        // A valid payload must parse to a JSON object containing a non-empty "sessiontoken"
        // inside the "ws" block.  Empty / unparseable payloads must trigger a server query.
        val existingPayloadValid = isPayloadUsable(purchase.payload)
        val dbPayloadValid       = isPayloadUsable(existingSubs.developerPayload)

        val tenDaysMs = 10L * 24 * 60 * 60 * 1000   // 10 days in ms

        // We need a fresh server entitlement when:
        //   (a) purchase payload is not usable (empty or no sessiontoken), AND
        //   (b) DB developerPayload is also not usable, OR accountExpiry hasn't been confirmed
        //       from the server yet (0 = never queried, or lags > 10 days behind billingExpiry).
        val needsFreshEntitlement = !existingPayloadValid && !dbPayloadValid
                || (accExpiry == 0L && billingExpiry > 0L)
                || (billingExpiry > 0L && billingExpiry != Long.MAX_VALUE && accExpiry < billingExpiry - tenDaysMs)

        var effectivePurchase = purchase

        if (needsFreshEntitlement) {
            Logger.i(LOG_TAG_PROXY, "$TAG; processRpnPurchase: needs fresh entitlement " +
                    "(existingPayloadValid=$existingPayloadValid, dbPayloadValid=$dbPayloadValid, " +
                    "accExpiry=$accExpiry, billingExpiry=$billingExpiry)")

            val accountId = purchase.accountId.ifEmpty { existingSubs.accountId }
            val deviceId = if (accountId.isNotEmpty()) {
                resolveDeviceIdForServerCalls(accountId, "processRpnPurchase", surfacing = false)
            } else null
            if (accountId.isEmpty()) {
                Logger.w(LOG_TAG_PROXY, "$TAG; processRpnPurchase: accountId empty, cannot query server, using best available payload")
                // Fall through to activateRpn with whatever we have (may also check DB below)
            } else if (deviceId == null) {
                Logger.w(LOG_TAG_PROXY, "$TAG; processRpnPurchase: did unavailable for cid=${accountId.take(8)}, cannot query server, using best available payload")
                if (dbPayloadValid && !existingPayloadValid) {
                    effectivePurchase = purchase.copy(payload = existingSubs.developerPayload)
                }
            } else {
                try {
                    val updatedPurchase = InAppBillingHandler.queryEntitlementFromServer(accountId, deviceId, purchase)
                    val serverConfirmedExpired = !subscriptionStateMachine.hasValidSubscription() ||
                        subscriptionStateMachine.isTokenServerExpired(purchase.purchaseToken)
                    if (updatedPurchase.expiryTime == 0L &&
                        updatedPurchase.payload.isEmpty() &&
                        purchase.purchaseToken.isNotEmpty() &&
                        serverConfirmedExpired
                    ) {
                        Logger.w(
                            LOG_TAG_PROXY,
                            "$TAG; processRpnPurchase: server confirmed purchase expired for token=${purchase.purchaseToken.take(8)}; aborting RPN activation"
                        )
                        deactivateAndTeardownRpn("expired")
                        return false
                    }
                    val serverPayloadValid = isPayloadUsable(updatedPurchase.payload)

                    if (serverPayloadValid) {
                        Logger.i(LOG_TAG_PROXY, "$TAG; processRpnPurchase: server entitlement received for ${updatedPurchase.productId}")
                        effectivePurchase = updatedPurchase

                        // Persist the server-returned expiry
                        val serverExpiry = updatedPurchase.expiryTime
                        if (serverExpiry > 0L && serverExpiry != Long.MAX_VALUE && serverExpiry != accExpiry) {
                            Logger.i(LOG_TAG_PROXY, "$TAG; processRpnPurchase: persisting server expiry=$serverExpiry (was accExpiry=$accExpiry)")
                            updateBillingAndAccountExpiry(
                                newBillingExpiry = serverExpiry,
                                newAccountExpiry = serverExpiry,
                                purchaseToken = purchase.purchaseToken
                            )
                        }

                        // Update the state and DB with the latest payload for this token
                        val updatedData = subscriptionStateMachine.updatePayloadForToken(
                            purchase.purchaseToken, updatedPurchase.payload, updatedPurchase)
                        if (updatedData != null) {
                            subscriptionStatusRepository.updateDeveloperPayload(
                                updatedData.subscriptionStatus.id,
                                updatedPurchase.payload,
                                System.currentTimeMillis()
                            )
                        } else {
                            Logger.w(LOG_TAG_PROXY, "$TAG; processRpnPurchase: machine not serving token=${purchase.purchaseToken.take(8)}; payload not updated")
                        }
                    } else {
                        Logger.w(LOG_TAG_PROXY, "$TAG; processRpnPurchase: server entitlement returned but payload unusable, using DB payload as fallback")
                        // Construct a purchase with the DB payload so activateRpn has something to store
                        if (dbPayloadValid) {
                            effectivePurchase = purchase.copy(payload = existingSubs.developerPayload)
                        }
                    }
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; processRpnPurchase: server entitlement query failed: ${e.message}")
                    // Fall through, use DB payload if available
                    if (dbPayloadValid && !existingPayloadValid) {
                        Logger.i(LOG_TAG_PROXY, "$TAG; processRpnPurchase: falling back to DB developerPayload")
                        effectivePurchase = purchase.copy(payload = existingSubs.developerPayload)
                    }
                }
            }
        } else if (!existingPayloadValid && dbPayloadValid) {
            // purchase.payload is empty but DB has a valid payload from a previous session
            Logger.i(LOG_TAG_PROXY, "$TAG; processRpnPurchase: purchase.payload empty, using DB developerPayload")
            effectivePurchase = purchase.copy(payload = existingSubs.developerPayload)
        }

        // Keep the machine's retained purchase in sync with the effective payload so
        // later Active-state activations don't re-store a stale payload (machine-only;
        // DB developerPayload is untouched). No-op when the machine serves another token.
        if (effectivePurchase !== purchase) {
            try {
                subscriptionStateMachine.updatePayloadForToken(
                    purchase.purchaseToken, effectivePurchase.payload, effectivePurchase)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "$TAG; processRpnPurchase: machine payload sync failed (non-fatal): ${e.message}")
            }
        }

        if (!subscriptionStateMachine.hasValidSubscription()) {
            Logger.w(
                LOG_TAG_PROXY,
                "$TAG; processRpnPurchase: subscription no longer valid for ${purchase.productId}; skipping RPN activation"
            )
            deactivateAndTeardownRpn("subscription invalid")
            return false
        }

        val hasUsableEntitlement = isPayloadUsable(effectivePurchase.payload) ||
            (getWinEntitlement()?.isNotEmpty() == true)
        if (!hasUsableEntitlement) {
            Logger.w(
                LOG_TAG_PROXY,
                "$TAG; processRpnPurchase: no usable entitlement payload or stored file for ${purchase.productId}; deferring RPN activation"
            )
            return false
        }

        // This is the single point that writes the entitlement file and sets rpnState.
        // Calling it even when already-enabled ensures the file is present after app restart.
        activateRpn(effectivePurchase, null, autoEnableRpn)

        // Activation alone doesn't touch the tunnel; register WIN now so UI variants
        // without a registration self-heal (e.g. TV) don't depend on a VPN restart.
        if (autoEnableRpn || isRpnActive()) {
            ensureWinRegisteredInTunnel(forceSetMode = autoEnableRpn)
        } else {
            Logger.i(
                LOG_TAG_PROXY,
                "$TAG; processRpnPurchase: autoEnableRpn=$autoEnableRpn, mode=${rpnMode()}, state=${rpnState()}; skipping tunnel registration"
            )
        }

        val storedOk = effectivePurchase.payload.isNotEmpty()
        Logger.i(LOG_TAG_PROXY, "$TAG; processRpnPurchase: complete, payloadStored=$storedOk, product=${purchase.productId}")
        return storedOk
    }

    suspend fun forceReRegisterWin(): Boolean {
        if (!isRpnActive() || !VpnController.hasTunnel()) return false
        val ok = registerProxy(RpnType.WIN, forceReRegister = true)
        if (ok) {
            runCatching { VpnController.handleRpnProxies() }
        }
        return ok
    }

    // best-effort tunnel registration; non-fatal when the VPN service isn't running
    private suspend fun ensureWinRegisteredInTunnel(forceSetMode: Boolean = true) {
        try {
            if (forceSetMode && rpnMode().isNone()) {
                setRpnMode(RpnMode.ANTI_CENSORSHIP)
            }
            VpnController.handleRpnProxies()
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; ensureWinRegisteredInTunnel: deferred to VPN restart/GlobalProxyHandler: ${e.message}")
        }
    }

    /**
     * Returns `true` if [payload] contains a valid `ws.sessiontoken` that can be passed to
     * the tunnel for WIN registration.
     *
     * An empty string, a payload that fails JSON parsing, or one that lacks a non-empty
     * `sessiontoken` inside the `ws` block is considered unusable, the caller must obtain
     * a fresh entitlement from the server before proceeding.
     */
    private suspend fun isPayloadUsable(payload: String): Boolean {
        if (payload.isEmpty()) return false
        return try {
            val ws = extractWsObject(payload) ?: return false
            val ent = VpnController.getEntitlementDetails(ws, billingBackendClient.peekStoredDid())
            if (ent != null) {
                Logger.i(LOG_TAG_PROXY, "$TAG; isPayloadUsable: extracted entitlement from payload, checking session token usability")
                val sessionToken = ent.token() ?: ""
                val isUsable = sessionToken.isNotEmpty()
                if (DEBUG) {
                    Logger.d(
                        LOG_TAG_PROXY,
                        "$TAG; isPayloadUsable: expiry=${ent.expiry()}, status=${ent.status()}, cidLen=${ent.cid()?.length}, didLen=${ent.did()?.length}, test=${ent.test()}, tokenPresent=$isUsable"
                    )
                }
                if (!isUsable) Logger.d(LOG_TAG_PROXY, "$TAG; isPayloadUsable: ws found but sessiontoken is empty")
                return isUsable
            }
            val sessionToken = JSONObject(String(ws)).optString("sessiontoken", "")
            val isUsable = sessionToken.isNotEmpty()
            Logger.i(LOG_TAG_PROXY, "$TAG; isPayloadUsable: tunnel unavailable, pure-Kotlin check usable=$isUsable")
            isUsable
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; isPayloadUsable: failed to parse payload: ${e.message}")
            false
        }
    }

    private fun startStateObserver() {
        stateObserverScope.launch {
            try {
                subscriptionStateMachine.currentState.collect { state ->
                    Logger.d(LOG_TAG_PROXY, "$TAG; collect; initial subscription state: ${state.name}")
                    // process state changes sequentially to preserve their order
                    handleStateChange(state)
                }
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; collect; error in state observer: ${e.message}", e)
            }
        }
    }

    private suspend fun handleStateChange(state: SubscriptionStateMachineV2.SubscriptionState) {
        when (state) {
            is SubscriptionStateMachineV2.SubscriptionState.Active -> {
                Logger.i(LOG_TAG_PROXY, "$TAG; subscription activated, ensuring RPN is enabled and entitlement refreshed")
                val subs = subscriptionStateMachine.getSubscriptionData()
                val rowStatus = subs?.subscriptionStatus?.status
                if (rowStatus == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id ||
                    rowStatus == SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
                ) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; active machine state has terminal DB data; refusing RPN activation")
                    deactivateAndTeardownRpn("Subscription is terminal")
                    return
                }
                // Use getEffectivePurchaseDetail() which tries in-memory purchaseDetail first,
                // then falls back to reconstructing from subscriptionStatus (DB-restored cold-start).
                val purchaseDetail = getEffectivePurchaseDetail()
                if (purchaseDetail == null) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; handleStateChange.Active: no purchase detail and no DB subscription, cannot ensure entitlement")
                    return
                }
                if (subs?.purchaseDetail == null) {
                    Logger.i(LOG_TAG_PROXY, "$TAG; handleStateChange.Active: purchaseDetail reconstructed from subscriptionStatus (token=${purchaseDetail.purchaseToken.take(8)})")
                }
                // Always call activateRpn here
                // Even if rpnState is already ENABLED, the entitlement file may be absent
                // after an app restart; activateRpn will re-store it from the DB payload.
                try {
                    activateRpn(purchaseDetail, null, autoEnableRpn = !rpnMode().isNone())
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; handleStateChange.Active: error activating RPN: ${e.message}", e)
                }
            }
            is SubscriptionStateMachineV2.SubscriptionState.Cancelled -> {
                Logger.i(LOG_TAG_PROXY, "$TAG; subscription cancelled, checking entitlement validity")
                try {
                    val subs = subscriptionStateMachine.getSubscriptionData()
                    val status = subs?.subscriptionStatus
                    val currTs = System.currentTimeMillis()
                    if (status == null ||
                        status.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id ||
                        status.status == SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
                    ) {
                        deactivateAndTeardownRpn("Cancelled state has terminal subscription data")
                        return
                    }
                    // keep RPN active until the billing window ends.
                    val expiryKnown = status.billingExpiry > 0L &&
                        status.billingExpiry != Long.MAX_VALUE
                    val windowEnded = expiryKnown && status.billingExpiry <= currTs
                    if (windowEnded) {
                        deactivateAndTeardownRpn("Subscription cancelled and billing window ended")
                    } else {
                        val purchaseDetail = getEffectivePurchaseDetail()
                        if (purchaseDetail == null) {
                            if (!DEBUG) {
                                Logger.w(LOG_TAG_PROXY, "$TAG; cancelled state has no purchase detail; cannot ensure RPN access")
                            }
                            return
                        }
                        // re-activate only when the current entitlement is not already enabled.
                        if (isRpnEnabled() && isEntitlementCurrentFor(status)) {
                            Logger.d(LOG_TAG_PROXY, "$TAG; cancelled state: RPN already enabled for the current entitlement; skipping re-activation")
                        } else {
                            activateRpn(purchaseDetail, null, autoEnableRpn = !rpnMode().isNone())
                        }
                    }
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; error handling cancelled state: ${e.message}", e)
                }
            }
            is SubscriptionStateMachineV2.SubscriptionState.Expired -> {
                Logger.w(LOG_TAG_PROXY, "$TAG; subscription expired, verifying with the server before disabling RPN")
                try {
                    if (isRpnEnabled() && verifyAndRestoreOnExpiry()) {
                        Logger.i(LOG_TAG_PROXY, "$TAG; server entitlement still valid, machine left the expired state, RPN stays enabled")
                    } else {
                        deactivateAndTeardownRpn("Subscription expired")
                    }
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; error handling expired state: ${e.message}", e)
                    try {
                        deactivateAndTeardownRpn("Subscription expired")
                    } catch (e2: Exception) {
                        Logger.e(LOG_TAG_PROXY, "$TAG; error deactivating RPN on expiry: ${e2.message}", e2)
                    }
                }
            }
            is SubscriptionStateMachineV2.SubscriptionState.Revoked -> {
                Logger.w(LOG_TAG_PROXY, "$TAG; subscription revoked, immediately disabling RPN")
                try {
                    deactivateAndTeardownRpn("Subscription revoked")
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; error deactivating RPN on revocation: ${e.message}", e)
                }
            }
            is SubscriptionStateMachineV2.SubscriptionState.Error -> {
                Logger.e(LOG_TAG_PROXY, "$TAG; subscription state machine in error state: ${state.name}")
            }
            else -> {
                Logger.d(LOG_TAG_PROXY, "$TAG; subscription state: ${state.name}")
            }
        }
    }

    // on Expired: server-verify; restore the machine on Success, deactivate otherwise; tunnel re-register is best-effort
    private suspend fun verifyAndRestoreOnExpiry(): Boolean {
        val hadRegisteredStaleWin = VpnController.isWinRegistered() && isTunnelEntitlementStale()
        val outcome = refreshWinEntitlement(
            "expiry-restore", forceServerQuery = true, restoreMachine = true
        )
        val restored = if (outcome == WinRefreshOutcome.Fresh) {
            true
        } else {
            // a failed tunnel re-register after a successful restore must not deactivate
            val state = subscriptionStateMachine.currentMachineState()
            state is SubscriptionStateMachineV2.SubscriptionState.Active ||
                state is SubscriptionStateMachineV2.SubscriptionState.Cancelled
        }
        if (restored && hadRegisteredStaleWin) {
            // Stale WIN unregistration purged child forks; re-add enabled locations now.
            runCatching { VpnController.handleRpnProxies() }
        }
        return restored
    }

    fun collectSubscriptionState(): Flow<SubscriptionStateMachineV2.SubscriptionState> {
        return subscriptionStateMachine.currentState
    }

    fun hasValidSubscription(): Boolean {
        val valid = subscriptionStateMachine.hasValidSubscription()
        Logger.i(LOG_TAG_PROXY, "$TAG; using state machine for subscription check, valid: $valid")
        return valid
    }

    suspend fun handleUserCancellation(purchaseToken: String? = null) {
        try {
            subscriptionStateMachine.userCancelled(purchaseToken, "updateCancelledSubscription")
            Logger.i(LOG_TAG_PROXY, "$TAG; user cancellation handled")
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; error handling user cancellation: ${e.message}", e)
        }
    }

    suspend fun handleSubscriptionRevoked(purchaseToken: String? = null) {
        try {
            // only deactivate RPN if the revoked token is the current purchase.
            val revokesCurrentPurchase = subscriptionStateMachine.subscriptionRevoked(purchaseToken)
            if (revokesCurrentPurchase) {
                Logger.w(LOG_TAG_PROXY, "$TAG; current subscription revoked")
                deactivateAndTeardownRpn("Subscription revoked")
            } else {
                Logger.i(LOG_TAG_PROXY, "$TAG; non-current purchase revoked; current RPN entitlement retained")
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; error handling subscription revocation: ${e.message}", e)
        }
    }

    suspend fun setHopForWinServer(key: String, enabled: Boolean) {
        if (key.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setHopForWinServer: key is empty")
            return
        }

        val config = winCacheMutex.withLock {
            winServersCache.find { it.key == key }
        }

        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setHopForWinServer: server with key $key not found")
            return
        }

        val oldValue = config.hopEnabled
        config.hopEnabled = enabled
        winCacheMutex.withLock {
            winServersCache.filter { w -> w.key == key }.forEach { w ->
                w.hopEnabled = enabled
            }
        }

        try {
            countryConfigRepo.update(config)
            Logger.i(LOG_TAG_PROXY, "$TAG; setHopForWinServer: set hopEnabled=$enabled for server: $key")
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; setHopForWinServer: failed to update DB for $key: ${e.message}", e)
            // Revert on DB failure
            config.hopEnabled = oldValue
            winCacheMutex.withLock {
                winServersCache.filter { w -> w.key == key }.forEach { w ->
                    w.hopEnabled = oldValue
                }
            }
        }

        try {
            val res = VpnController.handleRpnHop(config.key, oldValue != enabled)
            if (res.first) {
                Logger.i(LOG_TAG_PROXY, "$TAG; setHopForWinServer: tunnel updated hop for server $key successfully")
            } else {
                Logger.w(LOG_TAG_PROXY, "$TAG; setHopForWinServer: tunnel failed to update hop for server $key, ${if (res.second != null) "error: ${res.second}" else "no error message"}")
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; setHopForWinServer: error updating tunnel for $key: ${e.message}", e)
        }
    }

    suspend fun getSelectedCCs(): Set<CountryConfig> {
        winCacheMutex.withLock {
            return winServersCache.filter { it.isEnabled }.toSet()
        }
    }

    suspend fun getEnabledConfigs(): Set<CountryConfig> {
        return winCacheMutex.withLock {
            val es = winServersCache.filter { it.isEnabled }.toSet()
            es
        }
    }

    /**
     * Full update pipeline:
     *  1. Ask the tunnel to refresh WIN state and report the outcome
     *     ([VpnController.updateWin], [WinUpdateResult]).
     *  2a. [WinUpdateResult.Updated]: persist the bytes with [updateWinConfigState].
     *  2b. [WinUpdateResult.NoChange]: No new bytes; previous state stands,
     *      skip persistence and continue.
     *  2c. [WinUpdateResult.Failed]: return null so callers can show an error / retry.
     *  3. Fetch server locations from the tunnel ([fetchAndConstructWinLocations]).
     *     If empty, retry up to 3 times with 1 s back-off.
     *  4. Sync fetched locations to DB + in-memory cache ([syncWinServers]).
     *  5. Re-add every currently-enabled server key back into the tunnel
     *     ([VpnController.addNewWinServer]) so WireGuard peers are refreshed.
     *  6. If any previously-selected servers are absent from the new location list,
     *     emit them on [serverRemovedEvent] for the UI to surface a notification.
     *
     * Return contract
     *  - `null` → hard failure; caller should show an error / retry.
     *  - empty list → update succeeded but tunnel reported no locations yet; treat as
     *                 success, show retry / await next cycle.
     *  - non-empty → full success; contains the refreshed [CountryConfig] list.
     */
    suspend fun updateWinProxy(): List<CountryConfig>? {
        Logger.i(LOG_TAG_PROXY, "$TAG; updateWinProxy: starting WIN proxy update")


        val isRpnRegistered = VpnController.isWinRegistered()
        if (!isRpnRegistered) {
            Logger.w(LOG_TAG_PROXY, "$TAG; updateWinProxy: WIN not registered, delegating to registerProxy")
            val registered = registerProxy(RpnType.WIN)
            if (!registered) {
                Logger.e(LOG_TAG_PROXY, "$TAG; updateWinProxy: registration attempt failed, cannot proceed with update")
                return null
            }
            Logger.i(LOG_TAG_PROXY, "$TAG; updateWinProxy: WIN registered successfully, falling through to server sync")
            // registerProxy already synced the server list; fall through so enabled
            // servers are re-added to the tunnel by the loop below.
        } else {
            // rotate the entitlement first; plain updateWin() never does
            when (val outcome = maybeReRegisterStaleEntitlement()) {
                is WinRefreshOutcome.Fresh -> Unit
                is WinRefreshOutcome.ServerExpired -> {
                    runCatching {
                        subscriptionStateMachine.subscriptionExpired(
                            outcome.token.takeIf { it.isNotBlank() }
                        )
                    }
                    return null
                }
                else -> {
                    when (val result = VpnController.updateWin()) {
                        is WinUpdateResult.Updated -> {
                            val persisted = updateWinConfigState(result.bytes)
                            if (!persisted) {
                                // only log the failure
                                Logger.w(
                                    LOG_TAG_PROXY,
                                    "$TAG; updateWinProxy: failed to persist WIN config state (continuing)"
                                )
                            }
                        }
                        // null without error: previous state stands, nothing to persist
                        is WinUpdateResult.NoChange -> {
                            Logger.i(LOG_TAG_PROXY, "$TAG; updateWinProxy: updateWin() reports no change, keeping previous state")
                        }
                        is WinUpdateResult.Failed -> {
                            Logger.w(LOG_TAG_PROXY, "$TAG; updateWinProxy: updateWin() failed: ${result.reason}")
                            return null
                        }
                    }
                }
            }
        }

        var fetchResult: Pair<Set<CountryConfig>, List<String>> = Pair(emptySet(), emptyList())
        val maxFetchRetries = 3
        for (attempt in 1..maxFetchRetries) {
            fetchResult = try {
                fetchAndConstructWinLocations()
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; updateWinProxy: fetchAndConstructWinLocations threw on attempt $attempt: ${e.message}", e)
                Pair(emptySet(), emptyList())
            }

            if (fetchResult.first.isNotEmpty()) {
                Logger.i(LOG_TAG_PROXY, "$TAG; updateWinProxy: fetched ${fetchResult.first.size} locations on attempt $attempt")
                break
            }

            if (attempt < maxFetchRetries) {
                Logger.w(LOG_TAG_PROXY, "$TAG; updateWinProxy: no locations on attempt $attempt, retrying in 1s…")
                delay(2_000L.milliseconds) // TODO: magic number
            }
        }

        val (newServers, removedSelectedIds) = fetchResult

        if (newServers.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; updateWinProxy: no locations after $maxFetchRetries attempts; cache unchanged")
            // Return empty list (not null) bytes persisted successfully, just no locations yet
            return emptyList()
        }

        val existingBeforeSync = if (removedSelectedIds.isNotEmpty()) {
            try {
                countryConfigRepo.getAllConfigs()
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "$TAG; updateWinProxy: could not snapshot configs before sync: ${e.message}")
                emptyList()
            }
        } else {
            emptyList()
        }

        try {
            syncWinServers(newServers)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; updateWinProxy: syncWinServers threw: ${e.message}", e)
            // Non-fatal; continue to re-add servers and notify UI
        }

        // Read enabled configs from the freshly-synced cache so we never re-add stale keys.
        val enabledConfigs = winCacheMutex.withLock {
            winServersCache.filter { it.isEnabled && !it.id.equals(AUTO_SERVER_ID, true) }.toList()
        }

        for (config in enabledConfigs) {
            try {
                val result = VpnController.addNewWinServer(config.key)
                if (result.first) {
                    Logger.i(LOG_TAG_PROXY, "$TAG; updateWinProxy: re-added server key=${config.key}")
                } else {
                    Logger.w(LOG_TAG_PROXY, "$TAG; updateWinProxy: failed to re-add server key=${config.key}: ${result.second}")
                    VpnController.stopRemoteServicesForServer(config.key)
                    persistentState.removeRemoteServicePorts(config.key)
                    // Mark as disabled in cache + DB so the UI reflects the real state
                    winCacheMutex.withLock {
                        winServersCache.firstOrNull { it.key == config.key }?.isEnabled = false
                    }
                    try {
                        val dbConfig = countryConfigRepo.getById(config.id)
                        if (dbConfig != null) {
                            dbConfig.isEnabled = false
                            countryConfigRepo.update(dbConfig)
                        }
                    } catch (dbErr: Exception) {
                        Logger.w(LOG_TAG_PROXY, "$TAG; updateWinProxy: could not mark server disabled in DB: ${dbErr.message}")
                    }
                }
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; updateWinProxy: exception re-adding server key=${config.key}: ${e.message}", e)
            }
        }

        if (removedSelectedIds.isNotEmpty()) {
            // Use the pre-sync snapshot because syncWinServers() already deleted removed rows.
            val removedConfigs = existingBeforeSync
                .filter { removedSelectedIds.contains(it.id) && !it.id.equals(AUTO_SERVER_ID, true) }

            if (removedConfigs.isNotEmpty()) {
                removedConfigs.forEach { removed ->
                    VpnController.stopRemoteServicesForServer(removed.key)
                    persistentState.removeRemoteServicePorts(removed.key)
                }
                Logger.w(LOG_TAG_PROXY, "$TAG; updateWinProxy: emitting removal event for ${removedConfigs.size} server(s)")
                // Emit on the shared-flow so any active ServerSelectionFragment shows the sheet
                _serverRemovedEvent.tryEmit(removedConfigs)
            }
        }

        val currentServers = winCacheMutex.withLock { winServersCache.toList() }
        Logger.i(LOG_TAG_PROXY, "$TAG; updateWinProxy: complete, ${currentServers.size} servers in cache, " +
                "${enabledConfigs.size} re-added to tunnel, ${removedSelectedIds.size} removed-selected notified")
        return currentServers
    }

    // re-registers the tunnel when its entitlement is stale; true skips plain updateWin()
    private suspend fun maybeReRegisterStaleEntitlement(): WinRefreshOutcome {
        if (!isTunnelEntitlementStale()) return WinRefreshOutcome.StillStale
        Logger.w(LOG_TAG_PROXY, "$TAG; maybeReRegisterStaleEntitlement: active WIN entitlement expired, refreshing registration")
        if (!isRpnEnabled()) {
            Logger.i(LOG_TAG_PROXY, "$TAG; maybeReRegisterStaleEntitlement: rpn disabled, skipping refresh")
            return WinRefreshOutcome.StillStale
        }
        return refreshWinEntitlement("expiry-refresh", forceServerQuery = true, restoreMachine = false)
    }

    private fun io(f: suspend () -> Unit) {
        stateObserverScope.launch { f() }
    }

    private fun getConfigFileName(id: Int,): String {
        return when (id) {
            WIN_ID -> WIN_STATE_FILE_NAME
            else -> ""
        }
    }

    private fun getJsonResponseFileName(id: Int): String {
        return when (id) {
            WIN_ID -> WIN_ENTITLEMENT_FILE_NAME
            else -> ""
        }
    }

    /**
     * Canonical folder for encrypted RPN files: app-internal storage.
     *
     * Returns the folder, creating it if necessary. Returns null only if mkdirs() fails.
     */
    private fun getRpnFolder(): File? {
        val folder = File(applicationContext.filesDir, RPN_PROXY_FOLDER_NAME)
        if (folder.exists()) return folder
        return if (folder.mkdirs()) folder else null
    }

    /**
     * One-time migration of WIN encrypted files from external storage
     * ([Context.getExternalFilesDir]) to internal storage ([Context.filesDir]).
     */
    private suspend fun migrateRpnFilesToInternalIfNeeded() {
        if (persistentState.rpnInternalStorageMigrationVersion >= RPN_STORAGE_MIGRATION_VERSION) return

        val internalFolder = getRpnFolder()
        if (internalFolder == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: internal folder unavailable, will retry next launch")
            return
        }
        val externalFolder = try {
            applicationContext.getExternalFilesDir(RPN_PROXY_FOLDER_NAME)
        } catch (_: Exception) {
            null
        }

        // migrate (and clean up) both legacy files. each result tells us whether it is
        // safe to repoint that file's DB path to internal storage.
        val stateResult = migrateOneRpnFile(externalFolder, internalFolder, WIN_STATE_FILE_NAME)
        val entResult = migrateOneRpnFile(externalFolder, internalFolder, WIN_ENTITLEMENT_FILE_NAME)

        // if either readable file could not be written to internal storage, keep its
        // external path in the DB and retry the whole migration next launch.
        if (!stateResult.repointToInternal || !entResult.repointToInternal) {
            Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: one or more files not fully migrated (state=${stateResult.summary}, entitlement=${entResult.summary}); will retry next launch")
            return
        }

        // DB paths to internal storage (the canonical location now).
        val proxy = try {
            db.getProxyById(WIN_ID)
        } catch (e: Exception) {
            // no usable row (fresh install, cleared DB, etc.). legacy external junk
            // was already cleaned up above; mark migration done.
            Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: no WIN proxy row, marking migration done (state=${stateResult.summary}, entitlement=${entResult.summary})", e)
            persistentState.rpnInternalStorageMigrationVersion = RPN_STORAGE_MIGRATION_VERSION
            return
        }

        if (proxy != null) {
            val newState = File(internalFolder, WIN_STATE_FILE_NAME).absolutePath
            val newEnt = File(internalFolder, WIN_ENTITLEMENT_FILE_NAME).absolutePath
            var changed = false
            if (proxy.configPath != newState) {
                proxy.configPath = newState
                changed = true
            }
            if (proxy.serverResPath != newEnt) {
                proxy.serverResPath = newEnt
                changed = true
            }
            if (changed) {
                try {
                    proxy.modifiedTs = System.currentTimeMillis()
                    db.update(proxy)
                    Logger.i(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: repointed WIN proxy paths to internal (state=${stateResult.summary}, entitlement=${entResult.summary})")
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: DB update failed, will retry next launch: ${e.message}", e)
                    return // do NOT set the flag; retry next launch
                }
            }
        }

        persistentState.rpnInternalStorageMigrationVersion = RPN_STORAGE_MIGRATION_VERSION
        Logger.i(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: migration complete (state=${stateResult.summary}, entitlement=${entResult.summary})")
    }

    private data class RpnMigrateResult(val repointToInternal: Boolean, val summary: String)

    /**
     * Migrates a single legacy RPN encrypted file from [externalFolder] to [internalFolder].
     */
    private suspend fun migrateOneRpnFile(
        externalFolder: File?,
        internalFolder: File,
        fileName: String
    ): RpnMigrateResult {
        val internalFile = File(internalFolder, fileName)

        if (externalFolder == null) return RpnMigrateResult(true, "no-external-folder")

        val externalFile = File(externalFolder, fileName)
        if (!externalFile.exists()) return RpnMigrateResult(true, "no-legacy-file")

        val bytes = try {
            EncryptedFileManager.readByteArray(applicationContext, externalFile)
        } catch (e: EncryptionException.DecryptionFailed) {
            // encrypted with a keyset that no longer exists (and never will
            // again). The data is irrecoverable, but fully reconstructable from the
            // entitlement / play billing / server via registerProxy() recovery. delete
            // the junk so the legacy external folder is left clean.
            Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: (key mismatch), deleting legacy external file", e)
            if (!externalFile.delete()) {
                Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: could not delete external file: ${externalFile.absolutePath}")
            }
            return RpnMigrateResult(true, "mismatch-deleted")
        } catch (e: EncryptionException) {
            // unreadable for another crypto reason; also unrecoverable. delete
            Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: unreadable (${e::class.simpleName}), deleting legacy external file", e)
            if (!externalFile.delete()) {
                Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: could not delete unreadable external file: ${externalFile.absolutePath}")
            }
            return RpnMigrateResult(true, "unreadable-deleted")
        } catch (e: Exception) {
            // not a known failure, do NOT delete the file
            Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: unexpected read error, will retry next launch: ${e.message}", e)
            return RpnMigrateResult(false, "read-error-retry")
        }

        if (bytes.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: external file empty, deleting legacy external file")
            externalFile.delete()
            return RpnMigrateResult(true, "empty-deleted")
        }

        // Re-encrypt into internal storage. EncryptedFileManager.write deletes any
        // pre-existing target first, so a partial earlier attempt is handled.
        // Serialize against concurrent storeWinEntitlement / updateWinConfigState writers
        // targeting the same internal path: EncryptedFileManager.write is non-atomic
        // (delete-then-write), so unsynchronized concurrent writes can interleave and
        // leave a corrupt/missing file, or let these stale (legacy) bytes overwrite a
        // fresh payment-derived entitlement written moments earlier. The external-file
        // read above is independent of internal writers and stays unlocked.
        val ok = winFileMutex.withLock {
            try {
                EncryptedFileManager.write(applicationContext, bytes, internalFile)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: internal write failed, keeping readable external file, will retry next launch: ${e.message}", e)
                return@withLock false
            }
        }
        if (!ok) {
            Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: internal write returned false, keeping readable external file, will retry next launch")
            return RpnMigrateResult(false, "write-failed-retry")
        }

        // Internal write succeeded; remove the legacy external copy. If the delete
        // fails (possible on FUSE external storage) we still repoint the DB - the
        // external file is now a stale duplicate and harmless.
        if (!externalFile.delete()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: migrated but could not delete external copy (harmless): ${externalFile.absolutePath}")
        }
        Logger.i(LOG_TAG_PROXY, "$TAG; migrateRpnFiles: $fileName: relocated to internal storage (${bytes.size} bytes)")
        return RpnMigrateResult(true, "relocated")
    }

    suspend fun getWinExistingStateData(): ByteArray? {
        val proxy = db.getProxyById(WIN_ID) ?: return null
        val cfg = proxy.configPath
        if (cfg.isEmpty()) return null
        val file = File(cfg)
        return winFileMutex.withLock {
            if (!file.exists()) return@withLock null
            try {
                val bytes = EncryptedFileManager.readByteArray(applicationContext, file)
                if (bytes.isNotEmpty()) bytes else null
            } catch (e: EncryptionException.DecryptionFailed) {
                // The file is an entitlement file: encrypted with a keyset that no longer exists
                // reconstruct from the entitlement file / play billing / server.
                Logger.w(LOG_TAG_PROXY, "$TAG; getWinExistingStateData: win state file (key mismatch), deleting: ${file.absolutePath}", e)
                if (!file.delete()) {
                    Logger.w(LOG_TAG_PROXY, "$TAG; getWinExistingStateData: failed to delete file(key mismatch): ${file.absolutePath}")
                }
                null
            } catch (e: EncryptionException) {
                Logger.w(LOG_TAG_PROXY, "$TAG; getWinExistingStateData: encrypted file unreadable (${e::class.simpleName}), returning null", e)
                null
            }
        }
    }

    suspend fun updateWinConfigState(byteArray: ByteArray?): Boolean {
        if (byteArray == null || byteArray.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; updateWinConfigState: byteArray is null or empty")
            return false
        }
        return try {
            val fileName = getConfigFileName(WIN_ID)
            val folder = getRpnFolder()
            if (folder == null) {
                Logger.e(LOG_TAG_PROXY, "$TAG; updateWinConfigState: failed to get rpn folder")
                return false
            }

            val file = File(folder, fileName)
            // Hold winFileMutex across the manual delete + EncryptedFileManager.write so
            // a concurrent migrateOneRpnFile / storeWinEntitlement writer cannot interleave
            // its own delete+write against this same path (EncryptedFileManager.write is
            // non-atomic delete-then-write).
            val ok = winFileMutex.withLock {
                if (file.exists()) file.delete()
                try {
                    EncryptedFileManager.write(applicationContext, byteArray, file)
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; updateWinConfigState: exception writing file: ${e.message}", e)
                    false
                }
            }

            if (!ok) {
                Logger.e(LOG_TAG_PROXY, "$TAG; updateWinConfigState: failed to write file: ${file.absolutePath}")
                return false
            }

            val proxy = try {
                db.getProxyById(WIN_ID)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; updateWinConfigState: failed to get proxy from DB: ${e.message}", e)
                null
            }

            val updateResult = if (proxy != null) {
                proxy.configPath = file.absolutePath
                proxy.modifiedTs = System.currentTimeMillis()
                try {
                    db.update(proxy)
                    true
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; updateWinConfigState: failed to update proxy: ${e.message}", e)
                    false
                }
            } else {
                val newProxy = RpnProxy(
                    id = WIN_ID,
                    name = WIN_NAME,
                    configPath = file.absolutePath,
                    serverResPath = "",
                    isActive = true,
                    isLockdown = false,
                    createdTs = System.currentTimeMillis(),
                    modifiedTs = System.currentTimeMillis(),
                    misc = "",
                    tunId = "",
                    latency = 0,
                    lastRefreshTime = System.currentTimeMillis()
                )
                try {
                    db.insert(newProxy)
                    true
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; updateWinConfigState: failed to insert proxy: ${e.message}", e)
                    false
                }
            }

            if (updateResult) {
                Logger.i(LOG_TAG_PROXY, "$TAG; updateWinConfigState: successfully updated config, size: ${byteArray.size}")
            } else {
                Logger.w(LOG_TAG_PROXY, "$TAG; updateWinConfigState: file written, DB update failed")
            }

            updateResult
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; err updating win config: ${e.message}", e)
            false
        }
    }

    /**
     * Fetches WIN server locations from the API and syncs with database and cache.
     * Returns a Pair of:
     * - First: Set of new/updated servers from API
     * - Second: List of removed server IDs that were in the selected list (for notifications)
     */
    suspend fun fetchAndConstructWinLocations(): Pair<Set<CountryConfig>, List<String>> {
         // Fetch from API
         val locationsRes = try {
             VpnController.getRpnLocations(RpnType.WIN)
         } catch (e: Exception) {
             Logger.e(LOG_TAG_PROXY, "$TAG; fetchAndConstructWinLocations: exception getting RPN props: ${e.message}", e)
             return Pair(emptySet(), emptyList())
         }

         val locations = locationsRes.first
         if (locations == null) {
             Logger.w(LOG_TAG_PROXY, "$TAG; err; win props is null")
             return Pair(emptySet(), emptyList())
         }

         val count = try {
             locations.len()
         } catch (e: Exception) {
             Logger.e(LOG_TAG_PROXY, "$TAG; fetchAndConstructWinLocations: exception getting locations count: ${e.message}", e)
             return Pair(emptySet(), emptyList())
         }

         if (count == 0L) {
             Logger.w(LOG_TAG_PROXY, "$TAG; err; no locations found in win props")
             return Pair(emptySet(), emptyList())
         }

         val newServers = mutableSetOf<CountryConfig>()
         for(i in 0 until count) {
             try {
                 val loc = locations.get(i)
                 if (loc == null) {
                     Logger.w(LOG_TAG_PROXY, "$TAG; err; location is null at index $i")
                     continue
                 }

                 // Validate essential fields
                 if (loc.cc.isNullOrEmpty() || loc.name.isNullOrEmpty() || loc.key.isNullOrEmpty()) {
                     Logger.w(LOG_TAG_PROXY, "$TAG; err; location has null or empty essential fields at index $i, cc=${loc.cc}, name=${loc.name}, key=${loc.key}")
                     continue
                 }

                 // Additional validation for address
                 val address = loc.addrs ?: ""
                 if (address.isEmpty()) {
                     Logger.w(LOG_TAG_PROXY, "$TAG; warning; location at index $i has empty address, cc=${loc.cc}, name=${loc.name}")
                 }

                 val id = "${loc.cc}-${loc.name}-${loc.key}"
                 val cfg = CountryConfig(
                     id = id,
                     cc = loc.cc,
                     name = loc.name,
                     address = address,
                     city = loc.city,
                     key = loc.key,
                     load = loc.load,
                     link = loc.link,
                     premium = loc.premium,
                     count = loc.count,
                     isActive = true,
                     ipv4 = true,
                     ipv6 = true
                 )
                 newServers.add(cfg)
             } catch (e: Exception) {
                 Logger.w(LOG_TAG_PROXY, "$TAG; err; error processing location at index $i: ${e.message}", e)
             }
         }

         // Get existing servers from DB to identify removed ones
         val existingServers = try {
             countryConfigRepo.getAllConfigs()
         } catch (e: Exception) {
             Logger.e(LOG_TAG_PROXY, "$TAG; err; failed to get existing servers: ${e.message}", e)
             emptyList()
         }

         val existingIds = existingServers.map { it.id }.toSet()
         val auto = existingServers.firstOrNull { it.id.contains(AUTO_SERVER_ID, ignoreCase = true) } ?: createAutoServer()
         newServers.add(auto)
         val newIds = newServers.map { it.id }.toSet()
         val removedIds = existingIds - newIds

         // Check if any removed servers were in the selected list
         val removedSelectedIds = mutableListOf<String>()
         if (removedIds.isNotEmpty()) {
             val keysToRemove = mutableSetOf<String>()
             for (removedId in removedIds) {
                 val removed = existingServers.firstOrNull { it.id == removedId }
                 if (removed != null && removed.isEnabled && !removed.id.equals(AUTO_SERVER_ID, true)) {
                     removedSelectedIds.add(removedId)
                     keysToRemove.add(removed.key)
                     Logger.w(LOG_TAG_PROXY, "$TAG; removed server $removedId (key=${removed.key}) was in tunnel")
                 }
             }
         }

         Logger.i(LOG_TAG_PROXY, "$TAG; fetchAndConstructWinLocations: new=${newServers.size}, existing=${existingIds.size}, removed=${removedIds.size}, removedSelected=${removedSelectedIds.size}")

         return Pair(newServers, removedSelectedIds)
    }

    /**
     * Enables a WIN server by its key.
     * Updates the database and in-memory cache upon successful activation.
     */
    suspend fun enableWinServer(key: String): Pair<Boolean, String> {
        if (key.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; enableWinServer: key is empty")
            return Pair(false, "Server key is empty")
        }

        val config = winCacheMutex.withLock {
            winServersCache.find { it.key == key }
        }

        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; enableWinServer: server with key $key not found in cache")
            return Pair(false, "Server with key $key not found")
        }

        // Check if already enabled
        if (config.isEnabled) {
            Logger.i(LOG_TAG_PROXY, "$TAG; enableWinServer: server $key already enabled")
            return Pair(true, "Server already enabled")
        }

        val res = try {
            VpnController.addNewWinServer(config.key)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; enableWinServer: exception calling VpnController for $key: ${e.message}", e)
            return Pair(false, "Failed to add server: ${e.message}")
        }

        if (res.first) {
            winCacheMutex.withLock {
                winServersCache.filter { it.key == key }.forEach { it.isEnabled = true }
            }
            config.catchAll = true
            config.lockdown = true
            config.isEnabled = true
            try {
                countryConfigRepo.update(config)
                // Record the selection for frequent-country tracking and refresh chips.
                countryConfigRepo.incrementSelectionCount(config.key)
                winCacheMutex.withLock {
                    winServersCache.filter { it.key == key }.forEach { it.selectionCount += 1 }
                }
                Logger.i(LOG_TAG_PROXY, "$TAG; enableWinServer: enabled rpn: $key")
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; enableWinServer: failed to update DB for $key: ${e.message}", e)
                // Revert cache change on DB failure
                winCacheMutex.withLock {
                    winServersCache.filter { it.key == key }.forEach { it.isEnabled = false }
                }
                config.catchAll = false
                config.isEnabled = false
                return Pair(false, "Failed to update database: ${e.message}")
            }
        } else {
            Logger.w(LOG_TAG_PROXY, "$TAG; enableWinServer: failed to enable server with key $key, error: ${res.second}")
        }
        return res
    }

    suspend fun setLockdownForWinServer(key: String, lockdown: Boolean) {
        if (key.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setLockdownForWinServer: key is empty")
            return
        }

        val config = winCacheMutex.withLock {
            winServersCache.find { it.key == key }
        }

        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setLockdownForWinServer: server with key $key not found")
            return
        }

        val oldValue = config.lockdown
        config.lockdown = lockdown
        winCacheMutex.withLock {
            winServersCache.filter { w -> w.key == key }.forEach { w ->
                w.lockdown = lockdown
            }
        }

        try {
            countryConfigRepo.update(config)
            Logger.i(LOG_TAG_PROXY, "$TAG; setLockdownForWinServer: set lockdown=$lockdown for server: $key")
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; setLockdownForWinServer: failed to update DB for $key: ${e.message}", e)
            // Revert on DB failure
            config.lockdown = oldValue
            winCacheMutex.withLock {
                winServersCache.filter { w -> w.key == key }.forEach { w ->
                    w.lockdown = oldValue
                }
            }
        }
    }

    suspend fun setCatchAllForWinServer(key: String, catchAll: Boolean) {
        if (key.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setCatchAllForWinServer: key is empty")
            return
        }

        val config = winCacheMutex.withLock {
            winServersCache.find { it.key == key }
        }

        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setCatchAllForWinServer: server with key $key not found")
            return
        }

        val oldCatchAll = config.catchAll
        val oldEnabled = config.isEnabled

        if (!config.isEnabled && catchAll) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setCatchAllForWinServer: enabling inactive server $key for catch-all")
            val res = try {
                VpnController.addNewWinServer(config.key)
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; setCatchAllForWinServer: exception enabling server $key: ${e.message}", e)
                return
            }

            if (res.first) {
                config.isEnabled = true
                config.catchAll = true
                Logger.i(LOG_TAG_PROXY, "$TAG; setCatchAllForWinServer: enabled server $key for catch-all")
                winCacheMutex.withLock {
                    winServersCache.filter { w -> w.key == key }.forEach { w ->
                        w.isEnabled = true
                        w.catchAll = true
                    }
                }
            } else {
                Logger.w(LOG_TAG_PROXY, "$TAG; setCatchAllForWinServer: failed to enable server $key for catch-all, error: ${res.second}")
                return
            }
        } else {
            config.catchAll = catchAll
            Logger.i(LOG_TAG_PROXY, "$TAG; setCatchAllForWinServer: set catchAll=$catchAll for server: $key")
            winCacheMutex.withLock {
                winServersCache.filter { w -> w.key == key }.forEach { w ->
                    w.catchAll = catchAll
                }
            }
        }

        try {
            countryConfigRepo.update(config)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; setCatchAllForWinServer: failed to update DB for $key: ${e.message}", e)
            // Revert changes on DB failure
            config.isEnabled = oldEnabled
            config.catchAll = oldCatchAll
            winCacheMutex.withLock {
                winServersCache.filter { w -> w.key == key }.forEach { w ->
                    w.isEnabled = oldEnabled
                    w.catchAll = oldCatchAll
                }
            }
        }
    }

    suspend fun setMobileOnlyForWinServer(key: String, mobileOnly: Boolean) {
        if (key.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setMobileOnlyForWinServer: key is empty")
            return
        }

        val config = winCacheMutex.withLock {
            winServersCache.find { it.key == key }
        }

        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setMobileOnlyForWinServer: server with key $key not found")
            return
        }

        val oldValue = config.mobileOnly
        config.mobileOnly = mobileOnly
        winCacheMutex.withLock {
            winServersCache.filter { w -> w.key == key }.forEach { w ->
                w.mobileOnly = mobileOnly
            }
        }

        try {
            countryConfigRepo.update(config)
            Logger.i(LOG_TAG_PROXY, "$TAG; setMobileOnlyForWinServer: set mobileOnly=$mobileOnly for server: $key")
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; setMobileOnlyForWinServer: failed to update DB for $key: ${e.message}", e)
            // Revert on DB failure
            config.mobileOnly = oldValue
            winCacheMutex.withLock {
                winServersCache.filter { w -> w.key == key }.forEach { w ->
                    w.mobileOnly = oldValue
                }
            }
        }

        if (config.isEnabled || (config.id.equals(AUTO_SERVER_ID, true) && isRelayEnabledForAnyLocation())) {
            VpnController.refreshOrPauseOrResumeOrReAddProxies("rpn:mobileOnly")
        }
    }

    suspend fun setSsidEnabledForWinServer(key: String, ssidEnabled: Boolean) {
        if (key.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setSsidEnabledForWinServer: key is empty")
            return
        }

        val config = winCacheMutex.withLock {
            winServersCache.find { it.key == key }
        }

        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; setSsidEnabledForWinServer: server with key $key not found")
            return
        }

        val oldValue = config.ssidBased
        config.ssidBased = ssidEnabled
        winCacheMutex.withLock {
            winServersCache.filter { w -> w.key == key }.forEach { w ->
                w.ssidBased = ssidEnabled
            }
        }

        try {
            countryConfigRepo.update(config)
            Logger.i(LOG_TAG_PROXY, "$TAG; setSsidEnabledForWinServer: set ssidEnabled=$ssidEnabled for server: $key")
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; setSsidEnabledForWinServer: failed to update DB for $key: ${e.message}", e)
            // Revert on DB failure
            config.ssidBased = oldValue
            winCacheMutex.withLock {
                winServersCache.filter { w -> w.key == key }.forEach { w ->
                    w.ssidBased = oldValue
                }
            }
        }

        if (config.isEnabled || (config.id.equals(AUTO_SERVER_ID, true) && isRelayEnabledForAnyLocation())) {
            VpnController.refreshOrPauseOrResumeOrReAddProxies("rpn:ssidEnabled")
        }
    }

    suspend fun disableWinServer(key: String): Pair<Boolean, String> {
        if (key.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; disableWinServer: key is empty")
            return Pair(false, "Server key is empty")
        }

        val config = winCacheMutex.withLock {
            winServersCache.find { it.key == key }
        }

        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; disableWinServer: server with key $key not found in cache")
            return Pair(false, "Server with key $key not found")
        }

        // Check if already disabled
        if (!config.isEnabled) {
            Logger.i(LOG_TAG_PROXY, "$TAG; disableWinServer: server $key already disabled")
            return Pair(true, "Server already disabled")
        }

        val res = try {
            VpnController.removeWinServer(config.key)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; disableWinServer: exception calling VpnController for $key: ${e.message}", e)
            return Pair(false, "Failed to remove server: ${e.message}")
        }

        if (res.first) {
            config.isEnabled = false
            winCacheMutex.withLock {
                winServersCache.filter { it.key == key }.forEach { it.isEnabled = false }
            }
                try {
                    countryConfigRepo.update(config)
                    persistentState.removeRemoteServicePorts(key)
                    Logger.i(LOG_TAG_PROXY, "$TAG; disableWinServer: disabled rpn: $key")
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; disableWinServer: failed to update DB for $key: ${e.message}", e)
                    // Revert cache change on DB failure
                    winCacheMutex.withLock {
                        winServersCache.filter { it.key == key }.forEach { it.isEnabled = true }
                    }
                    config.isEnabled = true
                    return Pair(false, "Failed to update database: ${e.message}")
                }
        } else {
            Logger.w(LOG_TAG_PROXY, "$TAG; disableWinServer: failed to disable server with key $key, error: ${res.second}")
        }
        return res
    }

    /**
     * Ensures AUTO server exists in database. Creates it if it doesn't exist.
     * AUTO server is a special server that represents automatic server selection.
     */
    suspend fun ensureAutoServerExists() {
        try {
            val autoServer = countryConfigRepo.getById(AUTO_SERVER_ID) ?: countryConfigRepo.getById(AUTO_SERVER_ID.lowercase())
            if (autoServer == null) {
                Logger.i(LOG_TAG_PROXY, "$TAG; ensureAutoServerExists: AUTO server not found, creating...")
                val newAutoServer = createAutoServer()
                countryConfigRepo.insert(newAutoServer)
                // Add to cache
                winCacheMutex.withLock {
                    winServersCache.add(newAutoServer)
                }
                Logger.i(LOG_TAG_PROXY, "$TAG; ensureAutoServerExists: AUTO server created successfully")
            } else {
                Logger.v(LOG_TAG_PROXY, "$TAG; ensureAutoServerExists: AUTO server already exists")
                // Ensure it's in the cache
                winCacheMutex.withLock {
                    if (winServersCache.none { it.id.equals(AUTO_SERVER_ID, true) }) {
                        winServersCache.add(autoServer)
                    }
                }
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; ensureAutoServerExists: error - ${e.message}", e)
        }
    }

    /**
     * Creates an AUTO server configuration
     */
    private fun createAutoServer(): CountryConfig {
        return CountryConfig(
            id = AUTO_SERVER_ID,
            cc = AUTO_COUNTRY_CODE,
            name = AUTO_SERVER_ID,
            address = AUTO_SERVER_ID,
            city = AUTO_SERVER_ID,
            key = AUTO_SERVER_ID,
            load = 0,
            link = 0,
            count = 1,
            premium = true,
            isActive = true,
            isEnabled = false, // Not enabled by default
            catchAll = true,
            lockdown = true,
            mobileOnly = false,
            ssidBased = false,
            priority = 999, // Highest priority so it appears first
            ssids = "",
            lastModified = System.currentTimeMillis()
        )
    }

    /**
     * Gets AUTO server from database/cache.
     *
     * If the AUTO server is absent from both the in-memory cache and the database (e.g. on first
     * launch or if [load] hasn't been called yet), [ensureAutoServerExists] is invoked to create
     * and persist it, and the newly-created entry is returned.  This makes the function
     * self-healing so that callers never see a spurious null.
     */
    suspend fun getAutoServer(): CountryConfig? {
        return try {
            val cached = winCacheMutex.withLock {
                winServersCache.find { it.id.equals(AUTO_SERVER_ID, true) }
            }
            if (cached != null) return cached

            val fromDb = countryConfigRepo.getById(AUTO_SERVER_ID) ?: countryConfigRepo.getById(AUTO_SERVER_ID.lowercase())
            if (fromDb != null) {
                // Opportunistically warm the cache so subsequent calls hit the fast path.
                winCacheMutex.withLock {
                    if (winServersCache.none { it.id.equals(AUTO_SERVER_ID, true) }) {
                        winServersCache.add(fromDb)
                    }
                }
                return fromDb
            }

            Logger.w(LOG_TAG_PROXY, "$TAG; getAutoServer: AUTO server missing from cache and DB, creating via ensureAutoServerExists")
            ensureAutoServerExists()

            winCacheMutex.withLock {
                winServersCache.find { it.id.equals(AUTO_SERVER_ID, true) }
            } ?: countryConfigRepo.getById(AUTO_SERVER_ID) ?: countryConfigRepo.getById(AUTO_SERVER_ID.lowercase())
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; getAutoServer: err: ${e.message}", e)
            null
        }
    }

    /**
     * True when the AUTO sentinel has automation (mobile-only or
     * SSID-based) enabled
     */
    suspend fun isAutoAutomationEnabled(): Boolean {
        return try {
            val auto = getAutoServer() ?: return false
            auto.mobileOnly || auto.ssidBased
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; isAutoAutomationEnabled: err: ${e.message}")
            false
        }
    }

    /**
     * True when at least one enabled non-AUTO location has relay (hop) on.
     * Used to warn before enabling automation (mobile-only / SSID) on AUTO:
     * relayed traffic enters via AUTO, so AUTO being paused pauses every
     * relayed location with it.
     */
    suspend fun isRelayEnabledForAnyLocation(): Boolean {
        return try {
            winCacheMutex.withLock {
                winServersCache.any {
                    it.isEnabled && !it.id.equals(AUTO_SERVER_ID, true) && it.hopEnabled
                }
            }
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; isRelayEnabledForAnyLocation: err: ${e.message}")
            false
        }
    }

    /**
     * Updates AUTO server state in database and cache
     */
    suspend fun updateAutoServerState(autoServer: CountryConfig) {
        try {
            countryConfigRepo.update(autoServer)
            // Update cache
            winCacheMutex.withLock {
                val index = winServersCache.indexOfFirst { it.key == AUTO_SERVER_ID }
                if (index >= 0) {
                    winServersCache[index] = autoServer
                }
            }
            Logger.i(LOG_TAG_PROXY, "$TAG; updateAutoServerState: AUTO server updated, isEnabled=${autoServer.isEnabled}")
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; updateAutoServerState: error - ${e.message}", e)
        }
    }

     /**
      * Syncs fetched servers with database and cache.
      * This should be called after fetchAndConstructWinLocations.
      * AUTO server is protected and never deleted.
      */
     suspend fun syncWinServers(servers: Set<CountryConfig>) {
         try {
             // Ensure AUTO server exists before syncing
             ensureAutoServerExists()

             // get the current server list before sync so we can find removed servers
             // and clean up their ProxyApplicationMapping entries.
             val serversBefore = try {
                 countryConfigRepo.getAllConfigs()
             } catch (e: Exception) {
                 Logger.w(LOG_TAG_PROXY, "$TAG; syncWinServers: could not read pre-sync servers: ${e.message}")
                 emptyList()
             }

             // Sync to database (this handles insertions, updates, and deletions)
             val syncServerList = if (servers.isEmpty()) {
                 Logger.w(LOG_TAG_PROXY, "$TAG; syncWinServers: empty server list, clearing DB except AUTO")
                    emptyList()
             } else {
                 servers.toList()
             }

             // Sync to database (AUTO server is protected in the repository method)
             countryConfigRepo.syncServers(syncServerList)

             // clean up proxy-app mappings for every server that was removed from the DB.
             val newServerKeys = servers.map { it.key }.toSet()
             val removedServers = serversBefore.filter {
                 it.id != AUTO_SERVER_ID && !newServerKeys.contains(it.key)
             }
             if (removedServers.isNotEmpty()) {
                 removedServers.forEach { removed ->
                     ProxyManager.removeProxyId(Backend.RpnWin + removed.key)
                     Logger.i(LOG_TAG_PROXY, "$TAG; syncWinServers: removed proxy mapping for stale server key=${removed.key}")
                 }
             }

             // Read back from DB to ensure consistency
             val existingServers = try {
                 countryConfigRepo.getAllConfigs()
             } catch (e: Exception) {
                 Logger.e(LOG_TAG_PROXY, "$TAG; syncWinServers: failed to read from DB after sync: ${e.message}", e)
                 emptyList()
             }

             // Update cache - clear and refill with new data
             winCacheMutex.withLock {
                 winServersCache.clear()
                 if (existingServers.isNotEmpty()) {
                     winServersCache.addAll(existingServers)
                 }
             }

             Logger.i(LOG_TAG_PROXY, "$TAG; syncWinServers: synced ${servers.size} servers to DB, ${existingServers.size} in cache, ${removedServers.size} proxy mappings cleaned")
         } catch (e: Exception) {
             Logger.e(LOG_TAG_PROXY, "$TAG; syncWinServers: error - ${e.message}", e)
         }
     }

     /**
      * Refreshes WIN servers from API and returns information about removed servers.
      * This is useful for UI to detect and notify users about removed selected servers.
      * Returns a Pair of:
      * - First: List of all current servers after refresh
      * - Second: List of CountryConfig objects that were removed and were in the selected list
      */
     suspend fun refreshWinServers(): Pair<List<CountryConfig>, List<CountryConfig>> {
         try {
             val existingServers = countryConfigRepo.getAllConfigs()
             val (newServers, removedSelectedIds) = fetchAndConstructWinLocations()

             if (newServers.isEmpty()) {
                 retryLocationFetch()
                 return Pair(emptyList(), emptyList())
             }

             // Sync to DB and cache
             syncWinServers(newServers)

            // Find the actual removed server objects for notification
            val removedServers = existingServers.filter { removedSelectedIds.contains(it.id) && !it.id.equals(AUTO_SERVER_ID, true) }
            if (removedServers.isNotEmpty()) {
                removedServers.forEach { removed ->
                    VpnController.stopRemoteServicesForServer(removed.key)
                    persistentState.removeRemoteServicePorts(removed.key)
                }
            }

             Logger.i(LOG_TAG_PROXY, "$TAG; refreshWinServers: refreshed ${newServers.size} servers, ${removedServers.size} selected servers removed")
             // Return the cache populated by syncWinServers (read from DB) instead of the
             // freshly-constructed API objects.  API objects are built with default field values
             // (e.g. isFavourite = false), so returning them would silently clear every country's
             // favourite flag in the in-memory allServers list inside ServerSelectionFragment.
             val freshList = winCacheMutex.withLock { winServersCache.toList() }
             return Pair(freshList, removedServers)
         } catch (e: Exception) {
             Logger.e(LOG_TAG_PROXY, "$TAG; refreshWinServers: error - ${e.message}", e)
             return Pair(emptyList(), emptyList())
         }
     }

    suspend fun isAnyProxyLockdown(proxies: List<String>): Boolean {
        val autoWinId = VpnController.getWinByKey("")?.id() ?: VpnController.getWinProxyId()
        var lockdown = false
        proxies.forEach { pid ->
            val key = pid.removePrefix(Backend.RpnWin)
            val isAuto = pid == Backend.RpnWin ||
                (autoWinId != null && pid == autoWinId) ||
                key.equals(AUTO_SERVER_ID, true) ||
                key == "**" ||
                key == "??"
            val config = winCacheMutex.withLock {
                if (isAuto) {
                    winServersCache.find { it.id.equals(AUTO_SERVER_ID, true) }
                } else {
                    winServersCache.find {
                        it.id == pid || it.key == pid || it.id == key || it.key.equals(key, ignoreCase = true)
                    }
                }
            }
            lockdown = (config?.isEnabled == true) && config.lockdown
            if (lockdown) return true
        }

        return lockdown
    }

    suspend fun getAllPossibleConfigIdsForApp(
        uid: Int,
        ip: String,
        port: Int,
        domain: String,
        usesMobileNw: Boolean,
        ssid: String,
        isWifiActive: Boolean = !usesMobileNw,
        hasActiveNetwork: Boolean = true
    ): List<String> {
        val proxyIds: MutableList<String> = mutableListOf()

        Logger.vv(LOG_TAG_PROXY, "$TAG; getAllPossibleConfigIdsForApp: init $uid, $ip, $port, $domain, $usesMobileNw, $ssid")
        // collect all proxy-ids for this uid
        val allProxyIdsForApp = try {
            ProxyManager.getProxyIdsForApp(uid)
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; error getting proxy ids for app $uid: ${e.message}", e)
            emptyList()
        }

        val rpnProxyIdsForApp = allProxyIdsForApp.filter { it.startsWith(Backend.RpnWin) }

        Logger.v(LOG_TAG_PROXY, "$TAG; allProxyIdsForApp: $allProxyIdsForApp, rpnProxyIdsForApp: $rpnProxyIdsForApp")

        // app-specific configs may be empty if the app is not configured
        if (rpnProxyIdsForApp.isNotEmpty()) {
            for (pid in rpnProxyIdsForApp) {
                val canUse = canUseConfig(pid, "app($uid)", usesMobileNw, isWifiActive, hasActiveNetwork, ssid)
                if (canUse) {
                    val key = pid.removePrefix(Backend.RpnWin)
                    val isAutoPid = pid == Backend.RpnWin ||
                        key.equals(AUTO_SERVER_ID, ignoreCase = true) ||
                        key == "**" ||
                        key == "??"
                    if (isAutoPid) {
                        val id = VpnController.getWinByKey("")?.id()
                        if (id != null) proxyIds.add(id)
                    } else {
                        proxyIds.add(pid)
                    }
                }
            }
        }

        if (isAnyProxyLockdown(proxyIds)) {
            Logger.i(LOG_TAG_PROXY, "$TAG lockdown rpn for app($uid) => return $proxyIds")
            moveAutoServerIdToEnd(proxyIds)
            return proxyIds
        }

        // once the app-specific config is added, check if any catch-all config is enabled
        // if catch-all config is enabled, then add the config id to the list
        val cac = winCacheMutex.withLock {
            try {
                winServersCache.filter { it.isEnabled && it.catchAll }.toList()
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; error filtering catch-all configs: ${e.message}", e)
                emptyList()
            }
        }

        Logger.v(LOG_TAG_PROXY, "$TAG; cac: $cac")
        cac.forEach {
            try {
                val configId = Backend.RpnWin + it.key
                if (isEligibleForNetwork(
                        it.key,
                        usesMobileNw,
                        isWifiActive,
                        hasActiveNetwork,
                        ssid,
                        it.mobileOnly,
                        it.ssidBased,
                        it.ssids
                    ) && !proxyIds.contains(configId)
                ) {
                    val id = if (configId.contains(AUTO_SERVER_ID, true)) {
                        VpnController.getWinByKey("")?.id()
                    } else {
                        configId
                    }
                    if (id != null) proxyIds.add(id)
                    Logger.i(
                        LOG_TAG_PROXY,
                        "$TAG catch-all config is active: ${it.key}, ${it.name} => add $id"
                    )
                }
            } catch (e: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; error processing catch-all config ${it.id}: ${e.message}", e)
            }
        }

        // the proxyIds list will contain the ip-app specific, domain-app specific, app specific,
        // universal ip, universal domain, catch-all and default configs in the order of priority
        // the go-tun will check the routing based on the order of the list
        moveAutoServerIdToEnd(proxyIds)
        Logger.i(LOG_TAG_PROXY, "$TAG returning proxy ids for $uid, $ip, $port, $domain: $proxyIds")
        return proxyIds
    }

    // the auto server id is always evaluated last, so any specific cc config present in the list
    // takes priority over it
    private suspend fun moveAutoServerIdToEnd(proxyIds: MutableList<String>) {
        val autoId = VpnController.getWinByKey("")?.id() ?: return
        // true if any element was removed from this collection, or false when no
        // elements were removed
        if (proxyIds.removeAll { it == autoId }) {
            proxyIds.add(autoId)
        }
    }

    private suspend fun isEligibleForNetwork(
        id: String,
        usesMobileNw: Boolean,
        isWifiActive: Boolean,
        hasActiveNetwork: Boolean,
        ssid: String,
        mobileOnlySetting: Boolean,
        ssidEnabled: Boolean,
        configuredSsids: String? = null
    ): Boolean {
        if (!mobileOnlySetting && !ssidEnabled) return true

        val ssids =
            configuredSsids
                ?: winCacheMutex.withLock {
                    if (id == Backend.RpnWin || id.equals(AUTO_SERVER_ID, true)) {
                        winServersCache.find { it.id.equals(AUTO_SERVER_ID, true) }?.ssids
                    } else {
                        winServersCache.find { it.id == id || it.key == id }?.ssids
                    }
                }
                ?: run {
                    Logger.e(LOG_TAG_PROXY, "isEligibleForNetwork: config is null for id: $id")
                    return mobileOnlySetting && usesMobileNw
                }

        return ProxyAutomationEvaluator.evaluate(
            mobileOnly = mobileOnlySetting,
            isMobileActive = usesMobileNw,
            ssidBased = ssidEnabled,
            isWifiActive = isWifiActive,
            hasActiveNetwork = hasActiveNetwork,
            configuredSsids = ssids,
            ssid = ssid,
            matchesSsidList = ::matchesSsidList
        ).canResume
    }

    private suspend fun canUseConfig(
        id: String,
        type: String,
        usesMobileNw: Boolean,
        isWifiActive: Boolean,
        hasActiveNetwork: Boolean,
        ssid: String
    ): Boolean {
        if (id.isEmpty()) {
            return false
        }
        val actualId = id.removePrefix(Backend.RpnWin)
        val isAutoPid = id == Backend.RpnWin ||
            actualId == Backend.RpnWin ||
            actualId.equals(AUTO_SERVER_ID, ignoreCase = true) ||
            actualId == "**" ||
            actualId == "??"

        val config = winCacheMutex.withLock {
            if (isAutoPid) {
                winServersCache.find { it.id.equals(AUTO_SERVER_ID, true) }
            } else {
                winServersCache.find { it.id == id || it.id == actualId || it.key == id || it.key.equals(actualId, ignoreCase = true) }
            }
        }

        if (config == null) {
            Logger.e(LOG_TAG_PROXY, "$TAG; config null($actualId) no need to proceed, return empty")
            return false
        }

        Logger.vv(LOG_TAG_PROXY, "$TAG; config-details: $config")

        if (!config.isEnabled) {
            Logger.v(LOG_TAG_PROXY, "$TAG wg for $type is disabled, skip id: $id")
            return false
        }

        val lockdown = config.lockdown

        if (lockdown && isEligibleForNetwork(actualId, usesMobileNw, isWifiActive, hasActiveNetwork, ssid, config.mobileOnly, config.ssidBased, config.ssids)) {
            Logger.d(LOG_TAG_PROXY, "$TAG; lockdown wg for $type => return $id")
            return true // no need to proceed further for lockdown
        }

        // check if the config is active and if it can be used on this network
        if (isEligibleForNetwork(actualId, usesMobileNw, isWifiActive, hasActiveNetwork, ssid, config.mobileOnly, config.ssidBased, config.ssids)) {
            Logger.d(LOG_TAG_PROXY, "$TAG active wg for $type => add $id")
            return true
        }

        Logger.v(
            LOG_TAG_PROXY,
            "$TAG wg for $type not active or not eligible nw, return empty, for id: $id, usesMobileNw: $usesMobileNw, ssid: $ssid"
        )
        return false
    }

    private fun matchesWildcard(pattern: String, text: String): Boolean {
        if (pattern.isEmpty() || text.isEmpty()) {
            Logger.v(LOG_TAG_PROXY, "$TAG; matchesWildcard: empty pattern or text")
            return false
        }

        // Convert wildcard pattern to regex
        // * matches any sequence of characters
        // ? matches any single character
        return try {
            val regexPattern = pattern
                .replace(".", "\\.")  // Escape dots
                .replace("*", ".*")   // Convert * to .*
                .replace("?", ".")    // Convert ? to .

            val matches = text.matches(Regex(regexPattern, RegexOption.IGNORE_CASE))
            val contains = text.contains(pattern, ignoreCase = true)

            matches || contains
        } catch (e: Exception) {
            Logger.w(LOG_TAG_PROXY, "$TAG; matchesWildcard: invalid wildcard pattern: $pattern, error: ${e.message}")
            // Fallback to simple contains check
            try {
                text.contains(pattern, ignoreCase = true)
            } catch (e2: Exception) {
                Logger.e(LOG_TAG_PROXY, "$TAG; matchesWildcard: fallback also failed: ${e2.message}", e2)
                false
            }
        }
    }

    fun matchesSsidList(ssidList: String, ssid: String): Boolean {
        val ssidItems = SsidItem.parseStorageList(ssidList)

        // unknown SSID must never match a stored SSID list.
        if (ssidItems.isEmpty() && isEmptyStoredSsidList(ssidList)) {
            // Empty list means match all
            Logger.v(LOG_TAG_PROXY, "$TAG; matchesSsidList: empty ssidList, match all")
            return true
        }

        if (ssid.isEmpty()) {
            Logger.v(LOG_TAG_PROXY, "$TAG; matchesSsidList: empty ssid, no match")
            return false
        }

        if (ssidItems.isEmpty()) { // treat empty as match all
            return true
        }

        // Separate EQUAL items from NOT_EQUAL items
        val equalItems = ssidItems.filter { it.type.isEqual }
        val notEqualItems = ssidItems.filter { !it.type.isEqual }

        // Check NOT_EQUAL items first - if any match, return false
        val notEqualMatch = notEqualItems.any { ssidItem ->
            try {
                when {
                    ssidItem.type.isExact -> {
                        ssidItem.name.equals(ssid, ignoreCase = true)
                    }
                    else -> { // wildcard
                        matchesWildcard(ssidItem.name, ssid)
                    }
                }
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "$TAG; matchesSsidList: error matching NOT_EQUAL item: ${e.message}")
                false
            }
        }

        if (notEqualMatch) {
            return false
        }

        // If there are only NOT_EQUAL items and none matched, return true
        if (equalItems.isEmpty() && notEqualItems.isNotEmpty()) {
            return true
        }

        // Check EQUAL items (exact or wildcard)
        return equalItems.any { ssidItem ->
            try {
                when {
                    ssidItem.type.isExact -> {
                        ssidItem.name.equals(ssid, ignoreCase = true)
                    }
                    else -> { // wildcard
                        matchesWildcard(ssidItem.name, ssid)
                    }
                }
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "$TAG; matchesSsidList: error matching EQUAL item: ${e.message}")
                false
            }
        }
    }

    private fun isEmptyStoredSsidList(ssidList: String): Boolean {
        if (ssidList.isBlank()) return true
        return try {
            JSONArray(ssidList).length() == 0
        } catch (_: JSONException) {
            false
        }
    }

    /**
     * Update SSID based status for a country
     * @param cc Country code
     * @param ssidBased Whether SSID-based connection is enabled
     */
    suspend fun updateSsidBased(key: String, ssidBased: Boolean) {
        if (key.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; updateSsidBased: cc is empty")
            return
        }

        val config = winCacheMutex.withLock {
            winServersCache.find { it.key == key }
        }

        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; updateSsidBased: config not found in cache for key: $key")
            return
        }

        val oldValue = config.ssidBased

        try {
            countryConfigRepo.updateSsidBased(key, ssidBased)

            // Update cache
            winCacheMutex.withLock {
                val cachedConfig = winServersCache.find { it.key == key }
                if (cachedConfig != null) {
                    winServersCache.remove(cachedConfig)
                    winServersCache.add(cachedConfig.copy(ssidBased = ssidBased, lastModified = System.currentTimeMillis()))
                } else {
                    Logger.w(LOG_TAG_PROXY, "$TAG; updateSsidBased: config disappeared from cache for key: $key")
                }
            }

            Logger.i(LOG_TAG_PROXY, "$TAG; updateSsidBased: $key = $ssidBased")

            // Trigger connection monitor to update SSID info if country is selected
            val keyExists = winCacheMutex.withLock { winServersCache.any { it.key == key } }
            if (keyExists) {
                try {
                    if (oldValue != ssidBased) {
                        VpnController.notifyConnectionMonitor(enforcePolicyChange = true)
                    }
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; updateSsidBased: failed to refresh proxies: ${e.message}", e)
                    // Don't revert DB change if only the VPN controller refresh failed
                }
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; error updating SSID based for $key: ${e.message}", e)
            // Revert cache on DB failure
            winCacheMutex.withLock {
                val cachedConfig = winServersCache.find { it.key == key }
                if (cachedConfig != null) {
                    winServersCache.remove(cachedConfig)
                    winServersCache.add(cachedConfig.copy(ssidBased = oldValue))
                }
            }
        }

        if (config.isEnabled || (config.id.equals(AUTO_SERVER_ID, true) && isRelayEnabledForAnyLocation())) {
            // Refresh proxies to immediately pause/resume based on new SSID setting
            VpnController.refreshOrPauseOrResumeOrReAddProxies("rpn:ssidEnabled")
        }
    }

    /**
     * Update SSID list for a country
     * @param cc Country code
     * @param ssids JSON string of SSID items
     */
    suspend fun updateSsids(key: String, ssids: String) {
        if (key.isEmpty()) {
            Logger.w(LOG_TAG_PROXY, "$TAG; updateSsids: cc is empty")
            return
        }

        val config = winCacheMutex.withLock {
            winServersCache.find { it.key == key }
        }

        if (config == null) {
            Logger.w(LOG_TAG_PROXY, "$TAG; updateSsids: config not found in cache for key: $key")
            return
        }

        val oldSsids = config.ssids

        try {
            countryConfigRepo.updateSsids(key, ssids)

            // Update cache
            winCacheMutex.withLock {
                val cachedConfig = winServersCache.find { it.key == key }
                if (cachedConfig != null) {
                    winServersCache.remove(cachedConfig)
                    winServersCache.add(cachedConfig.copy(ssids = ssids, lastModified = System.currentTimeMillis()))
                } else {
                    Logger.w(LOG_TAG_PROXY, "$TAG; updateSsids: config disappeared from cache for key: $key")
                }
            }

            Logger.i(LOG_TAG_PROXY, "$TAG; updateSsids: $key, ssids length=${ssids.length}")

            // If country is selected and SSID based enabled, refresh proxies.
            // Read both pieces of state in one lock to avoid a bare read.
            val (keyExists, isSsidBased) = winCacheMutex.withLock {
                val c = winServersCache.find { it.key == key }
                Pair(c != null, c?.ssidBased == true)
            }
            if (keyExists && isSsidBased) {
                try {
                    VpnController.notifyConnectionMonitor(enforcePolicyChange = true)
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_PROXY, "$TAG; updateSsids: failed to refresh proxies: ${e.message}", e)
                    // Don't revert DB change if only the VPN controller refresh failed
                }
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; error updating SSIDs for $key: ${e.message}", e)
            // Revert cache on DB failure
            winCacheMutex.withLock {
                val cachedConfig = winServersCache.find { it.key == key }
                if (cachedConfig != null) {
                    winServersCache.remove(cachedConfig)
                    winServersCache.add(cachedConfig.copy(ssids = oldSsids))
                }
            }
        }

        if (config.isEnabled || (config.id.equals(AUTO_SERVER_ID, true) && isRelayEnabledForAnyLocation())) {
            // refresh proxies to immediately pause/resume based on new SSID setting
            VpnController.refreshOrPauseOrResumeOrReAddProxies("rpn:ssids")
        }
    }

    suspend fun getCountryConfigByKey(key: String): CountryConfig? {
        return try {
            winCacheMutex.withLock {
                winServersCache.find { it.key.equals(key, ignoreCase = true) }
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; error getting country config for $key: ${e.message}", e)
            null
        }
    }

    /**
     * Cleanup method to cancel observer job and release resources.
     * Should be called when the manager is no longer needed.
     */
    fun cleanup() {
        try {
            stateObserverJob.cancel()
            Logger.i(LOG_TAG_PROXY, "$TAG; cleanup: observer job cancelled")
        } catch (e: Exception) {
            Logger.e(LOG_TAG_PROXY, "$TAG; cleanup: error cancelling observer job: ${e.message}", e)
        }
    }

    data class RpnStats(val routerStats: RouterStats?, val mtu: Long?, val ip4: Boolean?, val ip6: Boolean?, val addr: String?)
    suspend fun stats(): String {
        val sb = StringBuilder()
        sb.append("   Rpn active: ${isRpnActive()}\n\n")

        if (!isRpnActive()) return sb.toString()

        val enabledServers = winCacheMutex.withLock { winServersCache.filter { it.isEnabled } }
        enabledServers.forEach {
            val id = if (it.key.equals(AUTO_SERVER_ID, true)) {
                Backend.RpnWin
            } else {
                it.key
            }
            val stats = VpnController.getRpnStats(id)
            val routerStats = stats?.routerStats
            sb.append("   id: ${it.id}, name: ${it.name}\n")
            sb.append("   always-on? ${it.catchAll}\n")
            sb.append("   lockdown? ${it.lockdown}\n")
            sb.append("   mobile-only? ${it.mobileOnly}\n")
            sb.append("   ssid-only? ${it.ssidBased}")
            if (it.ssidBased) {
                sb.append(", ssids: ${it.ssids}")
            }
            sb.append("\n")
            sb.append("   ifaddr: ${routerStats?.addrs}").append("\n")
            sb.append("   mtu: ${stats?.mtu}\n")
            sb.append("   status: ${routerStats?.status}\n")
            sb.append("   statusReason: ${routerStats?.statusReason}\n")
            sb.append("   ip4: ${stats?.ip4}\n")
            sb.append("   ip6: ${stats?.ip6}\n")
            sb.append("   rx: ${routerStats?.rx}\n")
            sb.append("   tx: ${routerStats?.tx}\n")
            sb.append("   lastRx: ${getRelativeTimeSpan(routerStats?.lastRx)}\n")
            sb.append("   lastTx: ${getRelativeTimeSpan(routerStats?.lastTx)}\n")
            sb.append("   lastGoodRx: ${getRelativeTimeSpan(routerStats?.lastGoodRx)}\n")
            sb.append("   lastGoodTx: ${getRelativeTimeSpan(routerStats?.lastGoodTx)}\n")
            sb.append("   lastRxErr: ${routerStats?.lastRxErr}\n")
            sb.append("   lastTxErr: ${routerStats?.lastTxErr}\n")
            sb.append("   lastOk: ${getRelativeTimeSpan(routerStats?.lastOK)}\n")
            sb.append("   lastOpen: ${getRelativeTimeSpan(routerStats?.lastOpen)}\n")
            sb.append("   hdl: ${routerStats?.hdl}\n")
            sb.append("   since: ${getRelativeTimeSpan(routerStats?.since)}\n")
            sb.append("   addr: ${stats?.addr ?: "N/A"}\n")
            sb.append("   errRx: ${routerStats?.errRx}\n")
            sb.append("   errTx: ${routerStats?.errTx}\n")
            sb.append("   extra: ${routerStats?.extra}\n\n")
            val s = sb.toString()
            Logger.d(LOG_TAG_PROXY, "$TAG; id: $id stats:\n$s")
        }
        if (sb.isEmpty()) {
            sb.append("   N/A\n\n")
        }
        return sb.toString()
    }

    data class ActiveRpnAddlInfo(val key: String, val name: String, val cc: String, val city: String, val addr: String, val pubPub: String, val load: Int, val allowed: String, val count: Int, val excluded: Boolean, val link: Int, val premium: Boolean)


}