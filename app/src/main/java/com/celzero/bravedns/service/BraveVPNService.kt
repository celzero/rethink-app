/*
 * Copyright 2019 Jigsaw Operations LLC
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

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.InvalidForegroundServiceTypeException
import android.app.KeyguardManager
import android.app.MissingForegroundServiceTypeException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build.VERSION
import android.os.Build.VERSION_CODES
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.SystemClock.elapsedRealtime
import android.system.OsConstants.AF_INET
import android.system.OsConstants.AF_INET6
import android.util.Log
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.celzero.bravedns.BuildConfig
import com.celzero.bravedns.R
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.AppInfo
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.ConsoleLog
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.RefreshDatabase
import com.celzero.bravedns.database.RpnLog
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.iab.SubscriptionCheckWorker
import com.celzero.bravedns.net.doh.Transaction
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServiceStartResult
import com.celzero.bravedns.net.manager.ConnectionTracer
import com.celzero.bravedns.receiver.NotificationActionReceiver
import com.celzero.bravedns.receiver.UserPresentReceiver
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager.RpnType
import com.celzero.bravedns.rpnproxy.RpnProxyManager.WinUpdateResult
import com.celzero.bravedns.scheduler.RpnProxyUpdateWorker
import com.celzero.bravedns.scheduler.VpnAutoRestartManager
import com.celzero.bravedns.scheduler.WgProxyPingController
import com.celzero.bravedns.service.FirewallManager.NOTIF_CHANNEL_ID_FIREWALL_ALERTS
import com.celzero.bravedns.service.ProxyManager.ID_WG_BASE
import com.celzero.bravedns.tunnel.TunDnsManager
import com.celzero.bravedns.ui.NotificationHandlerActivity
import com.celzero.bravedns.ui.activity.MiscSettingsActivity
import com.celzero.bravedns.ui.activity.TunnelSettingsActivity
import com.celzero.bravedns.util.BackgroundAccessibilityService
import com.celzero.bravedns.util.BubbleHelper
import com.celzero.bravedns.util.CoFactory
import com.celzero.bravedns.util.ConnectivityCheckHelper
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.FlightRecorder
import com.celzero.bravedns.util.Constants.Companion.INIT_TIME_MS
import com.celzero.bravedns.util.Constants.Companion.INVALID_UID
import com.celzero.bravedns.util.Constants.Companion.NOTIF_INTENT_EXTRA_ACCESSIBILITY_NAME
import com.celzero.bravedns.util.Constants.Companion.NOTIF_INTENT_EXTRA_ACCESSIBILITY_VALUE
import com.celzero.bravedns.util.Constants.Companion.PRIMARY_USER
import com.celzero.bravedns.util.Constants.Companion.UID_EVERYBODY
import com.celzero.bravedns.util.CustomProxyHelper
import com.celzero.bravedns.util.Daemons
import com.celzero.bravedns.util.IPUtil
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.KnownPorts
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_BATCH_LOGGER
import com.celzero.bravedns.util.Logger.LOG_TAG_CONNECTION
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.NotificationActionType
import com.celzero.bravedns.util.OrbotHelper
import com.celzero.bravedns.util.TunnelRoutes
import com.celzero.bravedns.util.UIUtils.getAccentColor
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.notifySafely
import com.celzero.bravedns.util.safeActiveNetwork
import com.celzero.bravedns.util.safeGetLinkProperties
import com.celzero.bravedns.util.safeGetNetworkCapabilities
import com.celzero.bravedns.util.Utilities.isAtleastO
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.bravedns.util.Utilities.isAtleastS
import com.celzero.bravedns.util.Utilities.isAtleastU
import com.celzero.bravedns.util.Utilities.isNetworkSame
import com.celzero.bravedns.util.Utilities.isPlayStoreFlavour
import com.celzero.bravedns.util.Utilities.showToastUiCentered
import com.celzero.bravedns.wireguard.Config
import com.celzero.bravedns.wireguard.WgHopManager
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.Client
import com.celzero.firestack.backend.DNSOpts
import com.celzero.firestack.backend.DNSSummary
import com.celzero.firestack.backend.DNSTransport
import com.celzero.firestack.backend.DomainOpts
import com.celzero.firestack.backend.NetStat
import com.celzero.firestack.backend.Proxy
import com.celzero.firestack.backend.RDNS
import com.celzero.firestack.backend.RouterStats
import com.celzero.firestack.backend.RpnEntitlement
import com.celzero.firestack.backend.RpnServers
import com.celzero.firestack.backend.ServerSummary
import com.celzero.firestack.backend.Tab
import com.celzero.firestack.intra.Bridge
import com.celzero.firestack.intra.Controller
import com.celzero.firestack.intra.FlowSummary
import com.celzero.firestack.intra.Mark
import com.celzero.firestack.intra.PreMark
import com.google.common.collect.Sets
import inet.ipaddr.HostName
import inet.ipaddr.IPAddressString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.android.ext.android.inject
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.min
import kotlin.random.Random

class BraveVPNService : VpnService(), ConnectionMonitor.NetworkListener, NetworkLifecycleObserver.Listener, Bridge, OnSharedPreferenceChangeListener {

    private val vpnScope = MainScope()

    // used mostly for service to adapter creation and updates
    private val serializer: ExecutorCoroutineDispatcher = Daemons.make("vpnser")

    private val connectionMonitor: ConnectionMonitor = ConnectionMonitor(this, this, serializer, vpnScope)

    // Lightweight observer for raw network lifecycle events (added, lost, capabilities
    // and link-property changes), tracked independently from ConnectionMonitor which
    // performs the heavier connectivity/VPN orchestration.
    private val networkLifecycleObserver: NetworkLifecycleObserver =
        NetworkLifecycleObserver(this, this)
    private val connTrackRepository by inject<ConnectionTrackerRepository>()
    private val eventLogger by inject<EventLogger>()
    private val appScope by inject<CoroutineScope>()

    private val userPresentReceiver: UserPresentReceiver = UserPresentReceiver()

    // multiple coroutines call both signalStopService and makeOrUpdateVpnAdapter and so
    // set and unset this variable on the serializer thread
    @Volatile
    private var vpnAdapter: GoVpnAdapter? = null
    // tracks the single active startup coroutine across RefreshDatabase + restartVpn/updateTun
    private val activeStartJob = AtomicReference<Job?>(null)
    private val startGeneration = AtomicLong(0L)
    private val observersRegistered = AtomicBoolean(false)
    private val lastDiagsRestartMs = AtomicLong(-1L)
    @Volatile
    private var latestStartId: Int = -1
    private val vpnStopRequested = AtomicBoolean(false)
    private val initializedCoFactories: MutableSet<CoFactory<*>> = ConcurrentHashMap.newKeySet()

    private fun <T> lazyCoFactory(tag: String, defaultProvider: () -> T): Lazy<CoFactory<T>> = lazy {
        Daemons.ioDispatcher(tag, defaultProvider(), vpnScope).also { initializedCoFactories.add(it) }
    }

    private val dnsQueryDispatcher by lazyCoFactory("onquery") { DNSOpts() }
    private val flowDispatcher by lazyCoFactory("flow") { Mark() }
    private val inflowDispatcher by lazyCoFactory("inflow") { Mark() }
    private val preflowDispatcher by lazyCoFactory("preflow") { PreMark() }
    private val bind4Dispatcher by lazyCoFactory("bind4") { Unit }
    private val bind6Dispatcher by lazyCoFactory("bind6") { Unit }
    private val protectDispatcher by lazyCoFactory("protect") { Unit }
    private val proxyAddedDispatcher by lazyCoFactory("pxycallback") { Unit }
    private val upstreamQueryDispatcher by lazyCoFactory("upstreamQ") { DNSOpts() }

    private val wgProxyPingController by lazy { WgProxyPingController(vpnScope) }

    // TODO: remove volatile
    @Volatile
    private var builderStats: String = ""
    @Volatile
    private var tunUnderlyingNetworks: String? = null
    @Volatile
    private var prevDns: Set<InetAddress> = emptySet()
    @Volatile
    private var lastEstablishVpnError: String? = null
    @Volatile
    private var lastAdapterError: String? = null
    @Volatile
    private var lastAdapterAction: String = "unknown"
    private val testFd: AtomicInteger = AtomicInteger(-1)

    companion object {
        private const val TAG = "VpnService;"
        const val SERVICE_ID = 1 // Only has to be unique within this app.
        const val MEMORY_NOTIFICATION_ID = 29001
        const val NW_ENGINE_NOTIFICATION_ID = 29002
        const val IP_MISMATCH_NOTIFICATION_ID = 29003
        const val REMOTE_SERVICE_NOTIFICATION_ID = 29004
        const val REMOTE_SERVICE_ERROR_NOTIFICATION_ID = 29005
        const val PROXY_FAILURE_NOTIFICATION_ID = 29006
        const val BOOTSTRAP_DNS_UNREACHABLE_NOTIFICATION_ID = 29007

        internal const val MAIN_CHANNEL_ID = "vpn"
        private const val WARNING_CHANNEL_ID = "warning"
        internal const val EXTRA_AUTO_START_GENERATION = "extra_auto_start_generation"
        internal const val EXTRA_SERVICE_START_EXPECTED_GEN = "extra_service_start_expected_gen"

        // notification request codes
        private const val NOTIF_ACTION_MODE_RESUME = 98
        private const val NOTIF_ACTION_MODE_PAUSE = 99
        internal const val NOTIF_ACTION_MODE_STOP = 100
        private const val NOTIF_ACTION_MODE_DNS_ONLY = 101
        private const val NOTIF_ACTION_MODE_DNS_FIREWALL = 102
        private const val NOTIF_ACTION_MODE_IP_MISMATCH = 103 // opens TunnelSettingsActivity on tap

        private const val NOTIF_ID_ACCESSIBILITY_FAILURE = 104
        private const val NOTIF_ACTION_REMOTE_SERVICE_OPEN = 105
        private const val NOTIF_ACTION_REMOTE_SERVICE_STOP = 106
        private const val NOTIF_ACTION_MODE_BOOTSTRAP_DNS = 107

        internal data class ProxyNetworkState(
            val isMobileActive: Boolean,
            val isWifiActive: Boolean,
            val ssid: String,
            val hasActiveNetwork: Boolean = isMobileActive || isWifiActive
        )

        private fun stateFromPrimaries(
            primaries: List<ConnectionMonitor.NetworkProperties>,
            fallbackWifiSsid: String? = null
        ): ProxyNetworkState {
            val isMobile =
                primaries.any {
                    it.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                }
            val wifiPrimary =
                primaries.firstOrNull {
                    it.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                }
            val isWifi = wifiPrimary != null
            val ssid = if (isWifi) (wifiPrimary.ssid ?: fallbackWifiSsid).orEmpty() else ""
            return ProxyNetworkState(
                isMobileActive = isMobile,
                isWifiActive = isWifi,
                ssid = ssid,
                hasActiveNetwork = primaries.isNotEmpty()
            )
        }

        internal fun resolveProxyNetworkState(
            networks: ConnectionMonitor.UnderlyingNetworks?,
            activeNetwork: Network?,
            activeCapabilities: NetworkCapabilities?,
            observedNetworks: Collection<ConnectionMonitor.NetworkProperties>,
            useMultipleNetworks: Boolean,
            recentlyLostHandles: Set<Long> = emptySet(),
            preferObserverFallback: Boolean = false
        ): ProxyNetworkState {
            val effectiveActiveNet =
                activeNetwork?.takeIf {
                    activeCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true &&
                        it.networkHandle !in recentlyLostHandles
                }
            if (networks != null && networks.ipv4Net.isEmpty() && networks.ipv6Net.isEmpty() && !preferObserverFallback) {
                return ProxyNetworkState(isMobileActive = false, isWifiActive = false, ssid = "", hasActiveNetwork = false)
            }
            fun refreshSsid(prop: ConnectionMonitor.NetworkProperties): ConnectionMonitor.NetworkProperties {
                val updated = observedNetworks.firstOrNull { isNetworkSame(it.network, prop.network) }
                return if (updated?.ssid != null && updated.ssid != prop.ssid) {
                    prop.copy(ssid = updated.ssid)
                } else {
                    prop
                }
            }
            val multiNet = networks?.let { !it.useActive } ?: useMultipleNetworks
            if (!multiNet) {
                if (effectiveActiveNet != null) {
                    val observedMatch =
                        observedNetworks.firstOrNull { isNetworkSame(it.network, effectiveActiveNet) }
                    val underlyingMatch =
                        networks?.let { nets ->
                            (nets.ipv4Net + nets.ipv6Net).firstOrNull {
                                isNetworkSame(it.network, effectiveActiveNet)
                            }
                        }
                    if (observedMatch != null) {
                        val fallbackSsid =
                            if (underlyingMatch != null) (underlyingMatch.ssid ?: networks.activeSsid) else null
                        return stateFromPrimaries(listOf(observedMatch), fallbackSsid)
                    }
                    if (underlyingMatch != null) {
                        return stateFromPrimaries(listOf(underlyingMatch), networks.activeSsid)
                    }
                    if (activeCapabilities != null) {
                        val isMobile =
                            activeCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                        val isWifi = activeCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        return ProxyNetworkState(
                            isMobileActive = isMobile,
                            isWifiActive = isWifi,
                            ssid = "",
                            hasActiveNetwork = true
                        )
                    }
                }
                val primary =
                    networks?.ipv4Net?.firstOrNull { it.network.networkHandle !in recentlyLostHandles }
                        ?: networks?.ipv6Net?.firstOrNull { it.network.networkHandle !in recentlyLostHandles }
                if (primary != null) {
                    val observedNonMetered =
                        if (
                            preferObserverFallback &&
                                !primary.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                        ) {
                            observedNetworks.firstOrNull {
                                !isNetworkSame(it.network, primary.network) &&
                                    it.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                            }
                        } else {
                            null
                        }
                    if (observedNonMetered != null) {
                        return stateFromPrimaries(listOf(observedNonMetered))
                    }
                    return stateFromPrimaries(listOf(refreshSsid(primary)), networks?.activeSsid)
                }
                val firstObserved = observedNetworks.firstOrNull()
                return if (firstObserved != null) {
                    stateFromPrimaries(listOf(firstObserved))
                } else {
                    ProxyNetworkState(isMobileActive = false, isWifiActive = false, ssid = "", hasActiveNetwork = false)
                }
            }

            // multiNet == true (Option A: per-family primaries)
            if (networks != null) {
                val hasUntrackedObserved =
                    preferObserverFallback &&
                        observedNetworks.any { obs ->
                            networks.ipv4Net.none { isNetworkSame(it.network, obs.network) } &&
                                networks.ipv6Net.none { isNetworkSame(it.network, obs.network) }
                        }
                if (!hasUntrackedObserved) {
                    val v4Primary = networks.ipv4Net.firstOrNull { it.network.networkHandle !in recentlyLostHandles }
                    val v6Primary = networks.ipv6Net.firstOrNull { it.network.networkHandle !in recentlyLostHandles }
                    val primaries = listOfNotNull(v4Primary, v6Primary).map(::refreshSsid)
                    if (primaries.isNotEmpty()) {
                        return stateFromPrimaries(primaries, networks.activeSsid)
                    }
                }
            }
            if (observedNetworks.isNotEmpty()) {
                val preferred =
                    observedNetworks.firstOrNull {
                        it.capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    } ?: observedNetworks.first()
                return stateFromPrimaries(listOf(preferred))
            }
            if (effectiveActiveNet != null && activeCapabilities != null) {
                val isMobile =
                    activeCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                val isWifi = activeCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                return ProxyNetworkState(isMobileActive = isMobile, isWifiActive = isWifi, ssid = "", hasActiveNetwork = true)
            }
            return ProxyNetworkState(isMobileActive = false, isWifiActive = false, ssid = "", hasActiveNetwork = false)
        }

        internal fun resolveWifiLinkPrefixes(
            networks: ConnectionMonitor.UnderlyingNetworks?,
            activeNetwork: Network?,
            isActiveVpn: Boolean,
            fallbackLinkProps: (Network) -> LinkProperties? = { null },
        ): List<Pair<InetAddress, Int>> {
            if (networks == null) return emptyList()
            val allProps = (networks.ipv4Net + networks.ipv6Net).distinctBy { it.network.networkHandle }
            if (allProps.isEmpty()) return emptyList()

            val scopedProps = if (networks.useActive) {
                val targetNet = if (activeNetwork != null && !isActiveVpn) {
                    activeNetwork
                } else {
                    if (networks.isActiveNetworkCellular) return emptyList()
                    val nonCellularCandidates =
                        listOfNotNull(networks.ipv4Net.firstOrNull(), networks.ipv6Net.firstOrNull())
                            .filter { prop ->
                                prop.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                                    prop.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                            }
                    nonCellularCandidates.firstOrNull()?.network ?: allProps.first().network
                }
                allProps.filter { isNetworkSame(it.network, targetNet) }
            } else {
                allProps
            }

            return scopedProps
                .filter {
                    it.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        it.capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                }
                .flatMap { prop ->
                    val lp = prop.linkProperties ?: fallbackLinkProps(prop.network)
                    lp?.linkAddresses.orEmpty().map { it.address to it.prefixLength }
                }
        }

        internal fun resolveWifiIp(
            networks: ConnectionMonitor.UnderlyingNetworks?,
            activeNetwork: Network?,
            isActiveVpn: Boolean,
            fallbackLinkProps: (Network) -> LinkProperties? = { null },
        ): String? {
            val addresses = resolveWifiLinkPrefixes(networks, activeNetwork, isActiveVpn, fallbackLinkProps)
                .map { it.first }
            if (addresses.isEmpty()) return null

            addresses.firstOrNull { addr ->
                addr is Inet4Address && addr.isSiteLocalAddress
            }?.hostAddress?.let { return it }

            addresses.firstOrNull { addr ->
                addr is Inet4Address &&
                    !addr.isLoopbackAddress &&
                    !addr.isLinkLocalAddress &&
                    !addr.isMulticastAddress &&
                    !addr.isAnyLocalAddress
            }?.hostAddress?.let { return it }

            addresses.firstOrNull { addr ->
                addr is Inet6Address &&
                    !addr.isLoopbackAddress &&
                    !addr.isLinkLocalAddress &&
                    !addr.isMulticastAddress &&
                    !addr.isAnyLocalAddress &&
                    ((addr.address[0].toInt() and 0xfe) == 0xfc)
            }?.hostAddress?.substringBefore('%')?.let { return it }

            return addresses.firstOrNull { addr ->
                addr is Inet6Address &&
                    !addr.isLoopbackAddress &&
                    !addr.isLinkLocalAddress &&
                    !addr.isMulticastAddress &&
                    !addr.isAnyLocalAddress
            }?.hostAddress?.substringBefore('%')
        }

        // IPv4 VPN constants
        // changing the below ip should require a changes in ConnectionTracer, RethinkLogAdapter
        private const val IPV4_TEMPLATE: String = "10.111.222.%d"
        private const val IPV4_PREFIX_LENGTH: Int = 24

        // IPv6 vpn constants
        // Randomly generated unique local IPv6 unicast subnet prefix, as defined by RFC 4193
        // changing the below ip should require a changes in ConnectionTracer, RethinkLogAdapter
        private const val IPV6_TEMPLATE: String = "fd66:f83a:c650::%d"
        private const val IPV6_PREFIX_LENGTH: Int = 120

        const val VPN_INTERFACE_MTU: Int = 1500
        // TODO: should be different for IPv4 and IPv6, but for now it is same
        // IPv4: 576, IPv6: 1280
        const val MIN_MTU: Int = 1280
        private const val MAX_MTU: Int = 10000

        // route v4 in v6 only networks?
        const val ROUTE4IN6 = true

        // subscription check interval in milliseconds 1 hour
        // TODO: increase it to 6 hours?
        private const val PLUS_CHECK_INTERVAL = 6 * 60 * 60 * 1000L

        private const val DATA_STALL_THRESHOLD_MS = 30 * 1000L // 30 seconds
        internal const val DIAGS_RESTART_COOLDOWN_MS = 10 * 1000L // 10 seconds
        internal const val BLOCKED_NOTIF_MIN_INTERVAL_MS = 60 * 1000L

        // vpnRoutes are only used for diagnostics, the current implementation will taken
        // into account the vpn routes are handled properly, case: do not route private ips
        private const val RECONCILE_WITH_VPN_ROUTES = false

        internal const val VPN_RESTART_DEBOUNCE_MS = 3000L
        internal const val VPN_RESTART_MAX_WAIT_MS = 9000L
        // Matches Firestack's waitForEndpoint uptimeThreshold (3s) so rapid restarts do not
        // exhaust maxchecks and trigger an autonomous native disconnect.
        internal const val VPN_RESTART_MIN_INTERVAL_MS = 3000L

        internal suspend fun collectCoalescedRestarts(
            channel: Channel<RestartRequest>,
            initialLastRestartMs: Long,
            debounceMs: Long = VPN_RESTART_DEBOUNCE_MS,
            maxWaitMs: Long = VPN_RESTART_MAX_WAIT_MS,
            minIntervalMs: Long = VPN_RESTART_MIN_INTERVAL_MS,
            clockMs: () -> Long = ::elapsedRealtime,
            onRestart: suspend (String) -> Unit
        ) {
            var lastRestartCompletedAt = initialLastRestartMs
            while (true) {
                var pending = channel.receiveCatching().getOrNull() ?: return
                val firstQueuedAt = clockMs()
                while (true) {
                    val remainingMaxWait = (firstQueuedAt + maxWaitMs) - clockMs()
                    if (remainingMaxWait <= 0L) break
                    val waitMs = minOf(debounceMs, remainingMaxWait)
                    val newer = withTimeoutOrNull(waitMs) { channel.receiveCatching().getOrNull() }
                    if (newer == null) {
                        if (channel.isClosedForReceive) return
                        break
                    }
                    pending = newer
                }
                val sinceLast = clockMs() - lastRestartCompletedAt
                if (sinceLast < minIntervalMs) {
                    delay(minIntervalMs - sinceLast)
                    if (channel.isClosedForReceive) return
                    channel.tryReceive().getOrNull()?.let { pending = it }
                }
                onRestart(pending.reason)
                lastRestartCompletedAt = clockMs()
            }
        }

        internal fun formatVpnDestroyedEvent(
            reason: String,
            userInitiated: Boolean,
            hadTunnel: Boolean,
            vpnEnabled: Boolean
        ): Pair<String, String> {
            val headerCode = reason.substringBefore(':').trim().ifEmpty { "unknown" }
            val baseCode = headerCode.substringBefore('(').trim().ifEmpty { "unknown" }
            val message = "vpn service destroyed ($headerCode)"
            val possibleCause = possibleCauseForStopReason(baseCode, userInitiated)
            val details =
                "reason: $reason\n" +
                    "possibleCause: $possibleCause\n" +
                    "state: userInitiated=$userInitiated, hadTunnel=$hadTunnel, vpnEnabled=$vpnEnabled"
            return message to details
        }

        internal fun possibleCauseForStopReason(code: String, userInitiated: Boolean): String {
            return when (code) {
                "startFg1" ->
                    "Android 14+ foreground service promotion failed for both SYSTEM_EXEMPTED and CONNECTED_DEVICE types (background FGS start restriction, invalid/missing type, or SecurityException)"
                "startFg2" ->
                    "Foreground service promotion failed on API < 34 (background FGS start restriction on Android 12-13 or notification/service error)"
                "nwRegFail" ->
                    "ConnectivityManager.registerNetworkCallback failed (SecurityException, system callback limit exceeded, or binder error)"
                "outOfSync" ->
                    "updateTun ran while persistentState.vpnEnabled was false (state race or preference reset while service remained alive)"
                "noTunnel" ->
                    "updateTun failed because GoVpnAdapter was null or Firestack tunnel was disconnected"
                "outOfSyncRestart" ->
                    "restartVpn ran while persistentState.vpnEnabled was false (state race or preference reset during restart)"
                "noTunRestart1" ->
                    "VpnService.Builder.establish() returned null or threw (VPN consent revoked/not prepared, invalid builder config, or OS TUN allocation failure)"
                "noTunRestart2" ->
                    "Firestack GoVpnAdapter creation, FD handoff, updateLinkAndRoutes, or restartTunnel failed"
                "restartVpnError" ->
                    "Unhandled exception during restartVpn (e.g. unlink, MTU, adapter cleanup, or post-restart hook)"
                "goNotif" ->
                    "Firestack/Go network engine emitted a USER-level fatal notification"
                "revoked" ->
                    "System invoked onRevoke (another VPN started/auto-started, VPN disabled in Android Settings, or MDM/Work profile policy revoked consent)"
                "tasker_stop", "automation" ->
                    "External automation app sent VPN_STOP broadcast"
                "auto-start-permission-missing" ->
                    "API 37+ ACCESS_LOCAL_NETWORK permission missing during auto-start check on app resume"
                "local-network-permission-denied" ->
                    "API 37+ ACCESS_LOCAL_NETWORK permission denied or auto-denied"
                "home" ->
                    "Stopped from home screen UI (or VPN prepare activity returned unexpected result)"
                "tv-home" ->
                    "Stopped from TV home screen UI"
                "tile" ->
                    "Stopped from Quick Settings tile"
                "notif" ->
                    "Stopped from VPN notification action"
                "bkup" ->
                    "Stopped for backup or restore operation"
                else ->
                    if (userInitiated) "User-initiated stop ($code)" else "Non-user-initiated stop ($code)"
            }
        }
    }

    internal data class RestartRequest(val reason: String, val requestedAtMs: Long)

    private val isLockDownPrevious = AtomicBoolean(false)

    private lateinit var connTracer: ConnectionTracer

    private val rand: Random = Random

    private val appConfig by inject<AppConfig>()
    private val orbotHelper by inject<OrbotHelper>()
    private val persistentState by inject<PersistentState>()
    private val rdb by inject<RefreshDatabase>()
    private val netLogTracker by inject<NetLogTracker>()
    private val logActivityAggregator by inject<LogActivityAggregator>()
    private val trafficStatsAggregator by inject<TrafficStatsAggregator>()

    @Volatile
    private var isAccessibilityServiceFunctional: Boolean = false

    // Tracks whether the IP protocol-mismatch notification is currently on screen, so the
    // warning is posted exactly once per mismatch condition and removed once it clears.
    private val ipMismatchNotifShown = AtomicBoolean(false)
    private val bootstrapDnsHealthMonitor = BootstrapDnsHealthMonitor()
    @Volatile
    private var bootstrapProbeJob: Job? = null

    @Volatile
    var accessibilityHearbeatTimestamp: Long = INIT_TIME_MS
    private val settingUpOrbot: AtomicBoolean = AtomicBoolean(false)

    private lateinit var notificationManager: NotificationManager
    private lateinit var activityManager: ActivityManager
    private lateinit var accessibilityManager: AccessibilityManager
    private lateinit var cm: ConnectivityManager
    private var keyguardManager: KeyguardManager? = null
    private var powerManager: PowerManager? = null

    private val vpnConnectedAtMs: Long = System.currentTimeMillis()
    @Volatile
    private var isUserPresent: Boolean = true
    private val isForegroundPromoted = AtomicBoolean(false)
    private val notifTrafficRefreshPending = AtomicBoolean(false)
    @Volatile
    private var lastRenderedTrafficNotifKey: String? = null
    private var trafficNotifJob: Job? = null
    private var activityNotifJob: Job? = null
    private val lastActivityNotifUpdateMs = AtomicLong(0L)

    private lateinit var appInfoObserver: Observer<Collection<AppInfo>>
    private lateinit var orbotStartStatusObserver: Observer<Boolean>
    private lateinit var dnscryptRelayObserver: Observer<PersistentState.DnsCryptRelayDetails>
    private lateinit var blockedConnsObserver: Observer<Int>

    // used to handle app observer to exclude apps from the tunnel
    private val excludeAppsMutex = Mutex()

    // serializes custom socks5 on/off handling, see handleCustomSocks5Change
    private val socks5Mutex = Mutex()
    // serializes custom http on/off handling, see handleCustomHttpChange
    private val httpMutex = Mutex()
    // serializes orbot on/off handling, see handleOrbotChange
    private val orbotMutex = Mutex()
    @Volatile private var lastExcludedS5Forwarder: String? = null
    @Volatile private var lastExcludedHttpForwarder: String? = null
    @Volatile private var lastExcludedOrbotForwarder: String? = null
    @Volatile private var lastHandledOrbotState: Pair<Boolean, String>? = null
    // serializes remote service start, stop, and network reconciliation
    private val remoteServiceMutex = Mutex()
    // Serializes proxy pause/resume transitions across ConnectionMonitor, disconnect, and
    // NetworkLifecycleObserver paths. Lock order: always acquire proxyPauseResumeMutex on
    // Dispatchers.IO *before* entering withContext(serializer); never acquire it on serializer.
    private val proxyPauseResumeMutex = Mutex()
    private val observerProxySyncPending = AtomicBoolean(false)

    private val activeRemoteServices =
        ConcurrentHashMap<GoVpnAdapter.RemoteServiceKey, GoVpnAdapter.RemoteServiceInfo>()
    private val remoteSvcNotifGen = AtomicLong(0L)
    private val remoteSvcErrorNotifGen = AtomicLong(0L)
    @Volatile
    private var activeRemoteServiceIp: String? = null

    private var excludedApps: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // post underlying networks as live data
    @Volatile
    var underlyingNetworks: ConnectionMonitor.UnderlyingNetworks? = null

    // Networks currently tracked from NetworkLifecycleObserver events (WiFi + Cellular),
    // maintained in priority order (active first, then non-metered, then metered) by
    // rearrangeObservedNetworks(). Mutated only on the serializer; @Volatile so the
    // reassignment in onDestroy() is visible across threads.
    @Volatile
    private var observedNetworks: LinkedHashSet<ConnectionMonitor.NetworkProperties> = linkedSetOf()
    @Volatile
    private var recentlyLostObservedHandles: LinkedHashSet<Long> = linkedSetOf()
    // Lock-free immutable snapshots published on the serializer for hot-path readers
    // (onQuery, getUnderlyingSsid, TunFlowManager.determineProxyDetails).
    @Volatile
    private var observedNetworksSnapshot: List<ConnectionMonitor.NetworkProperties> = emptyList()
    @Volatile
    private var recentlyLostHandlesSnapshot: Set<Long> = emptySet()

    private fun publishObservedStateSnapshots() {
        observedNetworksSnapshot = observedNetworks.toList()
        recentlyLostHandlesSnapshot = recentlyLostObservedHandles.toSet()
    }
    // Mutated only on the serializer.
    private var lastObserverEventType: NetworkLifecycleObserver.EventType =
        NetworkLifecycleObserver.EventType.NETWORK_LOST
    // Monotonic epoch incremented on the serializer when connectivity returns/updates so stale
    // disconnect pause tasks do not undo a newer connection or observer resume.
    private var proxyConnectEpoch: Long = 0L

    private data class ObserverProxySnapshot(
        val state: ProxyNetworkState,
        val adapter: GoVpnAdapter?,
        val observedCount: Int,
        val eventType: NetworkLifecycleObserver.EventType
    )

    @Volatile
    var overlayNetworks: OverlayNetworks = OverlayNetworks()

    // last logged overlay-vs-underlay mismatch state per family; true = mismatch active.
    // mutated only on the serializer (see onNetworkChange)
    private var overlayMismatch4 = false
    private var overlayMismatch6 = false

    // avoids running multiple proxy checks at the same time.
    private val overlayRefreshInProgress = AtomicBoolean(false)
    // set when a refresh is requested while a check is already in flight
    private val overlayRefreshPending = AtomicBoolean(false)

    private var accessibilityListener: AccessibilityManager.AccessibilityStateChangeListener? = null

    // live-data to store the region received from onResponse
    val regionLiveData: MutableLiveData<String> = MutableLiveData()

    data class OverlayNetworks(
        val has4: Boolean = false,
        val has6: Boolean = false,
        val failOpen: Boolean = true,
        val mtu: Int = Int.MAX_VALUE
    )

    data class Networks(
        val underlyingNws: ConnectionMonitor.UnderlyingNetworks?,
        val overlayNws: OverlayNetworks
    )

    enum class State {
        NEW,
        WORKING,
        PAUSED
    }

    private fun logd(msg: String) {
        Logger.d(LOG_TAG_VPN, "$TAG $msg")
    }

    override fun bind4(who: String, addrPort: String, fid: Long) = go2kt(bind4Dispatcher) {
        var v4Net = underlyingNetworks?.ipv4Net
        val isAuto = InternetProtocol.isAuto(persistentState.internetProtocolType)
        if (ROUTE4IN6 && isAuto && v4Net.isNullOrEmpty()) {
            v4Net = underlyingNetworks?.ipv6Net
        }

        bindAny(who, addrPort, fid, v4Net ?: emptyList())
        Logger.vv(LOG_TAG_VPN, "bind4: who: $who, addrPort: $addrPort, fid: $fid")
    }

    override fun bind6(who: String, addrPort: String, fid: Long) = go2kt(bind6Dispatcher) {
        bindAny(who, addrPort, fid, underlyingNetworks?.ipv6Net ?: emptyList())
        Logger.vv(LOG_TAG_VPN, "bind6: who: $who, addrPort: $addrPort, fid: $fid")
    }

    private suspend fun bindAny(
        who: String,
        addrPort: String,
        fid: Long,
        nws: List<ConnectionMonitor.NetworkProperties>
    ) {
        val rinr = persistentState.routeRethinkInRethink
        val curnet = underlyingNetworks
        val isBase = who == Backend.Base
        val proxying = ProxyManager.isAnyUserSetProxy(who)
        val doNotProtect = isBase

        logd("bind: who: $who, addr: $addrPort, fd: $fid, rinr? $rinr, base? $isBase, proxying? $proxying")
        if (doNotProtect && rinr) {
            // do not proceed if rethink within rethink is enabled and proxyId(who) is base
            Logger.vv(LOG_TAG_VPN, "bind: rinr, within rethink, who: $who, fd: $fid, addr: $addrPort")
            return
        }

        this.protect(fid.toInt())

        if (nws.isEmpty()) {
            Logger.w(LOG_TAG_VPN, "no network to bind, who: $who, fd: $fid, addr: $addrPort")
            return
        }

        var pfd: ParcelFileDescriptor? = null
        try {
            // split the addrPort to get the IP address and convert it to InetAddress
            val dest = IpRulesManager.splitHostPort(addrPort)
            val destIp = IPAddressString(dest.first).address
            val destPort = dest.second.toIntOrNull()
            val destAddr = destIp.toInetAddress()

            // in case of zero, bind only for wg connections, wireguard tries to bind to
            // network with zero addresses
            // TODO: in case of wg, bind to the network depending on the call from go, wg ips
            // will always be zero.
            /*if (
                (destIp.isZero && who.startsWith(ID_WG_BASE)) ||
                destIp.isZero ||
                destIp.isLoopback
            ) {
                logd("bind: zero ip: $destIp, who: $who, addr: $addrPort")
                return
            }*/

            pfd = ParcelFileDescriptor.adoptFd(fid.toInt())

            // check if the destination port is DNS port, if so bind to the network where the dns
            // belongs to, else bind to the available network
            val net = if (KnownPorts.isDns(destPort)) curnet?.dnsServers?.get(destAddr) else null
            if (net != null) {
                val ok = bindToNw(net, pfd, fid, addrPort)
                if (!ok) {
                    Logger.e(LOG_TAG_VPN, "bind failed, who: $who, addr: $addrPort, fd: $fid, handle: ${net.networkHandle}, netid:${netid(net.networkHandle)}")
                } else {
                    logd("bind: dns, who: $who, addr: $addrPort, fd: $fid, handle: ${net.networkHandle}, netid:${netid(net.networkHandle)}, ok: true")
                }
                return
            }

            // who is not used, but kept for future use
            // binding to the underlying network is not working.
            // no need to bind if use active network is true
            if (curnet?.useActive == true) {
                logd("bind: use active network is true, who: $who, addr: $addrPort, fd: $fid")
                return
            }

            nws.forEach {
                val ok = bindToNw(it.network, pfd, fid, addrPort)
                Logger.vv(LOG_TAG_VPN, "bindAny: bindToNw handle: ${it.network.networkHandle}")
                if (ok) {
                    logd("bind: nw, who: $who, addr: $addrPort, fd: $fid, handle: ${it.network.networkHandle}, netid:${netid(it.network.networkHandle)}")
                    return
                }
            }
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "err bind: who: $who, addr: $addrPort, fd: $fid, ${e.message}, $e")
        } finally {
            pfd?.detachFd()
        }
        Logger.e(LOG_TAG_VPN, "bind failed: who: $who, addr: $addrPort, fd: $fid")
    }

    private fun netid(nwHandle: Long): Long {
        // ref: cs.android.com/android/platform/superproject/main/+/main:packages/modules/Connectivity/framework/src/android/net/Network.java;drc=0209c366627e98d6311629a0592c6e22be7d13e0;l=491
        val res = nwHandle shr (32)
        Logger.vv(LOG_TAG_VPN, "netid: nwHandle: $nwHandle, result: $res")
        return res
    }

    fun bindToNwForConnectivityChecks(nw: Network, fid: Long): Boolean {
        var pfd: ParcelFileDescriptor? = null
        try {
            pfd = ParcelFileDescriptor.adoptFd(fid.toInt())
            return bindToNw(nw, pfd, fid, "conn-checks")
        } catch (e: Exception) {
            Logger.i(LOG_TAG_VPN, "err bindToNwForConnectivityChecks, ${e.message}")
        } finally {
            pfd?.detachFd()
        }
        return false
    }

    fun protectFdForConnectivityChecks(fd: Long) {
        val ok = this.protect(fd.toInt())
        Logger.v(LOG_TAG_CONNECTION, "fd($fd) protected for connectivity checks? $ok")
    }

    suspend fun getPlusResolvers(): List<String> {
        return vpnAdapter?.getPlusResolvers() ?: emptyList()
    }

    suspend fun getPlusTransportById(transportId: String): DNSTransport? {
        return vpnAdapter?.getPlusTransportById(transportId)
    }

    fun getRemoteServiceLanIp(): String? {
        if (!::cm.isInitialized) return null
        val active = cm.safeActiveNetwork()
        val isActiveVpn = active != null &&
            cm.safeGetNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        // Temporary debug bypass for proxy testing without Wi-Fi.
        val wifiIp = resolveWifiIp(
            networks = underlyingNetworks,
            activeNetwork = active,
            isActiveVpn = isActiveVpn,
            fallbackLinkProps = { net -> cm.safeGetLinkProperties(net) }
        )
        val prefixes = resolveWifiLinkPrefixes(
            networks = underlyingNetworks,
            activeNetwork = active,
            isActiveVpn = isActiveVpn,
            fallbackLinkProps = { net -> cm.safeGetLinkProperties(net) }
        )
        RemoteServiceFlowManager.setActiveLanPrefixes(prefixes)
        return wifiIp ?: if (DEBUG) "127.0.0.1" else null
    }

    suspend fun startRemoteService(
        type: GoVpnAdapter.RemoteServiceType,
        config: RemoteServiceConfig,
        serverKey: String = RpnProxyManager.AUTO_SERVER_ID
    ): RemoteServiceStartResult = withContext(NonCancellable) { remoteServiceMutex.withLock {
        val normKey = RemoteServiceConfig.normalizeServerKey(serverKey)
        val adapter = vpnAdapter
        if (adapter == null || !adapter.hasTunnel()) {
            return@withLock RemoteServiceStartResult.NoTunnel
        }
        if (!RpnProxyManager.isRpnActive()) {
            return@withLock RemoteServiceStartResult.RpnInactive
        }
        val lanIp = getRemoteServiceLanIp()
        if (lanIp.isNullOrEmpty()) {
            return@withLock RemoteServiceStartResult.NoWifi
        }
        if (config.port != RemoteServiceConfig.AUTO_PORT) {
            val runningPorts = activeRemoteServices
                .mapValues { (_, info) -> info.port.toIntOrNull() ?: RemoteServiceConfig.AUTO_PORT }
                .filterValues { it != RemoteServiceConfig.AUTO_PORT }
            val conflict = RemoteServiceConfig.findPortConflict(
                targetServerKey = normKey,
                targetType = type,
                port = config.port,
                configuredPorts = emptyMap(),
                runningPorts = runningPorts
            )
            if (conflict != null) {
                Logger.w(
                    LOG_TAG_VPN,
                    "$TAG remote service($normKey/${type.name}) port ${config.port} conflicts with ${conflict.serverKey}/${conflict.type.name}"
                )
                return@withLock RemoteServiceStartResult.Failed
            }
        }
        if (normKey != RemoteServiceConfig.AUTO_KEY) {
            val childProxy = adapter.getWinByKey(normKey)
                ?: if (!normKey.startsWith(Backend.RpnWin)) {
                    adapter.getWinByKey(Backend.RpnWin + normKey)
                } else {
                    null
                }
            if (childProxy == null) {
                return@withLock RemoteServiceStartResult.ServerUnavailable
            }
        }
        var info = adapter.startRemoteService(type, config, normKey, lanIp)
            ?: return@withLock RemoteServiceStartResult.Failed
        if (vpnAdapter !== adapter || !adapter.hasTunnel()) {
            Logger.w(LOG_TAG_VPN, "$TAG tunnel disconnected during remote service start($normKey/${type.name}), discarding")
            adapter.stopRemoteService(type, normKey)
            return@withLock RemoteServiceStartResult.NoTunnel
        }
        val verifiedIp = getRemoteServiceLanIp()
        if (verifiedIp.isNullOrEmpty()) {
            adapter.stopAllRemoteServices()
            clearActiveRemoteServiceState()
            cancelRemoteServiceRunningNotification()
            showRemoteServiceErrorNotification()
            return@withLock RemoteServiceStartResult.NoWifi
        }
        if (verifiedIp != lanIp) {
            info = adapter.startRemoteService(type, config, normKey, verifiedIp)
                ?: return@withLock RemoteServiceStartResult.Failed
            if (vpnAdapter !== adapter || !adapter.hasTunnel()) {
                Logger.w(LOG_TAG_VPN, "$TAG tunnel disconnected during remote service rebind($normKey/${type.name}), discarding")
                adapter.stopRemoteService(type, normKey)
                return@withLock RemoteServiceStartResult.NoTunnel
            }
        }
        val key = GoVpnAdapter.RemoteServiceKey.of(normKey, type)
        if (vpnAdapter !== adapter || !adapter.hasTunnel()) {
            Logger.w(LOG_TAG_VPN, "$TAG tunnel disconnected before registering remote service($normKey/${type.name}), discarding")
            adapter.stopRemoteService(type, normKey)
            return@withLock RemoteServiceStartResult.NoTunnel
        }
        activeRemoteServices[key] = info
        activeRemoteServiceIp = verifiedIp
        val activeList = snapshotActiveRemoteServices()
        cancelRemoteServiceErrorNotification()
        showRemoteServiceRunningNotification(activeList, verifiedIp)
        RemoteServiceStartResult.Started(info, verifiedIp)
    } }

    suspend fun stopRemoteService(
        type: GoVpnAdapter.RemoteServiceType,
        serverKey: String = RpnProxyManager.AUTO_SERVER_ID
    ) {
        withContext(NonCancellable) {
            remoteServiceMutex.withLock {
                val adapter = vpnAdapter
                val key = GoVpnAdapter.RemoteServiceKey.of(serverKey, type)
                adapter?.stopRemoteService(type, key.serverKey)
                activeRemoteServices.keys
                    .filter { it.type == type && it.serverKey.equals(key.serverKey, ignoreCase = true) }
                    .forEach { activeRemoteServices.remove(it) }
                reconcileAfterStopLocked(adapter)
            }
        }
    }

    suspend fun stopRemoteServicesForServer(serverKey: String) {
        withContext(NonCancellable) {
            remoteServiceMutex.withLock {
                val adapter = vpnAdapter
                val norm = RemoteServiceConfig.normalizeServerKey(serverKey)
                adapter?.stopRemoteServicesForServer(norm)
                activeRemoteServices.keys
                    .filter { it.serverKey.equals(norm, ignoreCase = true) }
                    .forEach { activeRemoteServices.remove(it) }
                reconcileAfterStopLocked(adapter)
            }
        }
    }

    private suspend fun reconcileAfterStopLocked(adapter: GoVpnAdapter?) {
        val remaining = if (adapter != null) collectActiveRemoteServices(adapter) else emptyList()
        if (remaining.isEmpty()) {
            clearActiveRemoteServiceState()
            cancelRemoteServiceRunningNotification()
        } else {
            val ip = getRemoteServiceLanIp()
            if (ip.isNullOrEmpty()) {
                adapter?.stopAllRemoteServices()
                clearActiveRemoteServiceState()
                cancelRemoteServiceRunningNotification()
                showRemoteServiceErrorNotification()
            } else {
                syncActiveRemoteServices(remaining)
                activeRemoteServiceIp = ip
                showRemoteServiceRunningNotification(remaining, ip)
            }
        }
    }

    private fun onRemoteServicesDiscarded(discardedKeys: Set<GoVpnAdapter.RemoteServiceKey>) {
        if (discardedKeys.isEmpty()) return
        io("remoteSvcPrune") {
            remoteServiceMutex.withLock {
                discardedKeys.forEach { activeRemoteServices.remove(it) }
                reconcileAfterStopLocked(vpnAdapter)
            }
        }
    }

    suspend fun stopAllRemoteServices() {
        withContext(NonCancellable) {
            remoteServiceMutex.withLock {
                vpnAdapter?.stopAllRemoteServices()
                clearActiveRemoteServiceState()
                cancelRemoteServiceRunningNotification()
                RemoteServiceFlowManager.markOrphanedActiveClosed()
            }
        }
    }

    suspend fun remoteServiceStatus(
        type: GoVpnAdapter.RemoteServiceType,
        serverKey: String = RpnProxyManager.AUTO_SERVER_ID
    ): Int? {
        return vpnAdapter?.remoteServiceStatus(type, serverKey)
    }

    fun remoteServiceInfo(
        type: GoVpnAdapter.RemoteServiceType,
        serverKey: String = RpnProxyManager.AUTO_SERVER_ID
    ): GoVpnAdapter.RemoteServiceInfo? {
        return vpnAdapter?.remoteServiceInfo(type, serverKey)
    }

    suspend fun getActiveRemoteServices(): Map<GoVpnAdapter.RemoteServiceKey, Pair<Int, GoVpnAdapter.RemoteServiceInfo>> {
        return remoteServiceMutex.withLock {
            val adapter = vpnAdapter ?: return@withLock emptyMap()
            if (!adapter.hasTunnel()) return@withLock emptyMap()
            val result = linkedMapOf<GoVpnAdapter.RemoteServiceKey, Pair<Int, GoVpnAdapter.RemoteServiceInfo>>()
            for (key in candidateRemoteServiceKeys(adapter)) {
                val status = adapter.remoteServiceStatus(key.type, key.serverKey)
                if (status != null && !GoVpnAdapter.isRemoteServiceStopped(status)) {
                    val info = adapter.remoteServiceInfo(key.type, key.serverKey) ?: activeRemoteServices[key]
                    if (info != null) {
                        result[key] = status to info
                    }
                } else {
                    if (status != null) {
                        adapter.stopRemoteService(key.type, key.serverKey)
                    }
                    activeRemoteServices.remove(key)
                }
            }
            result
        }
    }

    internal suspend fun reconcileRemoteServiceWithNetwork() {
        remoteServiceMutex.withLock {
            val adapter = vpnAdapter
            if (adapter == null || !adapter.hasTunnel()) {
                if (activeRemoteServices.isNotEmpty()) {
                    clearActiveRemoteServiceState()
                    cancelRemoteServiceRunningNotification()
                }
                return@withLock
            }
            val currentActive = collectActiveRemoteServices(adapter)
            if (currentActive.isEmpty()) {
                if (activeRemoteServices.isNotEmpty()) {
                    clearActiveRemoteServiceState()
                    cancelRemoteServiceRunningNotification()
                }
                return@withLock
            }
            if (!RpnProxyManager.isRpnActive()) {
                adapter.stopAllRemoteServices()
                clearActiveRemoteServiceState()
                cancelRemoteServiceRunningNotification()
                return@withLock
            }
            val wifiIp = getRemoteServiceLanIp()
            if (wifiIp.isNullOrEmpty()) {
                val names = currentActive.joinToString(",") { "${it.serverKey}:${it.type.name}" }
                Logger.i(LOG_TAG_VPN, "$TAG no active Wi-Fi for remote service($names), stopping")
                adapter.stopAllRemoteServices()
                clearActiveRemoteServiceState()
                cancelRemoteServiceRunningNotification()
                showRemoteServiceErrorNotification()
                return@withLock
            }
            if (wifiIp != activeRemoteServiceIp) {
                val rebound = mutableListOf<GoVpnAdapter.RemoteServiceInfo>()
                for (existingInfo in currentActive) {
                    val key = GoVpnAdapter.RemoteServiceKey.of(existingInfo.serverKey, existingInfo.type)
                    val cfg = persistentState.buildRemoteServiceConfig(key.serverKey, key.type)
                    val newInfo = if (cfg != null) {
                        adapter.startRemoteService(key.type, cfg, key.serverKey, wifiIp)
                    } else {
                        null
                    }
                    if (newInfo != null) {
                        rebound.add(newInfo)
                    } else {
                        Logger.w(
                            LOG_TAG_VPN,
                            "$TAG failed rebinding remote service(${key.serverKey}/${key.type.name}) to $wifiIp, stopping"
                        )
                        adapter.stopRemoteService(key.type, key.serverKey)
                    }
                }
                if (vpnAdapter !== adapter || !adapter.hasTunnel()) {
                    clearRemoteServiceOnTeardown()
                    return@withLock
                }
                val latestIp = getRemoteServiceLanIp()
                if (latestIp.isNullOrEmpty() || rebound.isEmpty()) {
                    adapter.stopAllRemoteServices()
                    clearActiveRemoteServiceState()
                    cancelRemoteServiceRunningNotification()
                    showRemoteServiceErrorNotification()
                    return@withLock
                }
                if (latestIp != wifiIp) {
                    Logger.i(LOG_TAG_VPN, "$TAG remote service LAN IP changed during rebind ($wifiIp -> $latestIp)")
                    syncActiveRemoteServices(rebound)
                    activeRemoteServiceIp = wifiIp
                    io("remoteSvcRebind") { reconcileRemoteServiceWithNetwork() }
                    return@withLock
                }
                syncActiveRemoteServices(rebound)
                activeRemoteServiceIp = latestIp
                cancelRemoteServiceErrorNotification()
                showRemoteServiceRunningNotification(rebound, latestIp)
                return@withLock
            }
            val currentMap = currentActive.associateBy {
                GoVpnAdapter.RemoteServiceKey.of(it.serverKey, it.type)
            }
            if (currentMap != activeRemoteServices) {
                syncActiveRemoteServices(currentActive)
                activeRemoteServiceIp = wifiIp
                showRemoteServiceRunningNotification(currentActive, wifiIp)
            }
        }
    }

    private fun candidateRemoteServiceKeys(adapter: GoVpnAdapter): List<GoVpnAdapter.RemoteServiceKey> {
        val keys = linkedSetOf<GoVpnAdapter.RemoteServiceKey>()
        GoVpnAdapter.RemoteServiceType.entries.forEach {
            keys.add(GoVpnAdapter.RemoteServiceKey.of(RpnProxyManager.AUTO_SERVER_ID, it))
        }
        keys.addAll(adapter.trackedRemoteServiceKeys())
        keys.addAll(activeRemoteServices.keys)
        return keys.sortedWith(
            compareBy<GoVpnAdapter.RemoteServiceKey>(
                { it.serverKey != RemoteServiceConfig.AUTO_KEY },
                { it.serverKey },
                { it.type.ordinal }
            )
        )
    }

    private suspend fun collectActiveRemoteServices(
        adapter: GoVpnAdapter
    ): List<GoVpnAdapter.RemoteServiceInfo> {
        val active = mutableListOf<GoVpnAdapter.RemoteServiceInfo>()
        for (key in candidateRemoteServiceKeys(adapter)) {
            val status = adapter.remoteServiceStatus(key.type, key.serverKey)
            if (status != null && !GoVpnAdapter.isRemoteServiceStopped(status)) {
                val info = adapter.remoteServiceInfo(key.type, key.serverKey) ?: activeRemoteServices[key]
                if (info != null) {
                    active.add(info)
                }
            } else {
                if (status != null) {
                    adapter.stopRemoteService(key.type, key.serverKey)
                }
                activeRemoteServices.remove(key)
            }
        }
        return active
    }

    private fun snapshotActiveRemoteServices(): List<GoVpnAdapter.RemoteServiceInfo> {
        return activeRemoteServices.entries
            .sortedWith(
                compareBy<Map.Entry<GoVpnAdapter.RemoteServiceKey, GoVpnAdapter.RemoteServiceInfo>>(
                    { it.key.serverKey != RemoteServiceConfig.AUTO_KEY },
                    { it.key.serverKey },
                    { it.key.type.ordinal }
                )
            )
            .map { it.value }
    }

    private fun syncActiveRemoteServices(services: List<GoVpnAdapter.RemoteServiceInfo>) {
        activeRemoteServices.clear()
        services.forEach {
            activeRemoteServices[GoVpnAdapter.RemoteServiceKey.of(it.serverKey, it.type)] = it
        }
    }

    private fun clearActiveRemoteServiceState() {
        activeRemoteServices.clear()
        activeRemoteServiceIp = null
    }

    private fun clearRemoteServiceOnTeardown() {
        remoteSvcNotifGen.incrementAndGet()
        remoteSvcErrorNotifGen.incrementAndGet()
        clearActiveRemoteServiceState()
        cancelRemoteServiceRunningNotification()
    }

    private val notifActionStopRemoteService: NotificationCompat.Action by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Utilities.getNotificationAction(
            resources.getString(R.string.always_on_dialog_positive),
            makeVpnIntent(NOTIF_ACTION_REMOTE_SERVICE_STOP, Constants.NOTIF_ACTION_STOP_REMOTE_SERVICE),
            authRequired = true
        )
    }

    private fun remoteServiceActivityPendingIntent(): PendingIntent {
        val intent = Intent(this, NotificationHandlerActivity::class.java).apply {
            putExtra(
                Constants.NOTIF_INTENT_EXTRA_REMOTE_SERVICE_NAME,
                Constants.NOTIF_INTENT_EXTRA_REMOTE_SERVICE_VALUE
            )
        }
        return Utilities.getActivityPendingIntent(
            this,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            mutable = false,
            requestCode = NOTIF_ACTION_REMOTE_SERVICE_OPEN
        )
    }

    private fun ensureWarningNotificationChannelExists() {
        if (!isAtleastO() || !::notificationManager.isInitialized) return
        val name: CharSequence = getString(R.string.notif_channel_vpn_failure)
        val description = getString(R.string.notif_channel_desc_vpn_failure)
        val importance = NotificationManager.IMPORTANCE_HIGH
        val channel = NotificationChannel(WARNING_CHANNEL_ID, name, importance)
        channel.description = description
        notificationManager.createNotificationChannel(channel)
    }

    private suspend fun showRemoteServiceRunningNotification(
        services: List<GoVpnAdapter.RemoteServiceInfo>,
        lanIp: String
    ) {
        if (!::notificationManager.isInitialized || services.isEmpty()) return
        val onlyAuto = services.all { RemoteServiceConfig.isAutoServerKey(it.serverKey) }
        val serverNames = if (onlyAuto) {
            emptyMap()
        } else {
            services.map { RemoteServiceConfig.normalizeServerKey(it.serverKey) }
                .distinct()
                .associateWith { key ->
                    if (key == RemoteServiceConfig.AUTO_KEY) {
                        getString(R.string.lbl_auto)
                    } else {
                        RpnProxyManager.getCountryConfigByKey(key)
                            ?.let { it.cc.ifBlank { it.countryName } }
                            ?.ifBlank { key }
                            ?: key
                    }
                }
        }
        val lines = services.mapNotNull { info ->
            val scheme = when (info.type) {
                GoVpnAdapter.RemoteServiceType.SOCKS5 -> "socks5"
                GoVpnAdapter.RemoteServiceType.HTTP -> "http"
            }
            val url = RemoteServiceConfig.displayUrl(scheme, info.addr, info.port, lanIp)
            if (url.isEmpty()) return@mapNotNull null
            val typeLabel = getString(
                when (info.type) {
                    GoVpnAdapter.RemoteServiceType.SOCKS5 -> R.string.lbl_socks5
                    GoVpnAdapter.RemoteServiceType.HTTP -> R.string.lbl_http
                }
            )
            val prefix = if (onlyAuto) {
                typeLabel
            } else {
                val serverLabel = serverNames[RemoteServiceConfig.normalizeServerKey(info.serverKey)]
                    ?: info.serverKey
                "$serverLabel $typeLabel"
            }
            getString(R.string.two_argument_dot, prefix, url)
        }
        if (lines.isEmpty()) return
        val notifGen = remoteSvcNotifGen.incrementAndGet()
        ui {
            if (remoteSvcNotifGen.get() != notifGen ||
                !::notificationManager.isInitialized ||
                activeRemoteServices.isEmpty() ||
                vpnAdapter == null
            ) {
                return@ui
            }
            ensureNotificationChannelExists()
            val summary = lines.joinToString(" · ")
            val builder = NotificationCompat.Builder(this, MAIN_CHANNEL_ID)
                .setSmallIcon(smallIconOrFallback())
                .setContentTitle(getString(R.string.rpn_remote_service_notif_running_title))
                .setContentText(summary)
                .setContentIntent(remoteServiceActivityPendingIntent())
                .addAction(notifActionStopRemoteService)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setLocalOnly(true)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            if (lines.size > 1) {
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
            }
            builder.color = ContextCompat.getColor(this, getAccentColor(persistentState.theme))
            notificationManager.notifySafely(REMOTE_SERVICE_NOTIFICATION_ID, builder.build())
        }
    }

    private fun showRemoteServiceErrorNotification() {
        if (!::notificationManager.isInitialized) return
        val notifGen = remoteSvcErrorNotifGen.incrementAndGet()
        ui {
            if (remoteSvcErrorNotifGen.get() != notifGen || !::notificationManager.isInitialized) return@ui
            ensureWarningNotificationChannelExists()
            val content = getString(R.string.rpn_remote_service_notif_stopped_wifi)
            val builder = NotificationCompat.Builder(this, WARNING_CHANNEL_ID)
                .setSmallIcon(smallIconOrFallback())
                .setContentTitle(getString(R.string.rpn_remote_service_notif_stopped_title))
                .setContentText(content)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .setContentIntent(remoteServiceActivityPendingIntent())
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
            builder.color = ContextCompat.getColor(this, getAccentColor(persistentState.theme))
            notificationManager.notifySafely(REMOTE_SERVICE_ERROR_NOTIFICATION_ID, builder.build())
        }
    }

    private fun cancelRemoteServiceRunningNotification() {
        remoteSvcNotifGen.incrementAndGet()
        if (!::notificationManager.isInitialized) return
        try {
            notificationManager.cancel(REMOTE_SERVICE_NOTIFICATION_ID)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "err cancelling remote service notification: ${e.message}")
        }
    }

    private fun cancelRemoteServiceErrorNotification() {
        remoteSvcErrorNotifGen.incrementAndGet()
        if (!::notificationManager.isInitialized) return
        try {
            notificationManager.cancel(REMOTE_SERVICE_ERROR_NOTIFICATION_ID)
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "err cancelling remote service error notification: ${e.message}")
        }
    }

    private fun bindToNw(net: Network, pfd: ParcelFileDescriptor, fid: Long, addrPort: String): Boolean {
        val res = try {
            net.bindSocket(pfd.fileDescriptor)
            true
        } catch (e: IOException) {
            Logger.e(LOG_TAG_VPN, "err bindToNw(nw: ${net.networkHandle}, addrPort: $addrPort, netid: ${netid(net.networkHandle)}, fid: $fid, ${e.message}, $e")
            false
        }
        Logger.vv(LOG_TAG_VPN, "bindToNw: addrPort: $addrPort, nw: ${net.networkHandle}, fid: $fid, success: $res")
        return res
    }

    suspend fun probeIpOrUrl(ipOrUrl: String, useAuto: Boolean): ConnectionMonitor.ProbeResult? {
        val nws = constructNetworkProperties(underlyingNetworks)
        if (useAuto) {
            // in auto mode the ipOrUrl contain scheme:protocol
            val split = ipOrUrl.split(":")
            val scheme = split.firstOrNull() ?: ConnectionMonitor.SCHEME_HTTPS
            val protocol = split.getOrNull(1) ?: ConnectionMonitor.PROTOCOL_V4
            val defaultIps = if (protocol == ConnectionMonitor.PROTOCOL_V6) {
                persistentState.pingv6Ips.split(",").map { it.trim() }
            } else {
                persistentState.pingv4Ips.split(",").map { it.trim() }
            }
            if (nws.isEmpty()) {
                val res = ConnectivityCheckHelper.probeConnectivityInAutoMode(scheme = scheme, protocol = protocol, ipOrUrl = defaultIps, useKotlinChecks = ConnectionMonitor.USE_KOTLIN_REACHABILITY_CHECKS)
                return ConnectionMonitor.ProbeResult("", res, null)
            }
            nws.forEach { nwprop ->
                val res = ConnectivityCheckHelper.probeConnectivityInAutoMode(nwprop.network, scheme,  protocol, defaultIps,  ConnectionMonitor.USE_KOTLIN_REACHABILITY_CHECKS)
                if (res) {
                    return ConnectionMonitor.ProbeResult("", true, nwprop.capabilities)
                }
            }
            return ConnectionMonitor.ProbeResult("", false, null)
        } else {
            val activeCap = cm.safeGetNetworkCapabilities(cm.safeActiveNetwork()) // can be null
            val useKotlinConnectivityChecks = ConnectionMonitor.USE_KOTLIN_REACHABILITY_CHECKS
            return ConnectivityCheckHelper.probeIpOrUrl(
                ipOrUrl,
                nws,
                activeCap,
                useKotlinConnectivityChecks
            )
        }
    }

    private fun constructNetworkProperties(nws: ConnectionMonitor.UnderlyingNetworks?): Set<ConnectionMonitor.NetworkProperties> {
        if (nws == null) {
            Logger.w(LOG_TAG_VPN, "constructNetworkProperties: underlying networks is null")
            return emptySet()
        }
        val nwProps: MutableList<ConnectionMonitor.NetworkProperties> = mutableListOf()
        if (nws.ipv4Net.isNotEmpty()) {
            nwProps.addAll(nws.ipv4Net)
        }
        if (nws.ipv6Net.isNotEmpty()) {
            nwProps.addAll(nws.ipv6Net)
        }
        return nwProps.toSet()
    }

    fun protectSocket(socket: Socket) {
        this.protect(socket)
        Logger.v(LOG_TAG_VPN, "socket protected")
    }

    override fun protect(who: String?, fd: Long) = go2kt(protectDispatcher) {
        if (who == null) {
            Logger.w(LOG_TAG_VPN, "protect: who is null, fd: $fd")
            return@go2kt
        }

        val rinr = persistentState.routeRethinkInRethink
        val isBase = who == Backend.Base
        val proxying = ProxyManager.isAnyUserSetProxy(who)
        val doNotProtect = isBase

        logd("bind: who: $who, addr: fd: $fd, rinr? $rinr, base? $isBase, proxying? $proxying")
        if (doNotProtect && rinr) {
            // do not proceed if rethink within rethink is enabled and proxyId(who) is base
            Logger.vv(LOG_TAG_VPN, "protect: rinr, within rethink, who: $who, fd: $fd")
            return@go2kt
        }
        this.protect(fd.toInt())
    }

    /**
     * Builds the [Builder] for the VPN interface from the current persistent state:
     * underlying networks, meteredness, app exclusions, and the allow-bypass flag
     * (skipped in lockdown mode as the platform disallows bypass then). The caller
     * ([establishVpn]) chains routes, DNS, and addresses onto this before
     * [Builder.establish].
     */
    private suspend fun newBuilder(): Builder {
        val builder = Builder()
        val underlyingNws = getUnderlays()
        // prefer view of underlying networks over vpn service lockdown state for being consistent
        // with onNetworksChanged()
        val vpnLockdown = if (isAtleastQ()) {
            underlyingNetworks?.vpnLockdown ?: isLockdownEnabled
        } else {
            false
        }
        builder.setUnderlyingNetworks(underlyingNws)
        tunUnderlyingNetworks = underlyingNws?.joinToString()
        logd("builder: set underlying networks: $tunUnderlyingNetworks")

        // now that we set metered based on user preference, earlier it was always set to false
        // as cloud backups were failing thinking that the VPN connection is metered
        if (isAtleastQ()) {
            builder.setMetered(persistentState.setVpnBuilderToMetered)
            logd("builder: set metered: ${persistentState.setVpnBuilderToMetered}")
        }

        if (!vpnLockdown && persistentState.allowBypass) {
            builder.allowBypass()
            logd("builder: allow bypass: true")
        }

        // route rethink traffic in rethink based on the user selection
        if (!persistentState.routeRethinkInRethink) {
            Logger.i(LOG_TAG_VPN, "builder: exclude rethink app from builder")
            addDisallowedApplication(builder, this.packageName)
        } else {
            Logger.i(LOG_TAG_VPN, "builder: route rethink traffic in rethink")
            // no-op
        }

        if (isAppPaused()) { // exclude all non-firewalled apps and be done
            if (vpnLockdown) {
                Logger.i(LOG_TAG_VPN, "paused but vpn is lockdown; cannot exclude apps")
                return builder
            }
            val nonFirewalledApps = FirewallManager.getNonFirewalledAppsPackageNames()
            val packages = nonFirewalledApps.map { it.packageName }
            Logger.i(LOG_TAG_VPN, "paused, exclude non-firewalled apps, size: ${packages.count()}")
            addDisallowedApplications(builder, packages)
            return builder
        }

        // re-hydrate exclude-apps incase it has changed in the interim
        excludedApps = FirewallManager.getExcludedApps()
        if (appConfig.determineFirewallMode().isFirewallSinkMode()) {
            addAllowedApplication(builder, excludedApps)
        } else {
            // ignore excluded-apps settings when vpn is lockdown because
            // those apps would lose all internet connectivity, otherwise
            if (!vpnLockdown) {
                Logger.i(LOG_TAG_VPN, "builder, vpn is not lockdown, exclude-apps $excludedApps")
                addDisallowedApplications(builder, excludedApps)
            } else {
                Logger.w(LOG_TAG_VPN, "builder, vpn is lockdown, ignoring exclude-apps list")
            }
        }

        lastExcludedS5Forwarder = null
        lastExcludedHttpForwarder = null
        lastExcludedOrbotForwarder = null

        if (appConfig.isCustomSocks5Enabled()) {
            // For Socks5 if there is a app selected, add that app in excluded list
            val socks5ProxyEndpoint =
                appConfig.getConnectedSocks5Proxy() ?: appConfig.getSocks5ProxyDetails()
            val appName =
                socks5ProxyEndpoint?.proxyAppName
                    ?: getString(R.string.settings_app_list_default_app)
            if (!vpnLockdown && isExcludeProxyApp(appName)) {
                Logger.i(LOG_TAG_VPN, "exclude app for socks5, pkg: $appName")
                addDisallowedApplication(builder, appName)
                lastExcludedS5Forwarder = appName
            } else {
                Logger.i(LOG_TAG_VPN, "socks5(exclude): app not set or exclude not possible")
            }
        }

        if (!vpnLockdown && appConfig.isOrbotProxyEnabled() && isExcludeProxyApp(getString(R.string.orbot))) {
            Logger.i(LOG_TAG_VPN, "exclude orbot app")
            addDisallowedApplication(builder, OrbotHelper.ORBOT_PACKAGE_NAME)
            lastExcludedOrbotForwarder = OrbotHelper.ORBOT_PACKAGE_NAME
        }

        if (appConfig.isCustomHttpProxyEnabled()) {
            // For HTTP proxy if there is a app selected, add that app in excluded list
            val httpProxyEndpoint =
                appConfig.getConnectedHttpProxy() ?: appConfig.getHttpProxyDetails()
            val appName =
                httpProxyEndpoint?.proxyAppName ?: getString(R.string.settings_app_list_default_app)
            if (!vpnLockdown && isExcludeProxyApp(appName)) {
                Logger.i(LOG_TAG_VPN, "exclude app for http proxy, pkg: $appName")
                addDisallowedApplication(builder, appName)
                lastExcludedHttpForwarder = appName
            } else {
                Logger.i(LOG_TAG_VPN, "http proxy(exclude): app not set or exclude not possible")
            }
        }

        if (appConfig.isDnsProxyActive()) {
            // For DNS proxy mode, if any app is set then exclude the application from the list
            val dnsProxyEndpoint = appConfig.getSelectedDnsProxyDetails()
            val appName =
                dnsProxyEndpoint?.proxyAppName ?: getString(R.string.settings_app_list_default_app)
            if (!vpnLockdown && isExcludeProxyApp(appName)) {
                Logger.i(LOG_TAG_VPN, "exclude app for dns proxy, pkg: $appName")
                addDisallowedApplication(builder, appName)
            } else {
                Logger.i(LOG_TAG_VPN, "dns proxy(exclude): app not set or exclude not possible")
            }
        }

        return builder
    }

    private fun isExcludeProxyApp(appName: String?): Boolean {
        // user settings to exclude apps in proxy mode
        if (!persistentState.excludeAppsInProxy) {
            Logger.i(LOG_TAG_VPN, "exclude apps in proxy is disabled")
            return false
        }

        return !appName.isNullOrBlank() &&
            appName != getString(R.string.settings_app_list_default_app)
    }

    private fun addDisallowedApplication(builder: Builder, pkg: String) {
        try {
            Logger.d(LOG_TAG_VPN, "builder: exclude app: $pkg")
            builder.addDisallowedApplication(pkg)
        } catch (e: PackageManager.NameNotFoundException) {
            Logger.w(LOG_TAG_VPN, "builder: skip adding disallowed app ($pkg)", e)
        }
    }

    private fun addDisallowedApplications(builder: Builder, packages: Collection<String>) {
        packages.forEach { addDisallowedApplication(builder, it) }
    }

    private fun addAllowedApplication(builder: Builder, packages: Set<String>) {
        packages.forEach {
            try {
                builder.addAllowedApplication(it)
            } catch (e: PackageManager.NameNotFoundException) {
                Logger.w(LOG_TAG_VPN, "skip adding allowed app ($it)", e)
            }
        }
    }

    override fun onCreate() {
        connTracer = ConnectionTracer(this)
        VpnController.onVpnCreated(this)

        // Temp-allow expiry scheduling is only relevant when VPN is active.
        FirewallManager.initTempAllowScheduler(this)

        io("nlt") {
            Log.d(LOG_BATCH_LOGGER, "vpn: restart $vpnScope")
            netLogTracker.restart(vpnScope)
            RemoteServiceFlowManager.markOrphanedActiveClosed()
        }

        // Warm the activity-wall cache (trailing 24 hours of 10-minute
        // buckets) from the databases so the heatmap is ready immediately
        // at VPN start.
        io("logActivityHistory") {
            try {
                logActivityAggregator.restoreFromDatabase()
            } catch (e: Exception) {
                // cache warm is best-effort; the heatmap repopulates later
                Logger.w(LOG_TAG_VPN, "logActivityHistory warm failed: ${e.message}")
            }
        }

        // warm the traffic chart buckets (same 10-minute granularity) and
        // trim rows beyond the retention horizon; skipped on TV where no
        // traffic chart or notification summary exists
        if (!isAppRunningOnTv()) {
            io("trafficPulseHistory") {
                try {
                    trafficStatsAggregator.reanchor()
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_VPN, "trafficPulseHistory warm failed: ${e.message}")
                }
            }
        }


        notificationManager = this.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        activityManager = this.getSystemService(ACTIVITY_SERVICE) as ActivityManager
        accessibilityManager = this.getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        keyguardManager = this.getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        powerManager = this.getSystemService(POWER_SERVICE) as? PowerManager
        isUserPresent = computeIsUserPresent()
        cm =
            this.getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager

        ensureNotificationChannelExists()

        if (persistentState.getBlockAppWhenBackground()) {
            registerAccessibilityServiceState()
        }
        registerUserPresentReceiver()
        if (isAtleastQ()) {
            handleFirewallBubbleIfNeeded()
        }
    }

    private fun computeIsUserPresent(): Boolean {
        val interactive = powerManager?.isInteractive ?: true
        val locked = keyguardManager?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    private fun registerUserPresentReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        registerReceiver(userPresentReceiver, filter)
        Logger.i(LOG_TAG_VPN, "user present receiver registered")
    }

    private fun unregisterUserPresentReceiver() {
        try {
            unregisterReceiver(userPresentReceiver)
            Logger.i(LOG_TAG_VPN, "user present receiver unregistered")
        } catch (_: IllegalArgumentException) {
            Logger.w(LOG_TAG_VPN, "user present receiver not registered")
        }
    }

    private suspend fun observeChanges() {
        appInfoObserver = makeAppInfoObserver()
        FirewallManager.getApplistObserver().observeForever(appInfoObserver)
        persistentState.sharedPreferences.registerOnSharedPreferenceChangeListener(this)
        orbotStartStatusObserver = makeOrbotStartStatusObserver()
        persistentState.orbotConnectionStatus.observeForever(orbotStartStatusObserver)
        dnscryptRelayObserver = makeDnscryptRelayObserver()
        persistentState.dnsCryptRelays.observeForever(dnscryptRelayObserver)
        Logger.i(LOG_TAG_VPN, "observe pref, dnscrypt relay, app list changes")
    }

    private fun makeDnscryptRelayObserver(): Observer<PersistentState.DnsCryptRelayDetails> {
        return Observer { t ->
            io("dnscryptRelay") {
                if (t.added) {
                    vpnAdapter?.addDnscryptRelay(t.relay)
                } else {
                    vpnAdapter?.removeDnscryptRelay(t.relay)
                }
            }
        }
    }

    private fun makeAppInfoObserver(): Observer<Collection<AppInfo>> {
        return Observer { t ->
            io("appObsrver") {
                try {
                    var latestExcludedApps: Set<String>
                    excludeAppsMutex.withLock {
                        val copy: List<AppInfo> = mutableListOf<AppInfo>().apply { addAll(t) }
                        latestExcludedApps =
                            copy
                                .filter {
                                    it.firewallStatus == FirewallManager.FirewallStatus.EXCLUDE.id
                                }
                                .map(AppInfo::packageName)
                                .toSet()
                    }

                    if (Sets.symmetricDifference(excludedApps, latestExcludedApps).isEmpty())
                        return@io

                    Logger.i(LOG_TAG_VPN, "excluded-apps list changed, restart vpn")

                    val reason =
                        "excludeApps: ${latestExcludedApps.size} apps, at: ${elapsedRealtime()}"
                    requestVpnRestart(reason)
                } catch (e: Exception) { // NoSuchElementException, ConcurrentModification
                    Logger.e(
                        LOG_TAG_VPN,
                        "error retrieving value from appInfos observer ${e.message}",
                        e
                    )
                }
            }
        }
    }

    private fun makeOrbotStartStatusObserver(): Observer<Boolean> {
        return Observer { settingUpOrbot.set(it) }
    }

    private fun isAppLockEnabled(): Boolean {
        if (isAppRunningOnTv()) return false

        // TODO: should we check for last unlock time here?
        MiscSettingsActivity.BioMetricType.fromValue(persistentState.biometricAuthType).let {
            return it.enabled()
        }
    }

    private fun ensureNotificationChannelExists() {
        if (!isAtleastO()) return
        val name: CharSequence = resources.getString(R.string.notif_channel_vpn_notification)
        // LOW is the lowest importance that is allowed with startForeground in Android O
        val importance = NotificationManager.IMPORTANCE_LOW
        val channel = NotificationChannel(MAIN_CHANNEL_ID, name, importance)
        channel.description = resources.getString(R.string.notif_channel_desc_vpn_notification)
        notificationManager.createNotificationChannel(channel)
        // system_server crashes the app in startForeground if the channel is missing; retry once
        if (notificationManager.getNotificationChannel(MAIN_CHANNEL_ID) == null) {
            Logger.w(LOG_TAG_VPN, "main notification channel missing after create, retrying")
            notificationManager.createNotificationChannel(channel)
        }
    }

    // fall back to the app or a system icon if the notification icon is unresolvable
    @Volatile
    private var resolvedSmallIcon: Int = 0

    private fun smallIconOrFallback(): Int {
        resolvedSmallIcon.takeIf { it != 0 }?.let { return it }
        val candidates =
            intArrayOf(
                R.drawable.ic_notification_icon,
                applicationInfo.icon,
                android.R.drawable.ic_dialog_info
            )
        for (res in candidates) {
            if (res == 0) continue
            try {
                if (ContextCompat.getDrawable(this, res) != null) {
                    resolvedSmallIcon = res
                    return res
                }
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "notif icon $res unresolvable: ${e.message}")
            }
        }
        // system icon is the only resource guaranteed to resolve
        resolvedSmallIcon = android.R.drawable.ic_dialog_info
        return resolvedSmallIcon
    }

    private val appLockPendingIntent: PendingIntent by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Utilities.getActivityPendingIntent(
            this,
            Utilities.getMainActivityIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            mutable = false
        )
    }

    private val notifActionStop: NotificationCompat.Action by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Utilities.getNotificationAction(
            resources.getString(R.string.notification_action_stop_vpn),
            makeVpnIntent(NOTIF_ACTION_MODE_STOP, Constants.NOTIF_ACTION_STOP_VPN),
            authRequired = true
        )
    }

    private val notifActionPause: NotificationCompat.Action by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Utilities.getNotificationAction(
            resources.getString(R.string.notification_action_pause_vpn),
            makeVpnIntent(NOTIF_ACTION_MODE_PAUSE, Constants.NOTIF_ACTION_PAUSE_VPN),
            authRequired = true
        )
    }

    private val notifActionResume: NotificationCompat.Action by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Utilities.getNotificationAction(
            resources.getString(R.string.notification_action_resume_vpn),
            makeVpnIntent(NOTIF_ACTION_MODE_RESUME, Constants.NOTIF_ACTION_RESUME_VPN),
            authRequired = true
        )
    }

    private val notifActionDnsOnly: NotificationCompat.Action by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Utilities.getNotificationAction(
            resources.getString(R.string.notification_action_dns_mode),
            makeVpnIntent(NOTIF_ACTION_MODE_DNS_ONLY, Constants.NOTIF_ACTION_DNS_VPN),
            authRequired = true
        )
    }

    private val notifActionDnsFirewall: NotificationCompat.Action by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Utilities.getNotificationAction(
            resources.getString(R.string.notification_action_dns_firewall_mode),
            makeVpnIntent(NOTIF_ACTION_MODE_DNS_FIREWALL, Constants.NOTIF_ACTION_DNS_FIREWALL_VPN),
            authRequired = true
        )
    }

    private fun formatTrafficNotificationText(): NotificationTrafficText? {
        if (!persistentState.showNotificationTrafficStats) return null
        val summary = trafficStatsAggregator.notificationSummary()
        val blockedSummary =
            if (persistentState.logsEnabled) {
                logActivityAggregator.notificationSummary()
            } else {
                null
            }
        return NotificationTrafficFormatter.format(this, summary, blockedSummary)
    }

    // bare notification for the initial foreground promotion; must not resolve Koin
    // singletons, which can block behind some slow operations
    private fun buildStartupNotification(): Notification {
        ensureNotificationChannelExists()
        val builder =
            NotificationCompat.Builder(this, MAIN_CHANNEL_ID)
                .setSmallIcon(smallIconOrFallback())
                .setContentIntent(appLockPendingIntent)
                .setContentTitle(resources.getString(R.string.app_name))
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setLocalOnly(true)
        if (!isAppRunningOnTv()) {
            builder.setWhen(vpnConnectedAtMs).setShowWhen(true)
        }
        return builder.build()
    }

    private fun updateNotificationBuilder(ensureChannel: Boolean = true): Notification {
        if (ensureChannel) {
            // ensure the channel exists; the user may have deleted it via system settings
            ensureNotificationChannelExists()
        }
        val builder = NotificationCompat.Builder(this, MAIN_CHANNEL_ID)
        val isProxyEnabled = appConfig.isProxyEnabled() || RpnProxyManager.isRpnActive()
        val paused = isAppPaused()
        val isTv = isAppRunningOnTv()

        var contentTitle: String =
            when (appConfig.getBraveMode()) {
                AppConfig.BraveMode.DNS -> resources.getString(R.string.dns_mode_notification_title)
                AppConfig.BraveMode.FIREWALL ->
                    resources.getString(R.string.firewall_mode_notification_title)

                AppConfig.BraveMode.DNS_FIREWALL ->
                    if (isProxyEnabled) {
                        resources.getString(R.string.hybrid_mode_with_proxy_notification_title)
                    } else {
                        resources.getString(R.string.hybrid_mode_notification_title)
                    }
            }

        if (paused) {
            contentTitle = resources.getString(R.string.pause_mode_notification_title)
        }
        builder.setSmallIcon(smallIconOrFallback()).setContentIntent(appLockPendingIntent)
        builder.setContentTitle(contentTitle)
        builder.setOnlyAlertOnce(true)
        builder.setSilent(true)
        builder.setLocalOnly(true)
        builder.color = ContextCompat.getColor(this, getAccentColor(persistentState.theme))

        if (!isTv) {
            builder.setWhen(vpnConnectedAtMs)
            builder.setShowWhen(true)
            val trafficText =
                if (!paused) {
                    formatTrafficNotificationText()
                } else {
                    null
                }
            lastRenderedTrafficNotifKey = trafficText?.dedupKey
            if (trafficText != null) {
                builder.setContentText(trafficText.collapsed)
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(trafficText.expanded))
            }
        } else {
            lastRenderedTrafficNotifKey = null
        }

        // New action button options in the notification
        // 1. Pause / Resume, Stop action button.
        // 2. RethinkDNS modes (dns & dns+firewall mode)
        // 3. No action button.
        // do not show notification action when app lock is enabled
        val notifActionType =
            if (isAppLockEnabled()) {
                NotificationActionType.NONE
            } else {
                NotificationActionType.getNotificationActionType(
                    persistentState.notificationActionType
                )
            }
        logd(
            "notification action type: ${persistentState.notificationActionType}, $notifActionType"
        )

        when (notifActionType) {
            NotificationActionType.PAUSE_STOP -> {
                builder.addAction(notifActionStop)
                if (paused) {
                    builder.addAction(notifActionResume)
                } else {
                    builder.addAction(notifActionPause)
                }
            }

            NotificationActionType.DNS_FIREWALL -> {
                builder.addAction(notifActionDnsOnly)
                builder.addAction(notifActionDnsFirewall)
            }

            NotificationActionType.NONE -> {
                Logger.i(LOG_TAG_VPN, "No notification action")
            }
        }

        // from docs, Starting in Android 13 (API level 33), users can dismiss the notification
        // associated with a foreground service by default. To do so, users perform a swipe gesture
        // on the notification. On previous versions of Android, the notification can't be dismissed
        // unless the foreground service is either stopped or removed from the foreground.
        // make it ongoing to prevent that. https://github.com/celzero/rethink-app/issues/1136
        if (persistentState.persistentNotification) {
            builder.setOngoing(true)
        } else {
            builder.setOngoing(false)
        }

        // Secret notifications are not shown on the lock screen.  No need for this app to show
        // there. Only available in API >= 21
        builder.setVisibility(NotificationCompat.VISIBILITY_SECRET)
        val notification = builder.build()

        if (persistentState.persistentNotification) {
            notification.flags = notification.flags or Notification.FLAG_ONGOING_EVENT
        } else {
            notification.flags = notification.flags or Notification.FLAG_NO_CLEAR
        }
        return notification
    }

    private val isTvDevice: Boolean by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Utilities.isTvFlavour() ||
            try {
                val uiModeManager: UiModeManager = getSystemService(UI_MODE_SERVICE) as UiModeManager
                uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
            } catch (_: Exception) {
                false
            }
    }

    private fun isAppRunningOnTv(): Boolean = isTvDevice

    // keep in sync with RefreshDatabase#makeVpnIntent
    private fun makeVpnIntent(notificationID: Int, intentExtra: String): PendingIntent {
        val intent = Intent(this, NotificationActionReceiver::class.java)
        intent.putExtra(Constants.NOTIFICATION_ACTION, intentExtra)
        return Utilities.getBroadcastPendingIntent(
            this,
            notificationID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            mutable = false
        )
    }

    private fun isPrimaryUser(): Boolean {
        return FirewallManager.userId(Process.myUid()) == PRIMARY_USER
    }

    private fun handleAccessibilityFailure() {
        // Disable app not in use behaviour when the accessibility failure is detected.
        persistentState.setBlockAppWhenBackground(false)
        showAccessibilityStoppedNotification()
    }

    private fun showAccessibilityStoppedNotification() {
        Logger.i(LOG_TAG_VPN, "app not in use failure, show notification")

        val intent = Intent(this, NotificationHandlerActivity::class.java)
        intent.putExtra(
            NOTIF_INTENT_EXTRA_ACCESSIBILITY_NAME,
            NOTIF_INTENT_EXTRA_ACCESSIBILITY_VALUE
        )

        val pendingIntent =
            Utilities.getActivityPendingIntent(
                this,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                mutable = false,
                requestCode = NOTIF_ID_ACCESSIBILITY_FAILURE
            )

        var builder: NotificationCompat.Builder
        if (isAtleastO()) {
            val name: CharSequence = getString(R.string.notif_channel_firewall_alerts)
            val description = this.resources.getString(R.string.notif_channel_desc_firewall_alerts)
            val importance = NotificationManager.IMPORTANCE_HIGH
            val channel = NotificationChannel(NOTIF_CHANNEL_ID_FIREWALL_ALERTS, name, importance)
            channel.description = description
            notificationManager.createNotificationChannel(channel)
            builder = NotificationCompat.Builder(this, NOTIF_CHANNEL_ID_FIREWALL_ALERTS)
        } else {
            builder = NotificationCompat.Builder(this, NOTIF_CHANNEL_ID_FIREWALL_ALERTS)
        }

        val contentTitle: String = this.resources.getString(R.string.lbl_action_required)
        val contentText: String =
            this.resources.getString(R.string.accessibility_notification_content)

        builder
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(contentTitle)
            .setContentIntent(pendingIntent)
            .setContentText(contentText)

        builder.setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        builder.color = ContextCompat.getColor(this, getAccentColor(persistentState.theme))

        // Secret notifications are not shown on the lock screen.  No need for this app to show
        // there.
        // Only available in API >= 21
        builder = builder.setVisibility(NotificationCompat.VISIBILITY_SECRET)

        // Cancel the notification after clicking.
        builder.setAutoCancel(true)

        notificationManager.notifySafely(
            NOTIF_CHANNEL_ID_FIREWALL_ALERTS,
            NOTIF_ID_ACCESSIBILITY_FAILURE,
            builder.build()
        )
    }

    private fun accessibilityServiceFunctional(): Boolean {
        val now = elapsedRealtime()
        // Added the INIT_TIME_MS check, encountered a bug during phone restart
        // isAccessibilityServiceRunning default value(false) is passed instead of
        // checking it from accessibility service for the first time.
        if (
            accessibilityHearbeatTimestamp == INIT_TIME_MS ||
            abs(now - accessibilityHearbeatTimestamp) >
            Constants.ACCESSIBILITY_SERVICE_HEARTBEAT_THRESHOLD_MS
        ) {
            accessibilityHearbeatTimestamp = now

            isAccessibilityServiceFunctional =
                Utilities.isAccessibilityServiceEnabled(
                    this,
                    BackgroundAccessibilityService::class.java
                ) &&
                        Utilities.isAccessibilityServiceEnabledViaSettingsSecure(
                            this,
                            BackgroundAccessibilityService::class.java
                        )
        }
        return isAccessibilityServiceFunctional
    }

    @VisibleForTesting internal val vpnRestartChannel = Channel<RestartRequest>(Channel.CONFLATED)

    @VisibleForTesting
    internal fun requestVpnRestart(reason: String) {
        vpnRestartChannel.trySend(RestartRequest(reason, elapsedRealtime()))
    }

    private fun drainPendingRestartRequests(cutoffMs: Long) {
        val latest = vpnRestartChannel.tryReceive().getOrNull() ?: return
        if (latest.requestedAtMs > cutoffMs) {
            vpnRestartChannel.trySend(latest)
        }
    }

    @VisibleForTesting
    internal fun observeVpnRestartRequests(clockMs: () -> Long = ::elapsedRealtime) {
        vpnScope.launch(CoroutineName("restartMgr")) {
            Logger.i(LOG_TAG_VPN, "start restart manager flow")
            collectCoalescedRestarts(
                channel = vpnRestartChannel,
                initialLastRestartMs = clockMs(),
                clockMs = clockMs
            ) { reason ->
                Logger.v(LOG_TAG_VPN, "RESTART; new restart request: $reason")
                restartVpnWithNewAppConfig(reason)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pid = Process.myPid()

        Logger.i(
            LOG_TAG_VPN,
            "onStartCommand, us: ${Process.myUid()} / pid: $pid, startId: $startId, primary? ${isPrimaryUser()}"
        )

        // Drop queued auto-start intents invalidated by a subsequent blocking stop (e.g. "bkup",
        // "revoked", or "local-network-permission-denied") before touching persistentState or
        // awaiting a database refresh.
        if (
            intent?.hasExtra(EXTRA_AUTO_START_GENERATION) == true &&
                !VpnAutoRestartManager.isAutoStartClaimValid(
                    persistentState,
                    intent.getLongExtra(EXTRA_AUTO_START_GENERATION, 0L)
                )
        ) {
            Logger.i(
                LOG_TAG_VPN,
                "onStartCommand: dropping stale auto-start claim (startId=$startId)"
            )
            if (!hasTunnel() && !isStartCommandInProgress()) {
                // On API O+, satisfy the startForegroundService() contract before stopSelf(startId)
                // to avoid ForegroundServiceDidNotStartInTimeException.
                if (isAtleastO() && !isForegroundPromoted.get()) {
                    val startupNotif = buildStartupNotification()
                    val err =
                        if (isAtleastU()) {
                            val err1 =
                                startForegroundService(
                                    FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
                                    startupNotif
                                )
                            if (err1 != null) {
                                startForegroundService(
                                    FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                                    startupNotif
                                )
                            } else {
                                null
                            }
                        } else {
                            startForegroundService(startupNotif)
                        }
                    if (err == null) {
                        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    }
                }
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        latestStartId = startId

        // Initialize the value whenever the vpn is started.
        accessibilityHearbeatTimestamp = INIT_TIME_MS

        // startForeground should always be called within 5 secs of onStartCommand invocation
        // https://developer.android.com/guide/components/fg-service-types
        // start with a bare notification so no Koin resolution can delay the foreground call
        // Call startForeground synchronously (NOT via ui{}): the system validates the foreground
        // notification asynchronously after startForeground() returns, and crashes the process
        // with CannotPostForegroundServiceNotificationException ("Bad notification for
        // startForeground") if validation fails.
        // TODO: can remove multiple startForegroundService calls if we decide to remove
        // multiple catch blocks for API 31 and above
        val startupNotif = buildStartupNotification()
        if (isAtleastU()) {
            val err1 = startForegroundService(FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED, startupNotif)
            if (err1 != null) {
                Logger.w(LOG_TAG_VPN, "start service failed, retrying with connected device: $err1")
                val err2 = startForegroundService(FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, startupNotif)
                if (err2 != null) {
                    Logger.w(LOG_TAG_VPN, "start service failed, stopping service: $err2")
                    signalStopService(
                        "startFg1: systemExempted=[$err1], connectedDevice=[$err2]",
                        userInitiated = false
                    ) // notify and stop
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
            }
        } else {
            val err = startForegroundService(startupNotif)
            if (err != null) {
                Logger.w(LOG_TAG_VPN, "start service failed ( < U ), stopping service: $err")
                signalStopService("startFg2: $err", userInitiated = false) // notify and stop
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        isForegroundPromoted.set(true)

        // swap in the rich notification; the foreground contract is already satisfied
        try {
            notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder())
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "err updating fg notification: ${e.message}", e)
        }

        // A fresh onStartCommand cancels any pending stop state on a reused Service instance.
        val gen = startGeneration.incrementAndGet()
        val hadPendingStop = vpnStopRequested.getAndSet(false)
        val expectedAutoRestartGen =
            intent?.getLongExtra(EXTRA_SERVICE_START_EXPECTED_GEN, 0L) ?: 0L

        runStartCommand(startId, gen, hadPendingStop, expectedAutoRestartGen)
        return START_STICKY
    }

    private fun observeTrafficForNotification() {
        if (isAppRunningOnTv()) return
        if (trafficNotifJob?.isActive != true) {
            trafficNotifJob =
                vpnScope.launch {
                    trafficStatsAggregator.pulse.collect { state ->
                        onTrafficPulseEmitted(state)
                    }
                }
        }
        if (activityNotifJob?.isActive != true) {
            activityNotifJob =
                vpnScope.launch {
                    logActivityAggregator.activity.collect {
                        onLogActivityEmitted()
                    }
                }
        }
    }

    private fun onTrafficPulseEmitted(@Suppress("UNUSED_PARAMETER") state: TrafficPulseState) {
        refreshTrafficNotification(throttleMs = 0L)
    }

    private fun onLogActivityEmitted() {
        if (!persistentState.logsEnabled) return
        refreshTrafficNotification(throttleMs = BLOCKED_NOTIF_MIN_INTERVAL_MS)
    }

    private fun refreshTrafficNotification(throttleMs: Long) {
        if (vpnStopRequested.get() || !isForegroundPromoted.get() || isAppRunningOnTv()) return
        if (isAppPaused()) return
        if (!persistentState.showNotificationTrafficStats && lastRenderedTrafficNotifKey == null) return
        val candidateKey = formatTrafficNotificationText()?.dedupKey
        if (candidateKey == lastRenderedTrafficNotifKey) return
        if (!isUserPresent) {
            notifTrafficRefreshPending.set(true)
            return
        }
        val now = elapsedRealtime()
        if (throttleMs > 0L) {
            val last = lastActivityNotifUpdateMs.get()
            if (lastRenderedTrafficNotifKey != null && last > 0L && now - last < throttleMs) {
                notifTrafficRefreshPending.set(true)
                return
            }
        }
        notifTrafficRefreshPending.set(false)
        lastActivityNotifUpdateMs.set(now)
        notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder(ensureChannel = false))
    }

    private suspend fun awaitDatabaseRefresh() {
        val refreshed = CompletableDeferred<Unit>()
        rdb.refresh(RefreshDatabase.ACTION_REFRESH_AUTO) {
            refreshed.complete(Unit)
        }
        refreshed.await()
    }

    private fun runStartCommand(
        startId: Int,
        gen: Long,
        hadPendingStop: Boolean,
        expectedAutoRestartGen: Long = 0L
    ) {
        if (activeStartJob.get()?.isActive == true) {
            Logger.i(LOG_TAG_VPN, "start command already in progress, coalescing duplicate start")
            eventLogger.logLow(
                EventType.VPN_START,
                "onStartCommand coalesced",
                EventSource.VPN,
                userAction = false,
                details = "startId=$startId, gen=$gen, hadPendingStop=$hadPendingStop, hasTunnel=${hasTunnel()}"
            )
            return
        }

        VpnController.onConnectionStateChanged(State.NEW)

        // traffic sampler: idempotent, survives tunnel updates; skipped on TV
        if (!isAppRunningOnTv()) {
            try {
                trafficStatsAggregator.start(applicationContext, screenInteractive = isUserPresent)
                observeTrafficForNotification()
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "traffic sampler start failed: ${e.message}")
            }
        }

        val job =
            vpnScope.launch(CoroutineName("startVpn") + Dispatchers.Main, start = CoroutineStart.LAZY) {
                try {
                    // this should always be set before ConnectionMonitor is init-d
                    // see restartVpn and updateTun which expect this to be the case
                    persistentState.setVpnEnabled(true)
                    if (expectedAutoRestartGen > 0L) {
                        VpnAutoRestartManager.cancel(
                            this@BraveVPNService,
                            persistentState,
                            "service_start",
                            expectedGeneration = expectedAutoRestartGen
                        )
                    }

                    // periodic health-check that re-adds proxies missing from the tunnel
                    GlobalProxyHandler.start(vpnScope)

                    startOrbotAsyncIfNeeded()

                    val isNewVpn = connectionMonitor.onVpnStart(this@BraveVPNService)

                    // observe raw network lifecycle events independently of ConnectionMonitor
                    val observerStarted = networkLifecycleObserver.start()
                    if (!observerStarted) {
                        Logger.w(
                            LOG_TAG_VPN,
                            "networkLifecycleObserver.start() failed; raw lifecycle events will not be tracked"
                        )
                    }

                    if (isNewVpn) {
                        // clear the underlying networks, so that the new vpn can be created with the
                        // current active network.
                        underlyingNetworks = null
                        Logger.i(LOG_TAG_VPN, "new vpn")
                    }

                    val opts =
                        appConfig.newTunnelOptions(
                            this@BraveVPNService,
                            getFakeDns(),
                            calculatePtMode()
                        )

                    val isVpnEnabled = persistentState.getVpnEnabled()
                    Logger.i(
                        LOG_TAG_VPN,
                        "start-fg with opts $opts (for new-vpn? $isNewVpn), isEnabled? $isVpnEnabled"
                    )
                    withContext(
                        CoroutineName(if (isNewVpn) "startVpn" else "ensureVpn") + Dispatchers.IO
                    ) {
                        if (vpnStopRequested.get()) {
                            Logger.i(LOG_TAG_VPN, "skipping start command because service stop is pending")
                            return@withContext
                        }
                        val tunnelIsUp =
                            withContext(serializer) {
                                val adapter = vpnAdapter
                                if (adapter?.hasTunnel() == true) {
                                    true
                                } else {
                                    if (adapter != null) {
                                        clearRemoteServiceOnTeardown()
                                        adapter.closeTun("runStartCommand:disconnectedAdapter")
                                        vpnAdapter = null
                                    }
                                    false
                                }
                            }

                        val startupDrainCutoffMs =
                            if (tunnelIsUp) {
                                val cutoffMs = elapsedRealtime()
                                val updated = updateTun(opts, cause = "onStartCommand(startId=$startId,gen=$gen)")
                                if (updated) {
                                    eventLogger.logLow(
                                        EventType.VPN_START,
                                        "update existing vpn from onStartCommand",
                                        EventSource.VPN,
                                        userAction = false,
                                        details = "startId=$startId, gen=$gen, isNewVpn=$isNewVpn, hadPendingStop=$hadPendingStop, tunnelIsUp=true, opts=$opts"
                                    )
                                }
                                cutoffMs
                            } else {
                                // Refresh before rebuilding so the new adapter has current rules.
                                awaitDatabaseRefresh()
                                if (vpnStopRequested.get()) {
                                    Logger.i(
                                        LOG_TAG_VPN,
                                        "skipping tunnel rebuild after refresh because service stop is pending"
                                    )
                                    return@withContext
                                }
                                val cutoffMs = elapsedRealtime()
                                restartVpn(
                                    this@BraveVPNService,
                                    opts,
                                    why = if (isNewVpn) "startVpn" else "recoverMissingTunnel",
                                    startDetails = "startId=$startId, gen=$gen, isNewVpn=$isNewVpn, hadPendingStop=$hadPendingStop, tunnelIsUp=false, opts=$opts"
                                )
                                cutoffMs
                            }

                        if (!vpnStopRequested.get() && hasTunnel() && observersRegistered.compareAndSet(false, true)) {
                            drainPendingRestartRequests(startupDrainCutoffMs)
                            observeVpnRestartRequests()
                            uiCtx("observers") { observeChanges() }
                        }
                    }
                } finally {
                    activeStartJob.compareAndSet(coroutineContext[Job], null)
                }
            }
        activeStartJob.set(job)
        if (!job.start()) {
            activeStartJob.compareAndSet(job, null)
        }
    }

    private suspend fun checkForPlusSubscription() {
        // initiate the billing client if it is not already initialized
        if (!InAppBillingHandler.isBillingClientSetup()) {
            InAppBillingHandler.initiate(this.applicationContext)
            Logger.i(LOG_TAG_VPN, "checkForPlusSubscription: billing client initiated")
        } else {
            Logger.i(LOG_TAG_VPN, "checkForPlusSubscription: billing client already setup")
        }

        // start the subscription check only if the user has enabled the feature
        // invoke the work manager to check the subscription status
        if (RpnProxyManager.isRpnEnabled()) {
            io("rethinkPlusSubs") {
                // Proxy setup is decoupled from the subscription check: a Go-backend
                // exception here (e.g. addNewWinServer/setRpnAutoMode) must not prevent
                // the SubscriptionCheckWorker from running. Proxy health is independently
                // reconciled by GlobalProxyHandler (every 2 min) and RpnProxyUpdateWorker
                // (every 45 min), so a failure here is non-fatal.
                try {
                    handleRpnProxies()
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_VPN, "checkForPlusSubscription(rpn): handleRpnProxies failed (non-fatal), proxy self-heal deferred to GlobalProxyHandler: ${e.message}", e)
                }
                // KEEP: only enqueue if a SubscriptionCheckWorker with this unique name
                // is not already enqueued or running; avoids redundant work on repeated
                // VPN adapter creations (e.g. network-driven restarts).
                Logger.i(LOG_TAG_VPN, "checkForPlusSubscription(rpn): enqueue work manager (KEEP)")
                val workManager = WorkManager.getInstance(this)
                val workRequest = OneTimeWorkRequestBuilder<SubscriptionCheckWorker>().build()
                workManager.enqueueUniqueWork(
                    SubscriptionCheckWorker.WORK_NAME,
                    ExistingWorkPolicy.KEEP,
                    workRequest
                )
            }
            // TOOD: write listener to check the subscription status, if worker fails
            // reset the last check time
        } else {
            Logger.i(LOG_TAG_VPN, "checkForPlusSubscription(rpn): feature disabled")
        }
    }

    suspend fun handleRpnProxies() {
        Logger.v(LOG_TAG_VPN, "RpnMgr handleRpnProxies, rpnActive? ${RpnProxyManager.isRpnActive()}")
        Logger.v(LOG_TAG_VPN, "RpnMgr handleRpnProxies, mode: ${RpnProxyManager.rpnMode().name}, state: ${RpnProxyManager.rpnState().name}")
        if (RpnProxyManager.isRpnActive()) {
            if (vpnAdapter == null) {
                Logger.i(LOG_TAG_VPN, "handleRpnProxies(rpn): adapter null, no-op")
                return
            }
            // win proxy is handled separately; skip child servers if WIN registration failed
            if (!handleWinProxy()) return
            // TODO: get the list of other countries other than default, add all of them
            // make sure it doesn't exceed the max number of allowed configs (5)
            // if the user has selected a country, then add that country to the list
            val countries = RpnProxyManager.getEnabledConfigs()
            if (countries.isNotEmpty()) {
                Logger.i(LOG_TAG_VPN, "$TAG handleRpnProxies: selected countries(rpn): $countries")
                // TODO: add the selected countries to the tunnel, new API needed
                countries.forEach {
                    // duplicate adds are handled in vpnAdapter
                    val res = vpnAdapter?.addNewWinServer(it.key)
                    if (res?.first != true) {
                        Logger.w(LOG_TAG_VPN, "$TAG handleRpnProxies: addNewWinServer returned not-ok for ${it.key}: $res")
                    }
                }
            }
            vpnAdapter?.setRpnAutoMode()
        } else { // either in pause mode or plus disabled
            Logger.i(LOG_TAG_VPN, "$TAG handleRpnProxies: plus disabled(rpn)")
            stopAllRemoteServices()
            GlobalProxyHandler.untrackRpn()
            vpnAdapter?.unregisterWin()
            vpnAdapter?.setAutoMode()
            vpnAdapter?.setDialStrategy()
            // Cancel the periodic update worker when RPN is no longer active.
            RpnProxyUpdateWorker.cancel(applicationContext)
        }
    }

    private suspend fun handleWinProxy(): Boolean {
        // see if win is already registered and last connected is less than 60 mins
        val isWinRegistered = vpnAdapter?.isWinRegistered() == true
        Logger.d(LOG_TAG_VPN, "$TAG handleRpnProxies: win(rpn) registered? $isWinRegistered")
        if (!isWinRegistered) {
            val registered = RpnProxyManager.registerProxy(RpnType.WIN)
            if (registered) {
                RpnProxyUpdateWorker.schedule(applicationContext)
                Logger.i(
                    LOG_TAG_VPN,
                    "$TAG handleRpnProxies: RpnProxyUpdateWorker scheduled (fresh timer) after WIN registration"
                )
                return true
            } else {
                Logger.e(LOG_TAG_VPN, "$TAG handleRpnProxies: win(rpn) registration failed")
                // Track the WIN proxy (if absent) so GlobalProxyHandler's periodic checker
                // (every 2 min) re-attempts handleRpnProxies() without wiping retry state.
                GlobalProxyHandler.trackIfAbsent(Backend.RpnWin)
                return false
            }
        } else {
            Logger.i(LOG_TAG_VPN, "$TAG handleRpnProxies: win(rpn) already registered, periodic update worker handles refresh")
            return true
        }
    }

    @SuppressLint("ForegroundServiceType")
    @RequiresApi(VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun startForegroundService(
        serviceType: Int,
        notif: Notification
    ): String? {
        Logger.vv(LOG_TAG_VPN, "startForegroundService, api: ${VERSION.SDK_INT}")
        return try {
            ServiceCompat.startForeground(
                this,
                SERVICE_ID,
                notif,
                serviceType
            )
            null
        } catch (e: ForegroundServiceStartNotAllowedException) { // API 31 and above
            Logger.e(LOG_TAG_VPN, "startForeground failed, start not allowed exception", e)
            "${e::class.java.simpleName}: ${e.message}"
        } catch (e: InvalidForegroundServiceTypeException) { // API 34 and above
            Logger.e(LOG_TAG_VPN, "startForeground failed, invalid service type exception", e)
            "${e::class.java.simpleName}: ${e.message}"
        } catch (e: MissingForegroundServiceTypeException) { // API 34 and above
            Logger.e(LOG_TAG_VPN, "startForeground failed, missing service type exception", e)
            "${e::class.java.simpleName}: ${e.message}"
        } catch (e: SecurityException) { // API 34 and above
            Logger.e(LOG_TAG_VPN, "startForeground failed, security exception", e)
            "${e::class.java.simpleName}: ${e.message}"
        } catch (e: IllegalArgumentException) { // API 34 and above
            Logger.e(LOG_TAG_VPN, "startForeground failed, illegal argument", e)
            "${e::class.java.simpleName}: ${e.message}"
        } catch (e: Exception) {
            Logger.e(LOG_TAG_VPN, "startForeground failed", e)
            "${e::class.java.simpleName}: ${e.message}"
        }
    }

    @SuppressLint("ForegroundServiceType")
    private fun startForegroundService(notif: Notification): String? {
        Logger.vv(LOG_TAG_VPN, "startForegroundService, api: ${VERSION.SDK_INT}")
        return if (isAtleastS()) {
            try {
                startForeground(SERVICE_ID, notif)
                null
            } catch (e: ForegroundServiceStartNotAllowedException) { // API 31 and above
                Logger.e(LOG_TAG_VPN, "startForeground failed, start not allowed exception", e)
                "${e::class.java.simpleName}: ${e.message}"
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "startForeground failed", e)
                "${e::class.java.simpleName}: ${e.message}"
            }
        } else {
            try {
                startForeground(SERVICE_ID, notif)
                null
            } catch (e: Exception) { // no exception expected for API < 31
                Logger.e(LOG_TAG_VPN, "startForeground failed", e)
                "${e::class.java.simpleName}: ${e.message}"
            }
        }
    }

    internal fun mtu(): Int {
        val overlayMtu = overlayNetworks.mtu
        val underlyingMtu = underlyingNetworks?.minMtu ?: VPN_INTERFACE_MTU
        val minMtu = min(overlayMtu, underlyingMtu)
        Logger.i(LOG_TAG_VPN, "mtu for overlay: $overlayMtu, underlying: $underlyingMtu, min: $minMtu")
        // min mtu should be at least MIN_MTU (1280)
        if (minMtu <= MIN_MTU) {
            Logger.w(LOG_TAG_VPN, "mtu less than or equal to $MIN_MTU, using $MIN_MTU")
            return MIN_MTU
        }
        return minMtu
    }

    private fun startOrbotAsyncIfNeeded() {
        if (!appConfig.isOrbotProxyEnabled()) return

        io("startOrbot") { orbotHelper.startOrbot(appConfig.getOrbotProxyType()) }
    }

    private fun unobserveAppInfos() {
        // fix for issue #648 (UninitializedPropertyAccessException)
        if (this::appInfoObserver.isInitialized) {
            FirewallManager.getApplistObserver().removeObserver(appInfoObserver)
        }
    }

    private fun unobserveOrbotStartStatus() {
        // fix for issue #648 (UninitializedPropertyAccessException)
        if (this::orbotStartStatusObserver.isInitialized) {
            persistentState.orbotConnectionStatus.removeObserver(orbotStartStatusObserver)
        }
    }

    private fun unobserveDnsRelay() {
        if (this::dnscryptRelayObserver.isInitialized) {
            persistentState.dnsCryptRelays.removeObserver(dnscryptRelayObserver)
        }
    }

    private fun registerAccessibilityServiceState() {
        accessibilityListener =
            AccessibilityManager.AccessibilityStateChangeListener { b ->
                if (!b) {
                    handleAccessibilityFailure()
                }
            }

        // Reset the heart beat time for the accessibility check.
        // On accessibility failure the value will be stored for next 5 mins.
        // If user, re-enable the settings reset the timestamp so that vpn service
        // will check for the accessibility service availability.
        accessibilityHearbeatTimestamp = INIT_TIME_MS
    }

    private fun unregisterAccessibilityServiceState() {
        accessibilityListener?.let {
            accessibilityManager.removeAccessibilityStateChangeListener(it)
        }
    }

    private suspend fun updateTun(
        tunnelOptions: AppConfig.TunnelOptions,
        cause: String = "unknown"
    ): Boolean =
        withContext(CoroutineName("updateTun") + serializer) {
            if (vpnStopRequested.get()) {
                Logger.i(LOG_TAG_VPN, "skipping tunnel update because service stop is pending")
                return@withContext false
            }
            Logger.i(LOG_TAG_VPN, "update-tun ($cause) with new pre-set tunnel options")
            if (!persistentState.getVpnEnabled()) {
                // when persistent-state "thinks" vpn is disabled, stop the service, especially when
                // we could be here via onStartCommand -> updateTun -> handleVpnAdapterChange while
                // conn-monitor and go-vpn-adapter exist, but persistent-state tracking vpn goes out
                // of sync
                Logger.e(LOG_TAG_VPN, "stop-vpn(updateTun), tracking vpn is out of sync")
                val hasTunnel = vpnAdapter?.hasTunnel()
                io("outOfSync") {
                    signalStopService(
                        "outOfSync: updateTun with vpnEnabled=false, hasTunnel=$hasTunnel",
                        userInitiated = false
                    )
                }
                return@withContext false
            }

            // should not be called in normal circumstances, but just in case...
            val ok = vpnAdapter?.updateTun(tunnelOptions, cause) ?: false
            // TODO: like Intra, call VpnController#stop instead? see
            // VpnController#onStartComplete
            if (!ok) {
                Logger.w(LOG_TAG_VPN, "Cannot handle vpn adapter changes, no tunnel")
                val adapter = vpnAdapter
                val detail = if (adapter == null) {
                    "vpnAdapter is null"
                } else {
                    adapter.lastTunnelError ?: "updateTun returned false"
                }
                io("noTunnel") { signalStopService("noTunnel: $detail", userInitiated = false) }
                return@withContext false
            }
            notifyConnectionStateChangeIfNeeded()
            true
        }

    /**
     * Reacts to [PersistentState] changes: builder-affecting preferences (ex:
     * [PersistentState.PRIVATE_IPS], [PersistentState.ALLOW_BYPASS]) request a
     * debounced tunnel restart so the new builder takes effect; others update
     * DNS, firewall, or notification state in place.
     */
    override fun onSharedPreferenceChanged(preferences: SharedPreferences?, key: String?) {
        /* TODO Check on the Persistent State variable
        Check on updating the values for Package change and for mode change.
        As of now handled manually */
        logd("on pref change, key: $key")
        when (key) {
            PersistentState.BRAVE_MODE -> {
                io("braveModeChange") {
                    // change in brave mode, requires restart of the vpn (to set routes in vpn),
                    // tunMode (to set the tun mode), and dnsAlg (to update the dns alg) in go
                    val reason = "braveMode: ${appConfig.getBraveMode()}}"
                    requestVpnRestart(reason)
                    setTunMode("pref:BRAVE_MODE")
                    updateDnsAlg("pref:BRAVE_MODE")
                }
                notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder())
            }

            PersistentState.LOCAL_BLOCK_LIST -> {
                io("localBlocklistEnable") { setRDNS() }
            }

            PersistentState.LOCAL_BLOCK_LIST_UPDATE -> {
                io("localBlocklistDownload") { setRDNS() }
            }

            PersistentState.BACKGROUND_MODE -> {
                if (persistentState.getBlockAppWhenBackground()) {
                    registerAccessibilityServiceState()
                } else {
                    unregisterAccessibilityServiceState()
                }
            }

            PersistentState.LOCAL_BLOCK_LIST_STAMP -> { // update on local blocklist stamp change
                spawnLocalBlocklistStampUpdate()
            }

            PersistentState.REMOTE_BLOCKLIST_UPDATE -> {
                io("remoteBlocklistUpdate") {
                    addTransport("pref:REMOTE_BLOCKLIST_UPDATE")
                    setRDNS()
                }
            }

            PersistentState.DNS_CHANGE -> {
                refreshDnsOnConfigUpdate()
            }

            PersistentState.PREVENT_DNS_LEAKS -> {
                io("preventDnsLeaks") { setTunMode("pref:PREVENT_DNS_LEAKS") }
            }

            PersistentState.CUSTOM_SOCKS5_ENABLED -> {
                io("socks5") {
                    handleCustomSocks5Change()
                }
                notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder())
            }

            PersistentState.CUSTOM_HTTP_ENABLED -> {
                io("httpProxy") {
                    handleCustomHttpChange()
                }
                notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder())
            }

            PersistentState.ORBOT_ENABLED,
            PersistentState.ORBOT_PROXY_TYPE -> {
                io("orbotProxy") {
                    handleOrbotChange()
                }
                notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder())
            }

            PersistentState.PROXY_TYPE -> {
                io("proxy") {
                    handleProxyChange()
                }
                notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder())
            }

            PersistentState.NETWORK -> {
                Logger.i(LOG_TAG_VPN, "network change, ${persistentState.useMultipleNetworks}")
                io("useAllNetworks") { notifyConnectionMonitor() }
            }

            PersistentState.NOTIFICATION_ACTION -> {
                notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder())
            }

            PersistentState.BIOMETRIC_AUTH -> {
                // update the notification builder to show the action buttons based on the biometric
                notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder())
            }

            PersistentState.INTERNET_PROTOCOL -> {
                io("chooseIpVersion") { handleIPProtoChanges() }
            }

            PersistentState.PROTOCOL_TRANSLATION -> {
                io("forceV4Egress") { setTunMode("pref:PROTOCOL_TRANSLATION") }
            }

            PersistentState.DEFAULT_DNS_SERVER -> {
                resetBootstrapDnsHealthMonitor(dismissNotification = true)
                io("defaultDnsServer") {
                    logd(
                        "default transport server changed, change: ${persistentState.defaultDnsUrl}"
                    )
                    if (!isDefaultDnsNone()) {
                        vpnAdapter?.addDefaultTransport(
                            persistentState.defaultDnsUrl,
                            cause = "pref:DEFAULT_DNS_SERVER"
                        )
                    } else {
                        setNetworkAndDefaultDnsIfNeeded(
                            forceUpdate = true,
                            cause = "pref:DEFAULT_DNS_SERVER"
                        )
                    }
                    resetBootstrapDnsHealthMonitor(dismissNotification = true)
                }
            }

            PersistentState.PCAP_MODE -> {
                io("pcap") { setPcapMode() }
            }

            PersistentState.DNS_ALG -> {
                io("dnsAlg") { updateDnsAlg("pref:DNS_ALG") }
            }

            PersistentState.SPLIT_DNS -> {
                io("splitDns") { updateDnsAlg("pref:SPLIT_DNS") }
            }

            PersistentState.PRIVATE_IPS -> {
                // restart vpn to enable/disable route lan traffic
                val reason = "routeLanTraffic: ${persistentState.privateIps}"
                requestVpnRestart(reason)
            }

            PersistentState.EXCLUDE_CARRIER_IPS -> {
                // restart vpn to add/remove the carrier ip routes
                val reason = "excludeCarrierIps: ${persistentState.excludeCarrierIps}"
                requestVpnRestart(reason)
            }

            PersistentState.ALLOW_BYPASS -> {
                // restart vpn to allow/disallow apps to bypass the tunnel
                val reason = "allowBypass: ${persistentState.allowBypass}"
                requestVpnRestart(reason)
            }

            PersistentState.RETHINK_IN_RETHINK -> {
                // restart vpn to allow/disallow rethink traffic in rethink
                io("routeRethinkInRethink") {
                    val reason = "routeRethinkInRethink: ${persistentState.routeRethinkInRethink}"
                    requestVpnRestart(reason)
                    vpnAdapter?.notifyLoopback()
                    setNetworkAndDefaultDnsIfNeeded(forceUpdate = true, cause = "pref:rinr")
                }
            }

            PersistentState.CONNECTIVITY_CHECKS,
            PersistentState.PERFORM_AUTO_NETWORK_CONNECTIVITY_CHECKS -> {
                Logger.i(
                    LOG_TAG_VPN,
                    "connectivity checks changed, enabled=${persistentState.connectivityChecks}, auto=${persistentState.performAutoNetworkConnectivityChecks}"
                )
                if (!persistentState.connectivityChecks) {
                    resetBootstrapDnsHealthMonitor(dismissNotification = true)
                }
                io("connectivityChecks") { notifyConnectionMonitor() }
            }

            PersistentState.NOTIFICATION_PERMISSION -> {
                if (persistentState.shouldRequestNotificationPermission) {
                    Logger.i(LOG_TAG_VPN, "notification permission allowed, show notification")
                    notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder())
                } else {
                    // no-op
                }
            }

            PersistentState.LOCAL_LOGS,
            PersistentState.SHOW_NOTIFICATION_TRAFFIC_STATS -> {
                if (!vpnStopRequested.get() && isForegroundPromoted.get() && !isAppRunningOnTv()) {
                    notifTrafficRefreshPending.set(false)
                    lastActivityNotifUpdateMs.set(elapsedRealtime())
                    notificationManager.notifySafely(
                        SERVICE_ID,
                        updateNotificationBuilder(ensureChannel = false)
                    )
                }
            }

            PersistentState.EXCLUDE_APPS_IN_PROXY -> {
                // restart vpn to exclude apps if either proxy or dns proxy is enabled
                if (appConfig.isProxyEnabled() || appConfig.isDnsProxyActive()) {
                    val reason = "excludeAppsInProxy: ${persistentState.excludeAppsInProxy}"
                    requestVpnRestart(reason)
                } else {
                    // no-op, no need to restart vpn as no proxy/dns proxy is enabled
                }
            }

            PersistentState.ANTI_CENSORSHIP_TYPE -> {
                io("antiCensorship") {
                    setDialStrategy()
                }
            }

            PersistentState.RETRY_STRATEGY -> {
                io("retryStrategy") {
                    setDialStrategy()
                }
            }
            PersistentState.ENDPOINT_INDEPENDENCE -> {
                io("endpointIndependence") {
                    setTransparency()
                }
            }
            PersistentState.TCP_KEEP_ALIVE -> {
                io("tcpKeepAlive") {
                    setDialStrategy()
                }
            }
            PersistentState.USE_SYSTEM_DNS_FOR_UNDELEGATED_DOMAINS -> {
                io("useSystemDnsForUndelegatedDomains") {
                    undelegatedDomains()
                }
            }
            PersistentState.NETWORK_ENGINE_EXPERIMENTAL -> {
                io("networkEngineExperimental") {
                    setExperimentalWireGuardSettings(persistentState.nwEngExperimentalFeatures)
                }
            }
            PersistentState.USE_RPN -> {
                io("rpnUpdated") {
                    //handleRpnProxies()
                }
            }
            PersistentState.RPN_MODE -> {
                io("rpnMode") {
                    //setRpnAutoMode()
                }
            }
            PersistentState.DIAL_TIMEOUT_SEC -> {
                io("tunTimeout") {
                    setDialStrategy()
                }
            }
            PersistentState.AUTO_DIALS_PARALLEL -> {
                io("autoDialsParallel") {
                    setAutoDialsParallel()
                }
            }
            PersistentState.STALL_ON_NO_NETWORK -> {
                io("stallOnNoNetwork") {
                    notifyConnectionMonitor()
                }
                val reason = "stallOnNoNetwork: ${persistentState.stallOnNoNetwork}"
                requestVpnRestart(reason)
            }
            PersistentState.TUN_NETWORK_POLICY -> {
                io("tunNetworkPolicy") {
                    // notify connection monitor to update the network policy
                    Logger.i(LOG_TAG_VPN, "tun network policy changed, notify connection monitor")
                    connectionMonitor.onPolicyChanged()
                }
            }
            PersistentState.USE_MAX_MTU -> {
                io("useMaxMtu") {
                    val newMtu = if (persistentState.useMaxMtu && !persistentState.routeRethinkInRethink) {
                        MAX_MTU
                    } else {
                        mtu()
                    }
                    Logger.i(LOG_TAG_VPN, "use max mtu changed, new mtu: $newMtu")
                    val reason = "useMaxMtu: ${persistentState.useMaxMtu}"
                    requestVpnRestart(reason)
                }
            }
            PersistentState.SET_VPN_BUILDER_TO_METERED -> {
                io("setVpnBuilderToMetered") {
                    Logger.i(LOG_TAG_VPN, "set vpn builder to metered: ${persistentState.setVpnBuilderToMetered}")
                    val reason = "setVpnBuilderToMetered: ${persistentState.setVpnBuilderToMetered}"
                    requestVpnRestart(reason)
                }
            }
            PersistentState.CUSTOM_LAN_MODE_IPS_CHANGED -> {
                if (persistentState.customModeOrIpChanged) {
                    io("customIpsChanged") {
                        val reason = "customIpsChanged: ${System.currentTimeMillis()}"
                        requestVpnRestart(reason)
                    }
                } else {
                    // no-op
                }
            }

            PersistentState.FIREWALL_BUBBLE -> {
                if (isAtleastQ()) {
                    handleFirewallBubbleIfNeeded()
                }
            }

            PersistentState.ADV_SETTINGS_FORCE_PT_MODE_ID -> {
                io("forcePtMode") {
                    setTunMode("pref:FORCE_PT_MODE")
                }
            }

            PersistentState.FLOOD_WIREGUARD -> {
                io("floodWg") {
                    vpnAdapter?.setFloodWgMode()
                }
            }

            PersistentState.SOCKET_BUFFER_SIZE_BYTES -> {
                io("socBuf") {
                    setDialStrategy()
                }
            }

            PersistentState.GO_MAX_MEMORY -> {
                io("lowMem") {
                    vpnAdapter?.onLowMemory()
                }
            }
        }
    }

    private suspend fun setExperimentalWireGuardSettings(experimental: Boolean) {
        Logger.i(LOG_TAG_VPN, "set experimental wg settings: $experimental")
        vpnAdapter?.setExperimentalWireGuardSettings(experimental)
    }

    private suspend fun undelegatedDomains() {
        Logger.i(LOG_TAG_VPN, "use system dns for undelegated domains: ${persistentState.useSystemDnsForUndelegatedDomains}")
        vpnAdapter?.undelegatedDomains(persistentState.useSystemDnsForUndelegatedDomains)
    }

    private suspend fun setDialStrategy() {
        Logger.d(
            LOG_TAG_VPN,
            "set dial strategy: ${persistentState.dialStrategy}, retry: ${persistentState.retryStrategy}, tcpKeepAlive: ${persistentState.tcpKeepAlive}, timeout: ${persistentState.dialTimeoutSec}, socket buf size: ${persistentState.socketBufferSizeBytes}"
        )
        vpnAdapter?.setDialStrategy()
        vpnAdapter?.setAutoMode()
    }

    private suspend fun setAutoDialsParallel() {
        Logger.d(LOG_TAG_VPN, "set auto dials parallel: ${persistentState.autoDialsParallel}")
        vpnAdapter?.setAutoDialsParallel()
    }

    private suspend fun setTransparency() {
        Logger.d(LOG_TAG_VPN, "set endpoint independence: ${persistentState.endpointIndependence}")
        vpnAdapter?.setTransparency(persistentState.endpointIndependence)
    }

    private suspend fun setRDNS() {
        logd("set brave dns mode, local/remote")
        vpnAdapter?.setRDNS()
    }

    internal fun refreshDnsOnConfigUpdate() {
        io("dnsChange") {
            when (appConfig.getDnsType()) {
                AppConfig.DnsType.DOH -> {
                    addTransport("dnsConfigUpdate")
                }

                AppConfig.DnsType.DNSCRYPT -> {
                    addTransport("dnsConfigUpdate")
                }

                AppConfig.DnsType.DNS_PROXY -> {
                    val reason = "dnsProxy: ${appConfig.getSelectedDnsProxyDetails()?.id}"
                    requestVpnRestart(reason)
                    addTransport("dnsConfigUpdate")
                }

                AppConfig.DnsType.RETHINK_REMOTE -> {
                    addTransport("dnsConfigUpdate")
                }

                AppConfig.DnsType.SYSTEM_DNS -> {
                    setNetworkAndDefaultDnsIfNeeded(forceUpdate = true, cause = "dnsConfigUpdate")
                }

                AppConfig.DnsType.SMART_DNS -> {
                    vpnAdapter?.setPlusStrategy()
                }

                AppConfig.DnsType.DOT -> {
                    addTransport("dnsConfigUpdate")
                }

                AppConfig.DnsType.ODOH -> {
                    addTransport("dnsConfigUpdate")
                }
            }
        }
    }

    fun closeConnectionsIfNeeded(uid: Int, reason: String) { // can be invalid uid, in which case, no-op
        if (uid == INVALID_UID) return

        if (uid == UID_EVERYBODY) {
            // when the uid is everybody, close all the connections
            io("closeConn") { vpnAdapter?.closeConnections(emptyList(), isUid = false, reason) }
            return
        }

        // close conns can now be called with a list of uids / connIds
        val uid0 = listOf(FirewallManager.appId(uid, isPrimaryUser()).toString())
        io("closeConn") { vpnAdapter?.closeConnections(uid0, isUid = true, reason) }
    }

    fun closeConnectionsByUidDomain(uid: Int, ipAddress: String?, reason: String) {
        // can be invalid uid, in which case, no-op
        // no need to close all connections in case of empty domain, as it is not valid
        if (uid == INVALID_UID || ipAddress.isNullOrEmpty()) return

        io("closeUidIp") {
            val to = System.currentTimeMillis() - VpnController.uptimeMs()
            // can be empty when the conns already closed before ui calls this
            val cids = connTrackRepository.getConnIdByUidIpAddress(uid, ipAddress, to)
            if (cids.isEmpty()) {
                Logger.w(LOG_TAG_VPN, "no connections found for uid: $uid, domain: $ipAddress")
                return@io
            }
            vpnAdapter?.closeConnections(cids, isUid = false, reason)
            Logger.i(LOG_TAG_VPN, "close connections by uid: $uid, domain: $ipAddress, cids: $cids, reason: $reason")
        }
    }

    private suspend fun addTransport(cause: String = "unknown") {
        // TODO: no need to call addTransport in case of relay changes, which we are doing now
        logd("handle transport change ($cause)")
        vpnAdapter?.addTransport(cause)
    }

    @VisibleForTesting
    internal suspend fun handleIPProtoChanges() {
        Logger.i(LOG_TAG_VPN, "handle ip proto changes")
        // Always notify ConnectionMonitor when entering or leaving Auto so reachability probes
        // and tracked networks update, and onNetworkChange -> handleIpProtocolMismatch runs for non-Auto modes too.
        notifyConnectionMonitor()
        val reason = "ipProto: ${persistentState.internetProtocolType}"
        requestVpnRestart(reason)
        setTunMode("ipProto:${persistentState.internetProtocolType}")
    }

    private suspend fun handleProxyChange() {
        val tunProxyMode = appConfig.getTunProxyMode()
        val proxy = AppConfig.ProxyProvider.getProxyProvider(appConfig.getProxyProvider())
        Logger.i(LOG_TAG_VPN, "handle proxy change, proxy: $proxy, mode: $tunProxyMode")
        when (proxy) {
            AppConfig.ProxyProvider.NONE -> {
                // no-op
            }

            AppConfig.ProxyProvider.TCP -> {
                //vpnAdapter?.setTcpProxy()
            }

            AppConfig.ProxyProvider.WIREGUARD -> {
                // no need to set proxy for wireguard, as WireguardManager handles it
            }

            AppConfig.ProxyProvider.ORBOT -> {
                // update orbot config, its treated as SOCKS5 or HTTP proxy internally;
                // orbot proxy requires app to be excluded from vpn, so restart vpn
                handleOrbotChange()
            }

            AppConfig.ProxyProvider.CUSTOM -> {
                // custom provider is the http proxy; custom socks5 has its own flag, see
                // handleCustomSocks5Change. the proxy app may need to be excluded from vpn,
                // so restart vpn
                handleCustomHttpChange()
            }
        }
    }

    // quick on/off toggles each launch this; the flag is read under the lock so that
    // whichever call runs last applies the final state, whatever order they finish in
    private suspend fun handleCustomSocks5Change() {
        socks5Mutex.withLock {
            val enabled = appConfig.isCustomSocks5Enabled()
            Logger.i(LOG_TAG_VPN, "handle custom socks5 change, enabled? $enabled")
            val ep = appConfig.getSocks5ProxyDetails()
            val desiredFwdr =
                if (enabled && !isLockdown() && isExcludeProxyApp(ep?.proxyAppName)) {
                    ep?.proxyAppName
                } else {
                    null
                }
            if (desiredFwdr != lastExcludedS5Forwarder) {
                requestVpnRestart(
                    "customSocks5: $enabled, ${ep?.proxyIP}:${ep?.proxyPort}, fwdr: ${ep?.proxyAppName}"
                )
            }
            if (enabled) {
                vpnAdapter?.readdSocks5Proxy()
            } else {
                vpnAdapter?.removeCustomSocks5Proxy()
            }
        }
    }

    // quick on/off toggles each launch this; the flag is read under the lock so that
    // whichever call runs last applies the final state, whatever order they finish in
    private suspend fun handleCustomHttpChange() {
        httpMutex.withLock {
            val enabled = appConfig.isCustomHttpProxyEnabled()
            Logger.i(LOG_TAG_VPN, "handle custom http change, enabled? $enabled")
            val ep = appConfig.getHttpProxyDetails()
            val desiredFwdr =
                if (enabled && !isLockdown() && isExcludeProxyApp(ep?.proxyAppName)) {
                    ep?.proxyAppName
                } else {
                    null
                }
            if (desiredFwdr != lastExcludedHttpForwarder) {
                val displayEndpoint =
                    ep?.let { CustomProxyHelper.redactHttpEndpointDisplay(it).ifBlank { "<redacted>" } }
                requestVpnRestart(
                    "customHttp: $enabled, $displayEndpoint, fwdr: ${ep?.proxyAppName}"
                )
            }
            if (enabled) {
                vpnAdapter?.readdHttpProxy()
            } else {
                vpnAdapter?.removeCustomHttpProxy()
            }
        }
    }

    // quick on/off toggles each launch this; the flag is read under the lock so that
    // whichever call runs last applies the final state, whatever order they finish in
    private suspend fun handleOrbotChange() {
        orbotMutex.withLock {
            val enabled = appConfig.isOrbotProxyEnabled()
            val type = appConfig.getOrbotProxyType()
            val state = enabled to type
            if (lastHandledOrbotState == state) {
                logd("skip duplicate handleOrbotChange for $state")
                return@withLock
            }
            lastHandledOrbotState = state
            Logger.i(LOG_TAG_VPN, "handle orbot change, enabled? $enabled, type: $type")
            val desiredFwdr =
                if (enabled && !isLockdown() && isExcludeProxyApp(getString(R.string.orbot))) {
                    OrbotHelper.ORBOT_PACKAGE_NAME
                } else {
                    null
                }
            if (desiredFwdr != lastExcludedOrbotForwarder) {
                requestVpnRestart("orbot: $enabled, type: $type")
            }
            if (enabled) {
                vpnAdapter?.readdOrbotProxy()
            } else {
                vpnAdapter?.removeOrbotProxy()
            }
        }
    }

    private fun spawnLocalBlocklistStampUpdate() {
        if (isPlayStoreFlavour()) return

        io("dnsStampUpdate") { vpnAdapter?.setRDNSStamp() }
    }

    // invoked on pref / probe-ip changes, so that the connection monitor can
    // re-initiate the connectivity checks
    fun notifyConnectionMonitor(enforcePolicyChange: Boolean = false) {
        if (enforcePolicyChange) {
            connectionMonitor.onPolicyChanged()
        } else {
            connectionMonitor.onUserPreferenceChanged()
        }
    }

    private suspend fun updateDnsAlg(cause: String = "unknown") {
        vpnAdapter?.setDnsAlg(cause)
    }

    fun signalStopService(reason: String, userInitiated: Boolean = true) {
        if (!userInitiated) notifyUserOnVpnFailure()
        val stopGen = startGeneration.get()
        val stopStartId = latestStartId
        vpnStopRequested.set(true)
        activeStartJob.getAndSet(null)?.cancel()
        val coroutineTag = reason.substringBefore(':').trim().take(40).ifEmpty { "stopVpn" }
        io(coroutineTag) {
            stopVpnAndService(reason, userInitiated, stopGen, stopStartId)
        }
    }

    // suspending variant for callers that must not race the teardown (restore)
    suspend fun signalStopServiceAwait(reason: String, userInitiated: Boolean = true) {
        if (!userInitiated) notifyUserOnVpnFailure()
        val stopGen = startGeneration.get()
        val stopStartId = latestStartId
        vpnStopRequested.set(true)
        activeStartJob.getAndSet(null)?.cancel()
        stopVpnAndService(reason, userInitiated, stopGen, stopStartId)
    }

    private suspend fun stopVpnAndService(
        reason: String,
        userInitiated: Boolean,
        stopGen: Long,
        stopStartId: Int
    ) {
        try {
            if (!isAppRunningOnTv() && startGeneration.get() == stopGen) {
                try {
                    // freeze the in-flight bucket's percentiles; timeout-capped
                    // and best-effort
                    trafficStatsAggregator.stopWithFinalDrain()
                } catch (e: Exception) {
                    Logger.w(LOG_TAG_VPN, "trafficPulseStop failed: ${e.message}")
                }
                if (startGeneration.get() != stopGen) {
                    try {
                        trafficStatsAggregator.start(applicationContext, screenInteractive = isUserPresent)
                    } catch (e: Exception) {
                        Logger.w(LOG_TAG_VPN, "traffic sampler restart failed: ${e.message}")
                    }
                }
            }
            val hadTunnel = vpnAdapter?.hasTunnel() == true
            stopVpnAdapter(expectedGen = stopGen, cause = "stopVpn:$reason")
            if (startGeneration.get() == stopGen) {
                val vpnEnabled = try {
                    persistentState.getVpnEnabled()
                } catch (_: Exception) {
                    false
                }
                val (msg, details) = formatVpnDestroyedEvent(reason, userInitiated, hadTunnel, vpnEnabled)
                eventLogger.logHigh(
                    EventType.VPN_STOP, msg,
                    EventSource.SERVICE, userAction = userInitiated, details = details
                )
            }
        } finally {
            if (startGeneration.get() == stopGen) {
                Logger.i(LOG_TAG_VPN, "stopped vpn adapter & service: $reason, $userInitiated")
                if (stopStartId > 0) {
                    stopSelf(stopStartId)
                } else {
                    stopSelf()
                }
            } else {
                Logger.i(LOG_TAG_VPN, "skipping stopSelf($stopStartId) for $reason; superseded by newer start")
            }
        }
    }

    private suspend fun stopVpnAdapter(
        expectedGen: Long? = null,
        cause: String = "stopVpn"
    ) =
        withContext(CoroutineName("stopVpn") + serializer) {
            if (expectedGen != null && startGeneration.get() != expectedGen) {
                Logger.i(LOG_TAG_VPN, "skipping stopVpnAdapter; superseded by newer start")
                return@withContext
            }
            clearRemoteServiceOnTeardown()
            lastExcludedS5Forwarder = null
            lastExcludedHttpForwarder = null
            lastExcludedOrbotForwarder = null
            lastHandledOrbotState = null
            val adapter = vpnAdapter
            if (adapter == null) {
                Logger.i(LOG_TAG_VPN, "vpn adapter already stopped")
                return@withContext
            }

            vpnAdapter = null
            adapter.closeTun(cause)
            if (!isAppRunningOnTv()) {
                trafficStatsAggregator.invalidateVpnInterface()
            }
            Logger.i(LOG_TAG_VPN, "stop vpn adapter")
        }

    @VisibleForTesting
    internal suspend fun restartVpnWithNewAppConfig(reason: String) {
        if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
            FlightRecorder.snapshot(
                reason = FlightRecorder.TriggerReason.VPN_RESTART,
                delayMs = 5_000L,
                detail = reason
            )
        }
        val ctx = this
        val bridge = this
        withContext(serializer) {
            logd("restart vpn with new app config")
            restartVpn(
                ctx,
                appConfig.newTunnelOptions(
                    bridge,
                    getFakeDns(),
                    calculatePtMode()
                ),
                reason
            )
        }
    }

    private suspend fun setPcapMode() {
        val pcapPath = appConfig.getPcapFilePath()
        Logger.i(LOG_TAG_VPN, "pcap mode enabled, path: $pcapPath")
        vpnAdapter?.setPcapMode(pcapPath)
    }

    /**
     * calculate ProtocolTranslationMode based on the actual underlying networks
     * and the user-selected internet protocol preference.
     *
     * when protocol translation is enabled:
     * - ipv4-only underlying network + ipv6 selected : PTMODEFORCE46
     * - ipv6-only underlying network + ipv4 selected : PTMODEFORCE64
     * - only one protocol (ipv4/ipv6) + auto / ipv4&ipv6 selected : PTMODEFORCE
     * - other cases : PTMODEAUTO
     *
     * In debug builds, any mode can be forced via advSettingForcePTModeId for testing.
     */
    private fun calculatePtMode(): AppConfig.ProtoTranslationMode {
        // override: allow forcing any PT mode for testing purposes
        if (DEBUG) {
            val forcedId = persistentState.advSettingForcePTModeId
            if (forcedId != -1) {
                val forced = AppConfig.ProtoTranslationMode.entries.firstOrNull { it.id == forcedId }
                if (forced != null) {
                    Logger.d(LOG_TAG_VPN, "calculatePtMode: debug override, chosen $forced")
                    return forced
                }
            }
        }

        if (!persistentState.protocolTranslationType) {
            return AppConfig.ProtoTranslationMode.PTMODEAUTO
        }

        val networks = underlyingNetworks
        val hasIpv4: Boolean
        val hasIpv6: Boolean

        if (networks == null) {
            // No network info yet; PTMODEAUTO is the safest until the first network event arrives
            Logger.d(LOG_TAG_VPN, "calculatePtMode: no underlying networks yet, chosen PTMODEAUTO")
            return AppConfig.ProtoTranslationMode.PTMODEAUTO
        }

        if (networks.useActive) {
            // setUnderlyingNetworks(null); use  active network.
            // iterate each protocol list and verify the entry matches cm.activeNetwork.
            val activeNetwork = activeNonVpnNetwork()
            if (activeNetwork == null) {
                // cm.activeNetwork not yet available; treat the first known network as active.
                // Pick the first network from whichever list is non-empty and check what
                // protocols that single network supports across both lists.
                val firstNet = networks.ipv4Net.firstOrNull()?.network
                    ?: networks.ipv6Net.firstOrNull()?.network
                hasIpv4 = firstNet != null && networks.ipv4Net.any { isNetworkSame(it.network, firstNet) }
                hasIpv6 = firstNet != null && networks.ipv6Net.any { isNetworkSame(it.network, firstNet) }
                Logger.d(LOG_TAG_VPN, "calculatePtMode(useActive): no active nw, using first nw ${firstNet?.networkHandle}: v4=$hasIpv4, v6=$hasIpv6")
            } else {
                hasIpv4 = networks.ipv4Net.any { isNetworkSame(it.network, activeNetwork) }
                hasIpv6 = networks.ipv6Net.any { isNetworkSame(it.network, activeNetwork) }
                Logger.d(LOG_TAG_VPN, "calculatePtMode(useActive): activeNw=${activeNetwork.networkHandle}, v4=$hasIpv4, v6=$hasIpv6")
            }
        } else {
            // All underlying networks are in use; any network providing a protocol counts.
            hasIpv4 = networks.ipv4Net.isNotEmpty()
            hasIpv6 = networks.ipv6Net.isNotEmpty()
            Logger.d(LOG_TAG_VPN, "calculatePtMode(allNws): v4=$hasIpv4, v6=$hasIpv6")
        }

        val selectedProto = appConfig.getInternetProtocol()

        val mode = when {
            // ipv4-only network but ipv6 traffic
            hasIpv4 && !hasIpv6 && selectedProto.isIPv6() -> AppConfig.ProtoTranslationMode.PTMODEFORCE46
            // ipv6-only network but ipv4 traffic
            hasIpv6 && !hasIpv4 && selectedProto.isIPv4() -> AppConfig.ProtoTranslationMode.PTMODEFORCE64
            // auto / dual-stack mode but network has only one: force translation as needed
            (selectedProto.isIPv46() || selectedProto == InternetProtocol.ALWAYSv46) && (!hasIpv4 || !hasIpv6) ->
                AppConfig.ProtoTranslationMode.PTMODEFORCE
            else -> AppConfig.ProtoTranslationMode.PTMODEAUTO
        }

        Logger.i(
            LOG_TAG_VPN,
            "calculatePtMode: useActive=${networks.useActive}, hasIpv4=$hasIpv4, hasIpv6=$hasIpv6, selectedProto=$selectedProto, chosen: $mode"
        )
        return mode
    }

    private fun setTunMode(cause: String = "unknown", logSuccess: Boolean = true) {
        val opts =
            appConfig.newTunnelOptions(
                this,
                getFakeDns(),
                calculatePtMode()
            )
        Logger.i(
            LOG_TAG_VPN,
            "set tun mode ($cause) with dns: ${opts.tunDnsMode}, firewall: ${opts.tunFirewallMode}, proxy: ${opts.tunProxyMode}, pt: ${opts.ptMode}"
        )
        vpnAdapter?.setTunMode(opts, cause, logSuccess)
    }


    private suspend fun restartVpn(
        ctx: Context,
        opts: AppConfig.TunnelOptions,
        why: String,
        startDetails: String? = null
    ) =
        withContext(CoroutineName(why) + serializer) {
            val restartStartMs = elapsedRealtime()
            if (vpnStopRequested.get()) {
                Logger.i(LOG_TAG_VPN, "$why, skipping restart because service stop is pending")
                eventLogger.logLow(
                    EventType.VPN_RESTART,
                    "vpn restart skipped ($why)",
                    EventSource.SERVICE,
                    userAction = false,
                    details = "why=$why, reason=vpnStopRequested_entry"
                )
                return@withContext
            }
            if (!persistentState.getVpnEnabled()) {
                // when persistent-state "thinks" vpn is disabled, stop the service, especially when
                // we could be here via onStartCommand -> isNewVpn -> restartVpn while both,
                // vpn-service & conn-monitor exist & vpn-enabled state goes out of sync
                val hasTunnel = vpnAdapter?.hasTunnel()
                io("outOfSyncRestart") {
                    logAndToastIfNeeded("$why, stop-vpn(restartVpn), tracking vpn is out of sync", Log.ERROR)
                    signalStopService(
                        "outOfSyncRestart: why=$why, vpnEnabled=false, hasTunnel=$hasTunnel",
                        userInitiated = false
                    )
                }
                return@withContext
            }
            if (vpnAdapter != null && vpnAdapter?.hasTunnel() != true) {
                Logger.w(LOG_TAG_VPN, "$why, discarding disconnected vpn adapter before rebuilding")
                clearRemoteServiceOnTeardown()
                vpnAdapter?.closeTun("restartVpn:disconnectedAdapter:$why")
                vpnAdapter = null
            }
            try {
                Logger.i(
                    LOG_TAG_VPN,
                    "---------------------------RESTART-INIT----------------------------"
                )
                val nws = Networks(underlyingNetworks, overlayNetworks)
                val mtu = if (persistentState.useMaxMtu && !persistentState.routeRethinkInRethink) {
                    MAX_MTU
                } else {
                    mtu()
                }
                val nwMtu = mtu()
                // attempt seamless hand-off as described in VpnService.Builder.establish() docs
                // call unlink when the mode is relaxed.
                // In relaxed mode, if lockdown then tunnel will be restarted else only the
                // update will be called. Previously, in all other cases, unlink was invoked in
                // makeOrUpdateVpnAdapter(). only in this case, it had to be called before
                // establishVpn().
                // added temporarily for testing because some OnePlus devices remain stuck in
                // the "connection was refused" state. If this issue occurs in production, we
                // can ask users to switch to relaxed mode to verify whether it resolves it.
                //
                // switching to relaxed mode results in the following:
                // 1. unlink() is called before establishVpn() in lockdown mode (now common for all policies).
                // 2. tunFd is detached.
                // 3. dupTunFd is set to false in the tunnel.
                // 4. tunnel is restarted in lockdown mode or updated otherwise
                // update: only when the policy is set to relaxed the app is working as
                // expected, so always call unlink() before establishVpn() in lockdown mode
                // for all policies, making that behaviour common for all policies
                withContext(CoroutineName(why) + serializer) {
                    val lockdown = underlyingNetworks?.vpnLockdown ?: isLockdown()
                    if (lockdown) {
                        vpnAdapter?.unlink("restartVpn:$why")
                    }
                }
                val tunFd = establishVpn(nws, mtu)
                if (tunFd == null) {
                    if (vpnStopRequested.get()) {
                        Logger.i(LOG_TAG_VPN, "$why, aborting restart because service stop is pending")
                        eventLogger.logLow(
                            EventType.VPN_RESTART,
                            "vpn restart skipped ($why)",
                            EventSource.SERVICE,
                            userAction = false,
                            details = "why=$why, reason=vpnStopRequested_afterEstablish"
                        )
                        return@withContext
                    }
                    val cause = lastEstablishVpnError ?: "establishVpn returned null"
                    io("noTunRestart1") {
                        Logger.i(LOG_TAG_VPN, "-------------------------RESTART-ERR1----------------------")
                        logAndToastIfNeeded("$why, cannot restart-vpn, no tun-fd ($cause)", Log.ERROR)
                        signalStopService("noTunRestart1: why=$why, $cause", userInitiated = false)
                    }
                    return@withContext
                }

                val ok = try {
                    if (vpnStopRequested.get()) {
                        Logger.i(LOG_TAG_VPN, "$why, skipping adapter handoff because service stop is pending")
                        eventLogger.logLow(
                            EventType.VPN_RESTART,
                            "vpn restart skipped ($why)",
                            EventSource.SERVICE,
                            userAction = false,
                            details = "why=$why, reason=vpnStopRequested_beforeHandoff"
                        )
                        return@withContext
                    }
                    testFd.set(tunFd.fd) // save the fd for testing purposes
                    makeOrUpdateVpnAdapter(
                        ctx,
                        tunFd,
                        mtu,
                        nwMtu,
                        opts,
                        builderRoutes,
                        why
                    ) // builderRoutes set in establishVpn()
                } finally {
                    try {
                        tunFd.close()
                    } catch (e: IOException) {
                        Logger.e(LOG_TAG_VPN, "err closing tunFd after adapter handoff: ${e.message}", e)
                    }
                }
                if (!ok) {
                    if (vpnStopRequested.get()) {
                        Logger.i(LOG_TAG_VPN, "$why, aborting restart because service stop is pending")
                        eventLogger.logLow(
                            EventType.VPN_RESTART,
                            "vpn restart skipped ($why)",
                            EventSource.SERVICE,
                            userAction = false,
                            details = "why=$why, reason=vpnStopRequested_afterAdapter"
                        )
                        return@withContext
                    }
                    val cause = lastAdapterError ?: "makeOrUpdateVpnAdapter returned false"
                    io("noTunnelRestart2") {
                        Logger.i(LOG_TAG_VPN, "----------------------RESTART-ERR2----------------------")
                        logAndToastIfNeeded("$why, cannot restart-vpn, no vpn-adapter ($cause)", Log.ERROR)
                        signalStopService("noTunRestart2: why=$why, $cause", userInitiated = false)
                    }
                    return@withContext
                } else {
                    io("restarted") { logAndToastIfNeeded("$why, vpn restarted", Log.INFO) }
                }
                Logger.i(
                    LOG_TAG_VPN,
                    "---------------------------RESTART-OK----------------------------"
                )
                val policyName = VpnBuilderPolicy.fromOrdinalOrDefault(persistentState.vpnBuilderPolicy).vpnAdapterBehaviour.name
                val lockdown = underlyingNetworks?.vpnLockdown ?: isLockdown()
                val durationMs = elapsedRealtime() - restartStartMs
                if (startDetails != null) {
                    eventLogger.logLow(
                        EventType.VPN_START,
                        if (why == "startVpn") "start new vpn from onStartCommand"
                        else "recover missing vpn adapter from onStartCommand",
                        EventSource.VPN,
                        userAction = false,
                        details = "$startDetails, why=$why, action=$lastAdapterAction, policy=$policyName, lockdown=$lockdown, dupTunFd=${GoVpnAdapter.lastDupTunFd}, routes=v4:${builderRoutes.first}/v6:${builderRoutes.second}, mtu=$mtu, nwMtu=$nwMtu, fd=${testFd.get()}, durationMs=$durationMs"
                    )
                } else {
                    eventLogger.logMedium(
                        EventType.VPN_RESTART,
                        "vpn restarted ($why)",
                        EventSource.VPN,
                        userAction = false,
                        details = "why=$why, action=$lastAdapterAction, policy=$policyName, lockdown=$lockdown, dupTunFd=${GoVpnAdapter.lastDupTunFd}, routes=v4:${builderRoutes.first}/v6:${builderRoutes.second}, mtu=$mtu, nwMtu=$nwMtu, fd=${testFd.get()}, durationMs=$durationMs"
                    )
                }
                resetBootstrapDnsHealthMonitor(dismissNotification = true)

                notifyConnectionStateChangeIfNeeded()
                informVpnControllerForProtoChange(builderRoutes)
                io("remoteSvcRestart") { reconcileRemoteServiceWithNetwork() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.i(LOG_TAG_VPN, "----------------------RESTART-ERR0----------------------")
                Logger.e(LOG_TAG_VPN, "restart-vpn failed: ${e.message}", e)
                val err = "${e::class.java.simpleName}: ${e.message}"
                io("restartVpnError") {
                    logAndToastIfNeeded("$why, restart-vpn failed: ${e.message}", Log.ERROR)
                    signalStopService("restartVpnError: why=$why, $err", userInitiated = false)
                }
            }
        }

    private suspend fun logAndToastIfNeeded(msg: String, logLevel: Int = Log.WARN) {
        when (logLevel) {
            Log.WARN -> Logger.w(LOG_TAG_VPN, msg)
            Log.ERROR -> Logger.e(LOG_TAG_VPN, msg)
            Log.INFO -> Logger.i(LOG_TAG_VPN, msg)
            else -> Logger.d(LOG_TAG_VPN, msg)
        }
        uiCtx("toast") { if (DEBUG) showToastUiCentered(this, msg, Toast.LENGTH_LONG) }
    }

    private fun notifyConnectionStateChangeIfNeeded() {
        // Signal that the tunnel has been (re)established. This must fire in every brave
        // mode (DNS, Firewall, DNS+Firewall): this method is only ever called *after* a
        // successful adapter create/update (see restartVpn / updateTun), so by this point
        // VpnController.hasTunnel() is already true.
        //
        // Previously this was gated to Firewall mode only. As a result, in DNS and
        // DNS+Firewall mode the connection-status LiveData was never updated after the
        // tunnel came up, so observers relying on it (e.g. HomeScreenFragment's shimmer,
        // which stops only when hasTunnel() is true) were never re-evaluated until the
        // next onResume() — i.e. the home screen shimmer kept animating until the user
        // navigated away and back. See HomeScreenFragment.handleShimmer().
        VpnController.onConnectionStateChanged(State.WORKING)
    }

    private fun informVpnControllerForProtoChange(protos: Pair<Boolean, Boolean>) {
        // update the controller, which will update the UI (home screen btm sheet)
        VpnController.updateProtocol(protos)
    }

    fun hasTunnel(): Boolean {
        return vpnAdapter?.hasTunnel() == true && !vpnStopRequested.get()
    }

    fun isStartCommandInProgress(): Boolean {
        return activeStartJob.get()?.isActive == true
    }

    suspend fun refreshResolvers(cause: String = "unknown") {
        Logger.i(LOG_TAG_VPN, "refresh resolvers ($cause)")
        vpnAdapter?.refreshResolvers(cause)
    }

    suspend fun refreshProxies() {
        Logger.i(LOG_TAG_VPN, "refresh proxies")
        vpnAdapter?.refreshProxies()
    }

    private suspend fun makeOrUpdateVpnAdapter(
        ctx: Context,
        tunFd: ParcelFileDescriptor,
        mtu: Int,
        nwMtu: Int,
        opts: AppConfig.TunnelOptions,
        p: Pair<Boolean, Boolean>,
        why: String = "unknown"
    ): Boolean =
        withContext(CoroutineName("makeVpn") + serializer) {
            lastAdapterError = null
            lastAdapterAction = "unknown"
            val restartPolicy = VpnBuilderPolicy.fromOrdinalOrDefault(persistentState.vpnBuilderPolicy).vpnAdapterBehaviour
            val lockdown = underlyingNetworks?.vpnLockdown ?: isLockdown()
            val ok = true
            val noTun = false // should eventually call signalStopService(userInitiated=false)
            val protos = InternetProtocol.byProtos(p.first, p.second).value()
            // only for relaxed mode, the tunFd will be detached, earlier it was set to true
            // with a const FIRESTACK_MUST_DUP_TUNFD, see restartVpn() for more
            val firestackMustDupFd = restartPolicy != VpnBuilderPolicy.GoVpnAdapterBehaviour.PREFER_RESTART
            var fdTaken = false
            try {
                if (vpnStopRequested.get()) {
                    lastAdapterError = "stop requested"
                    return@withContext noTun
                }
                val prevDup = GoVpnAdapter.lastDupTunFd
                GoVpnAdapter.configureTunFdDuplication(firestackMustDupFd)
                if (prevDup != firestackMustDupFd) {
                    eventLogger.logLow(
                        EventType.TUN_UPDATE,
                        "dupTunFd changed",
                        EventSource.VPN,
                        userAction = false,
                        details = "why=$why, prev=$prevDup, next=$firestackMustDupFd, policy=${restartPolicy.name}"
                    )
                }
                // Delay detachFd() until immediately before handing the raw FD to Firestack so
                // any earlier Kotlin validation or state bailout closes tunFd via finally.
                val takeFd: () -> Long = {
                    fdTaken = true
                    if (firestackMustDupFd) {
                        tunFd.fd.toLong()
                    } else {
                        tunFd.detachFd().toLong()
                    }
                }

                val currentAdapter = vpnAdapter
                if (currentAdapter == null) {
                    // create a new vpn adapter
                    val ifaceAddresses = getAddresses()
                    GoVpnAdapter.setLogLevel(persistentState.goLoggerLevel.toInt(), includeFileTrace = persistentState.includeFileTrace)
                    Logger.i(LOG_TAG_VPN, "vpn-adapter doesn't exists, create one, tunFd: ${tunFd.fd}, lockdown: $lockdown, protos: $protos, ifaddr: $ifaceAddresses, opts: $opts, mtu: $mtu, nwMtu: $nwMtu")
                    vpnAdapter = GoVpnAdapter(ctx, vpnScope, ifaceAddresses, mtu, nwMtu, opts, takeFd) // may throw
                    vpnAdapter?.setOnRemoteServicesDiscardedListener { discardedKeys ->
                        onRemoteServicesDiscarded(discardedKeys)
                    }
                    Logger.d(LOG_TAG_VPN, "vpn-adapter created with ifaddr: $ifaceAddresses, protos: $protos")
                    lastAdapterAction = "createAdapter"
                    io("tunInit") {
                        vpnAdapter?.initResolverProxiesPcap(opts, cause = why)
                        setNetworkAndDefaultDnsIfNeeded(forceUpdate = true, cause = "createAdapter:$why")
                        resetBootstrapDnsHealthMonitor(dismissNotification = true)
                    }
                    io("rpnCheck") { checkForPlusSubscription() }
                    return@withContext ok
                } else {
                    if (!currentAdapter.hasTunnel()) {
                        Logger.w(LOG_TAG_VPN, "vpn-adapter disconnected before fd handoff")
                        lastAdapterError = "existing adapter disconnected before fd handoff"
                        return@withContext noTun
                    }
                    Logger.i(LOG_TAG_VPN, "vpn-adapter exists, tunFd: ${tunFd.fd}, policy: ${restartPolicy.name}, lockdown: $lockdown, protos: $protos, mtu: $mtu, nwMtu: $nwMtu")
                    when (restartPolicy) {
                        VpnBuilderPolicy.GoVpnAdapterBehaviour.NEVER_RESTART -> {
                            // in case, if vpn-adapter exists, update the existing vpn-adapter
                            if (!currentAdapter.updateLinkAndRoutes(mtu, nwMtu, protos, cause = why, takeTunFd = takeFd)) {
                                Logger.e(LOG_TAG_VPN, "err update vpn-adapter")
                                lastAdapterError =
                                    "${currentAdapter.lastTunnelError ?: "updateLinkAndRoutes returned false"} (policy=${restartPolicy.name}, lockdown=$lockdown)"
                                return@withContext noTun
                            }
                            lastAdapterAction = "updateLinkAndRoutes"
                        }

                        VpnBuilderPolicy.GoVpnAdapterBehaviour.PREFER_RESTART -> {
                            // if vpn-adapter exists, recreate vpn-adapter only on lockdown mode
                            if (lockdown) {
                                if (!currentAdapter.restartTunnel(mtu, nwMtu, protos, cause = why, takeTunFd = takeFd)) {
                                    Logger.e(LOG_TAG_VPN, "err recreate vpn-adapter")
                                    lastAdapterError =
                                        "${currentAdapter.lastTunnelError ?: "restartTunnel returned false"} (policy=${restartPolicy.name}, lockdown=$lockdown)"
                                    return@withContext noTun
                                }
                                lastAdapterAction = "restartTunnel"
                            } else {
                                if (!currentAdapter.updateLinkAndRoutes(mtu, nwMtu, protos, cause = why, takeTunFd = takeFd)) {
                                    Logger.e(LOG_TAG_VPN, "err update vpn-adapter")
                                    lastAdapterError =
                                        "${currentAdapter.lastTunnelError ?: "updateLinkAndRoutes returned false"} (policy=${restartPolicy.name}, lockdown=$lockdown)"
                                    return@withContext noTun
                                }
                                lastAdapterAction = "updateLinkAndRoutes"
                            }

                        }
                    }
                    setTunMode("restartVpn:$why", logSuccess = false)
                    return@withContext ok
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "err new vpn-adapter: ${e.message}", e)
                val op = if (vpnAdapter == null) "createAdapter" else "updateAdapter"
                lastAdapterError = "$op threw ${e::class.java.simpleName}: ${e.message} (policy=${restartPolicy.name}, lockdown=$lockdown)"
                return@withContext noTun
            } finally {
                try { // close the tunFd if Firestack duped it or never took ownership
                    if (firestackMustDupFd || !fdTaken) tunFd.close()
                } catch (e: IOException) {
                    Logger.e(LOG_TAG_VPN, "err closing tunFd: ${e.message}", e)
                }
            }
        }

    // TODO: #294 - Figure out a way to show users that the device is offline instead of status as
    // failing.
    suspend fun onNetworkDisconnected(networks: ConnectionMonitor.UnderlyingNetworks, forceRestart: Boolean = false) {
        resetBootstrapDnsHealthMonitor(dismissNotification = true)
        underlyingNetworks = networks
        underlyingNetworks?.vpnLockdown = isLockdown()
        recentlyLostObservedHandles.clear()
        publishObservedStateSnapshots()

        val underlyingNws = getUnderlays()
        withContext(Dispatchers.Main) {
            setUnderlyingNetworks(underlyingNws)
        }
        tunUnderlyingNetworks = underlyingNws?.joinToString()

        Logger.i(LOG_TAG_VPN, "$TAG; nw disconnect, restart vpn? $forceRestart")

        // if there is no changes, then already a disconnection restart happened, no need to
        // restart again, this will avoid unnecessary restarts
        // some cases, onLost is called multiple times, so avoid restarting
        if (!forceRestart) {
            // if forceRestart is false, then we are not restarting the vpn, so no need to set
            // network and default dns, as it is already set to empty before
            return
        }

        val reason = "nwDisconnect"
        requestVpnRestart(reason)
        eventLogger.logMedium(EventType.SYSTEM_EVENT, "network disconnected, restart vpn",
            EventSource.SERVICE, userAction = false, details = "networks: ${networks.ipv4Net.size + networks.ipv6Net.size}")
        // pause mobile-only and ssid-based wgs / rpn on no network off the serializer
        val connectEpoch = proxyConnectEpoch
        io("pauseOnNoNw") { pauseRestrictedProxiesOnDisconnect(connectEpoch) }
        setNetworkAndDefaultDnsIfNeeded(true, cause = "nwDisconnect")
        VpnController.onConnectionStateChanged(null)
    }

    override suspend fun onNetworkChange(networks: ConnectionMonitor.UnderlyingNetworks) {
        withContext(serializer) {
            val prev = underlyingNetworks
            // no need to handle nw change when last updated time is stale
            if ((prev?.lastUpdated ?: 0L) > networks.lastUpdated) {
                Logger.w(LOG_TAG_VPN, "onNetworkChange: ignoring stale network change, prev: ${prev?.lastUpdated}, new: ${networks.lastUpdated}")
                return@withContext
            }

            val prevSize = (prev?.ipv4Net?.size ?: 0) + (prev?.ipv6Net?.size ?: 0)
            val currSize = networks.ipv4Net.size + networks.ipv6Net.size
            // force restart if no networks before or after
            val forceRestart  = (prevSize == 0 && currSize > 0) || (prevSize > 0 && currSize == 0)
            if (forceRestart) {
                resetBootstrapDnsHealthMonitor(dismissNotification = true)
            }
            if (currSize > 0) {
                onNetworkConnected(networks, forceRestart)
            } else {
                onNetworkDisconnected(networks, forceRestart)
            }

            logOverlayConnectivityMismatchIfNeeded(networks)

            // underlying networks changed, re-run the proxy connectivity checks to
            // refresh the overlay network state (routes/mtu) for the new underlay
            refreshOverlayNetworks("nwChg")

            // Warn the user (once) when their selected IP protocol is unavailable on the
            // current underlying network(s); removes the notification when resolved.
            // Intentionally leaves onNetworkConnected/onNetworkDisconnected untouched.
            handleIpProtocolMismatch(networks)

            io("remoteSvcNw") { reconcileRemoteServiceWithNetwork() }
        }
    }

    override suspend fun onNetworkRegistrationFailed() = withContext(serializer) {
        val cause = connectionMonitor.lastRegistrationFailureReason
        Logger.i(LOG_TAG_VPN, "recd nw reg failed ($cause), stop vpn service with notification")
        signalStopService(
            if (cause.isNullOrBlank()) "nwRegFail" else "nwRegFail: $cause",
            userInitiated = false
        )
    }

    // log when the overlay claims a family but the underlay connectivity check (see
    // ConnectionMonitor#repopulateTrackedNetworks) produced no usable networks for it.
    // logged on state transition only to avoid spamming the event log
    private fun logOverlayConnectivityMismatchIfNeeded(networks: ConnectionMonitor.UnderlyingNetworks) {
        val overlay = overlayNetworks
        val mismatch4 = overlay.has4 && !overlay.failOpen && networks.ipv4Net.isEmpty()
        val mismatch6 = overlay.has6 && !overlay.failOpen && networks.ipv6Net.isEmpty()
        val details = "overlay: $overlay, underlay v4: ${networks.ipv4Net.size}, v6: ${networks.ipv6Net.size}, useActive: ${networks.useActive}, lockdown: ${networks.vpnLockdown}"

        if (mismatch4 && !overlayMismatch4) {
            eventLogger.logMedium(
                EventType.NW_CONNECTIVITY_FAIL,
                "overlay claims ipv4 but connectivity check failed",
                EventSource.SERVICE,
                details = details
            )
        }
        if (mismatch6 && !overlayMismatch6) {
            eventLogger.logMedium(
                EventType.NW_CONNECTIVITY_FAIL,
                "overlay claims ipv6 but connectivity check failed",
                EventSource.SERVICE,
                details = details
            )
        }
        if (mismatch4 || mismatch6) {
            Logger.i(LOG_TAG_VPN, "$TAG overlay-uw mismatch, v4? $mismatch4, v6? $mismatch6, $details")
        }
        overlayMismatch4 = mismatch4
        overlayMismatch6 = mismatch6
    }

    override suspend fun maybeNetworkStall() {
        // these calls are not fool proof, just a mitigation mechanism
        // see if there is no flow call for 30 seconds and this is called, then restart the vpn
        val elapsed = elapsedRealtime()
        val lastRxTrafficTime = TunFlowManager.getLastRxTrafficTime()
        if (elapsed >= lastRxTrafficTime + DATA_STALL_THRESHOLD_MS) {
            while (true) {
                val prev = lastDiagsRestartMs.get()
                if (prev >= 0L && elapsed - prev < DIAGS_RESTART_COOLDOWN_MS) {
                    Logger.d(
                        LOG_TAG_VPN,
                        "diags; skipping duplicate stall restart within cooldown, elapsed: $elapsed, last: $prev"
                    )
                    return
                }
                if (lastDiagsRestartMs.compareAndSet(prev, elapsed)) break
            }
            val stallMs = elapsed - lastRxTrafficTime
            Logger.w(LOG_TAG_VPN, "diags; no flow call for 30 seconds, restarting vpn, last: $lastRxTrafficTime, stallMs: $stallMs")
            val reason = "diags ${elapsed/(10*1000L)}" // restart once in a given 10 sec interval
            if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
                FlightRecorder.snapshot(
                    reason = FlightRecorder.TriggerReason.DATA_STALL,
                    delayMs = 0L,
                    detail = reason
                )
            }
            eventLogger.logMedium(
                EventType.VPN_RESTART,
                "diags stall detected",
                EventSource.SERVICE,
                userAction = false,
                details = "reason=$reason, stallMs=$stallMs, lastRxMs=$lastRxTrafficTime, elapsedMs=$elapsed"
            )
            requestVpnRestart(reason)
        } else {
            Logger.d(LOG_TAG_VPN, "diags; flow call recd, no restart needed, last: $lastRxTrafficTime")
        }
    }

    // Lightweight, independent tracking of raw network lifecycle events delivered by
    // NetworkLifecycleObserver. Intentionally does NOT trigger any VPN orchestration
    // here (that is ConnectionMonitor's responsibility); this is a passive observer.
    private fun activeNonVpnNetwork(): Network? {
        if (!::cm.isInitialized) return null
        val active = cm.safeActiveNetwork() ?: return null
        val cap = cm.safeGetNetworkCapabilities(active)
        return if (cap?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) null else active
    }

    override fun onNetworkEvent(
        network: Network,
        eventType: NetworkLifecycleObserver.EventType,
        ssid: String?
    ) {
        Logger.i(
            LOG_TAG_VPN,
            "nw lifecycle; ${eventType.name}, netId: ${ConnectionMonitor.netId(network.networkHandle)}, ssid: $ssid"
        )
        // Drive proxy refresh/pause/resume/re-add directly from the observer event.
        // Link-property changes (DNS, addresses) don't affect transport type or SSID --
        // the only two inputs the refresh logic consumes -- so skip them to avoid
        // redundant adapter work on every link-property callback.
        if (eventType == NetworkLifecycleObserver.EventType.LINK_PROPERTY_CHANGE) return
        // Apply observed-network updates directly on the single-threaded serializer in
        // strict callback arrival order, then coalesce proxy pause/resume onto IO.
        vpnScope.launch(CoroutineName("nwLifecycleState") + serializer) {
            val changed = updateObservedNetworks(network, eventType, ssid)
            if (changed) {
                observedNetworks = rearrangeObservedNetworks(observedNetworks)
            }
            publishObservedStateSnapshots()
            if (!changed) return@launch
            lastObserverEventType = eventType
            if (eventType != NetworkLifecycleObserver.EventType.NETWORK_LOST) {
                proxyConnectEpoch++
            }
            if (observerProxySyncPending.compareAndSet(false, true)) {
                io("nwLifecycle") {
                    refreshOrPauseOrResumeOrReAddProxiesFromObserver()
                }
            }
        }
    }

    private fun getUnderlays(): Array<Network>? {
        val networks = underlyingNetworks
        val failOpen = !persistentState.stallOnNoNetwork
        val setNullOnVpnLockdown = false
        // always check lockdown from isLockdown() as it is the original source of truth
        val currentlyLockdown = isLockdown()
        val mustSetNullOnVpnLockdown = currentlyLockdown && setNullOnVpnLockdown
        if (networks == null) {
            Logger.w(LOG_TAG_VPN, "getUnderlays: null nws; fail-open? $failOpen, must-set-null? $mustSetNullOnVpnLockdown, lockdown? $currentlyLockdown")
            return if (failOpen || mustSetNullOnVpnLockdown) { // failing open on no nw / lockdown
                null // use whichever network is active, whenever it becomes active
            } else {
                emptyArray() // deny all traffic; fail closed
            }
        }

        // underlying networks is set to null, which prompts Android to set it to whatever is
        // the current active network. Later, ConnectionMonitor#onVpnStarted, depending on user
        // chosen preferences, sets appropriate underlying network/s.

        // add ipv4/ipv6 networks to the tunnel
        val allNetworks = networks.ipv4Net.map { it.network } + networks.ipv6Net.map { it.network }
        // remove duplicates, as the same network can be both ipv4 and ipv6
        val distinctNetworks = allNetworks.distinctBy { it.networkHandle }
        val hasUnderlyingNetwork = distinctNetworks.isNotEmpty()
        val underlays = if (hasUnderlyingNetwork) {
            if (networks.useActive) {
                null // null denotes active network
            } else {
                distinctNetworks.toTypedArray() // use all networks
            }
        } else {
            // failing open on no nw / lockdown
            if (failOpen || mustSetNullOnVpnLockdown) {
                null // use whichever network is active, whenever it becomes active
            } else {
                emptyArray() // deny all traffic; fail closed
            }
        }

        Logger.i(
            LOG_TAG_VPN,
            "getUnderlays: use active? ${networks.useActive}; fail-open? $failOpen; null on lockdown? $mustSetNullOnVpnLockdown; networks: ${underlays?.size}; null-underlay? ${underlays == null}"
        )
        if (!hasUnderlyingNetwork) {
            Logger.w(LOG_TAG_VPN, "getUnderlays: no underlying networks found")
        } else {
            underlays?.forEach {
                Logger.i(
                    LOG_TAG_VPN,
                    "getUnderlays: network: ${it.networkHandle}, netId: ${netid(it.networkHandle)}"
                )
            }
        }
        return underlays
    }

    suspend fun onNetworkConnected(networks: ConnectionMonitor.UnderlyingNetworks, forceRestart: Boolean = false) {
        val curnet = underlyingNetworks
        val out = interestingNetworkChanges(curnet, networks)
        val isRoutesChanged = hasRouteChangedInAutoMode(out)
        val isBoundNetworksChanged = out.netChanged
        val isMtuChanged = out.mtuChanged
        val isSsidChanged = out.ssidChanged
        if (isRoutesChanged || isBoundNetworksChanged || isMtuChanged) {
            resetBootstrapDnsHealthMonitor(dismissNotification = true)
        }
        underlyingNetworks = networks
        underlyingNetworks?.vpnLockdown = isLockdown()
        proxyConnectEpoch++
        if (recentlyLostObservedHandles.isNotEmpty()) {
            val currentHandles = HashSet<Long>(networks.ipv4Net.size + networks.ipv6Net.size)
            networks.ipv4Net.forEach { currentHandles.add(it.network.networkHandle) }
            networks.ipv6Net.forEach { currentHandles.add(it.network.networkHandle) }
            recentlyLostObservedHandles.retainAll(currentHandles)
            publishObservedStateSnapshots()
        }

        // always reset the system dns server ip of the active network with the tunnel
        setNetworkAndDefaultDnsIfNeeded(isRoutesChanged || isBoundNetworksChanged, cause = "nwConnect")

        val underlyingNws = getUnderlays()
        withContext(Dispatchers.Main) {
            setUnderlyingNetworks(underlyingNws)
        }
        tunUnderlyingNetworks = underlyingNws?.joinToString()
        var ipv4Ssid = ""
        var ipv6Ssid = ""
        networks.ipv4Net.forEach {
            ipv4Ssid = ipv4Ssid + it.network.networkHandle.toString() + "##" + (it.ssid.orEmpty())
        }
        networks.ipv6Net.forEach {
            ipv6Ssid = ipv6Ssid + it.network.networkHandle.toString() + "##" + (it.ssid.orEmpty())
        }

        logd("getNetworkSSID - onNetworkConnected: active: ${networks.activeSsid}, v4: $ipv4Ssid, v6: $ipv6Ssid")
        logd(
            "underlays: ${underlyingNws?.joinToString()}, forceRestart? $forceRestart mtu? $isMtuChanged(o:${curnet?.minMtu}, n:${networks.minMtu}), tun: ${tunMtu()}; routes? $isRoutesChanged, bound-nws? $isBoundNetworksChanged, stall? ${persistentState.stallOnNoNetwork}, updatedTs: ${networks.lastUpdated}"
        )

        // restart vpn if the routes or when mtu changes
        if (isMtuChanged || isRoutesChanged || forceRestart) {
            Logger.i(LOG_TAG_VPN, "$TAG; mtu/routes/force-restart,  restart vpn")
            ioCtx("nwConnect") {
                var reason = "mtu: ${curnet?.minMtu}/${networks.minMtu}, "
                reason += "r: $isRoutesChanged, "
                reason += "nws: ${curnet?.ipv4Net?.size}/${curnet?.ipv6Net?.size} > new: ${networks.ipv4Net.size}/${networks.ipv6Net.size} ($isBoundNetworksChanged), "
                reason += "force: $forceRestart, lock: ${curnet?.vpnLockdown}/${networks.vpnLockdown}, "
                reason += "nwConnect;"
                eventLogger.logLow(
                    EventType.SYSTEM_EVENT,
                    "network connected, restart vpn",
                    EventSource.SERVICE,
                    userAction = false,
                    details = "routesChanged=$isRoutesChanged, mtuChanged=$isMtuChanged, boundNetworksChanged=$isBoundNetworksChanged, ssidChanged=$isSsidChanged, forceRestart=$forceRestart, useActive=${networks.useActive}, lockdown=${networks.vpnLockdown}, v4=${networks.ipv4Net.size}, v6=${networks.ipv6Net.size}, mtu=${curnet?.minMtu}->${networks.minMtu}, reason=$reason"
                )
                requestVpnRestart(reason)
                // not needed as the refresh is done in go, TODO: remove below code later
                // only after set links and routes, wg can be refreshed
                // if (isRoutesChanged) {
                // Logger.v(LOG_TAG_VPN, "refresh wg after network change")
                // refreshProxies()
                // }
            }
        } else {
            // update the network mtu even though no restart is needed
            // can set multiple times, no issues
            vpnAdapter?.setLinkMtu(mtu())
            if (curnet?.useActive != networks.useActive || isBoundNetworksChanged) {
                // Underlying v4/v6 availability or useActive changed without triggering a full VPN restart
                // (e.g., leaving Auto restored a probe-dropped family, or switching networks
                // in IPv4/IPv6/ALWAYSv46 mode); refresh protocol translation mode on the tunnel.
                setTunMode("nwConnect(useActive=${networks.useActive},boundChg=$isBoundNetworksChanged)")
            }
        }

        // now the proxy need to be either paused/resumed/refreshed/readded
        // so no need to check for isRoutesChanged, even though the routes are same,
        // the bound networks have changed, so either of the above operations are needed
        // case: wireguard in mobile-only mode & ssid change in wifi for ssidEnabled wgs
        if (isBoundNetworksChanged || isSsidChanged) {
            // Workaround for WireGuard connection issues after network change
            // WireGuard may fail to connect to the server when the network changes.
            Logger.i(LOG_TAG_VPN, "$TAG ssid/bound-nws changed, refresh wg if needed")
            refreshOrPauseOrResumeOrReAddProxies("nwChange") // takes care of adding the proxies if missing in tun
            eventLogger.logLow(EventType.PROXY_REFRESH, "refresh/pause/resume/readd proxies",
                EventSource.SERVICE, userAction = false, "nwChange, $isBoundNetworksChanged, ssidChanged: $isSsidChanged, ssid: ${networks.activeSsid}, refresh/pause/resume/readd proxies")
        } else {
            io("reconcileProxyPause") { reconcileProxyPauseResume("nwConnect") }
        }

        underlyingNetworks?.ipv4Net?.forEach {
            it.linkProperties?.linkAddresses?.forEach { ips ->
                Logger.i(
                    LOG_TAG_VPN,
                    "IPv4 link Address: ${ips.address.hostAddress}, prefix: ${ips.prefixLength}, flags: ${ips.flags}, scope: ${ips.scope}, all: $ips"
                )
            }
        }

        underlyingNetworks?.ipv6Net?.forEach {
            it.linkProperties?.linkAddresses?.forEach { ips ->
                Logger.i(
                    LOG_TAG_VPN,
                    "IPv6 link Address: ${ips.address.hostAddress}, prefix: ${ips.prefixLength}, flags: ${ips.flags}, scope: ${ips.scope}, all: $ips"
                )
            }
        }
    }

    fun tunMtu(): Int {
        return vpnAdapter?.tunMtu() ?: 0
    }

    private fun hasRouteChangedInAutoMode(out: NetworkChanges): Boolean {
        // no need to check for routes if the app is not set in auto mode
        if (!appConfig.getInternetProtocol().isIPv46()) {
            return false
        }
        return out.routesChanged
    }

    data class NetworkChanges(
        val routesChanged: Boolean = true,
        val netChanged: Boolean = true,
        val mtuChanged: Boolean = true,
        val ssidChanged: Boolean = true,
        val reason: String = ""
    )

    private fun interestingNetworkChanges(
        old: ConnectionMonitor.UnderlyingNetworks? = underlyingNetworks,
        _new: ConnectionMonitor.UnderlyingNetworks? = null,
        aux: OverlayNetworks = overlayNetworks
    ): NetworkChanges {
        var new = _new
        // when old and new are null, no changes
        if (old == null && new == null) {
            logd("tun: old and new nws are null")
            return NetworkChanges(routesChanged = false, netChanged = false, mtuChanged = false)
        }
        // no old routes to compare with, return true
        if (old == null) {
            logd("tun: old nw is null, new nw: $new")
            return NetworkChanges()
        }
        if (new == null) {
            // new is null, but old is not, then check for changes in aux networks
            logd("tun: new nw is null, using old nw: $old")
            new = old
        }

        val useMaxMtu = persistentState.useMaxMtu && !persistentState.routeRethinkInRethink
        val tunMtu = tunMtu()
        logd(
            "tun: useMaxMtu? $useMaxMtu tunMtu:$tunMtu; old: ${old.minMtu}, new: ${new.minMtu}; oldaux: ${overlayNetworks.mtu}, newaux: ${aux.mtu}"
        )

        // mark mtu changed if any tunMtu differs from min mtu of new underlying & overlay network
        val mtuChanged = !useMaxMtu && tunMtu != min(new.minMtu, aux.mtu)
        val mtuChangedReason = "max{$useMaxMtu} tun{$tunMtu} net[${old.minMtu}->${new.minMtu}] aux[${overlayNetworks.mtu}->${aux.mtu}] chg = !useMaxMtu && tunMtu != min(new.minMtu, aux.mtu)"

        // val auxHas4 = aux.has4 || aux.failOpen
        // val auxHas6 = aux.has6 || aux.failOpen

        val (builderHas4, builderHas6) = builderRoutes // current tunnel routes v4/v6?

        // when the nws are null from the connection monitor, then consider the builder routes
        // as the new routes

        var vpnHas4 = builderHas4
        var vpnHas6 = builderHas6
        if (RECONCILE_WITH_VPN_ROUTES) {
            vpnHas4 = new.vpnRoutes?.first ?: builderHas4
            vpnHas6 = new.vpnRoutes?.second ?: builderHas6
        }

        val n = Networks(new, aux)
        val (tunWants4, tunWants6) = determineRoutes(n)

        // old & new agree on activ capable of routing ipv4 or not
        val ok4 = builderHas4 == tunWants4 && builderHas4 == vpnHas4
        // old & new agree on activ capable of routing ipv6 or not
        val ok6 = builderHas6 == tunWants6 && builderHas6 == vpnHas6
        val routeChangeReason = "v4[b:$builderHas4,t:$tunWants4,v:$vpnHas4] v6[b:$builderHas6,t:$tunWants6,v:$vpnHas6], ok4? $ok4(b == t && b == v), ok6? $ok6(b == t && b == v), changed(!ok4 || !ok6)? {${!ok4 || !ok6}}"
        val routesChanged = !ok4 || !ok6

        logd("tun: has4: $builderHas4, wants4: $tunWants4, vpnHas4: $vpnHas4, has6: $builderHas6, wants6: $tunWants6, vpnHas6: $vpnHas6, routesChanged? $routesChanged")

        val useActiveChanged = old.useActive != new.useActive
        if (new.useActive) {
            activeNonVpnNetwork()?.let { activ ->
                // val tunWants4 = activHas4 && auxHas4
                // val tunWants6 = activHas6 && auxHas6
                val activHas4 = isNetworkSame(new.ipv4Net.firstOrNull()?.network, activ)
                val activHas6 = isNetworkSame(new.ipv6Net.firstOrNull()?.network, activ)
                val oldActivHas4 = isNetworkSame(old.ipv4Net.firstOrNull()?.network, activ)
                val oldActivHas6 = isNetworkSame(old.ipv6Net.firstOrNull()?.network, activ)
                val oldFirst4 = old.ipv4Net.firstOrNull()?.network
                val newFirst4 = new.ipv4Net.firstOrNull()?.network
                val oldFirst6 = old.ipv6Net.firstOrNull()?.network
                val newFirst6 = new.ipv6Net.firstOrNull()?.network
                val okActiv4 = oldActivHas4 == activHas4 && isNetworkSame(oldFirst4, newFirst4)
                val okActiv6 = oldActivHas6 == activHas6 && isNetworkSame(oldFirst6, newFirst6)
                val netChanged = useActiveChanged || !okActiv4 || !okActiv6
                val netChangedReason =
                    "useActive[$useActiveChanged] v4[o:$oldActivHas4,n:$activHas4,ok:$okActiv4] v6[o:$oldActivHas6,n:$activHas6,ok:$okActiv6] chg? $netChanged"

                val ssidChanged = old.activeSsid != new.activeSsid
                val ssidChangedReason = "[o:${old.activeSsid},n:${new.activeSsid}] chg?{$ssidChanged}"
                var reason = ""
                if (routesChanged) { reason += routeChangeReason }
                if (netChanged) { reason += netChangedReason }
                if (mtuChanged) { reason += mtuChangedReason }
                if (ssidChanged) { reason += ssidChangedReason }
                logd("tun: oldActiv4: $oldActivHas4, newActiv4: $activHas4, oldActiv6: $oldActivHas6, newActiv6: $activHas6, netChanged? $netChanged")
                logd("tun: oldActiveSsid: ${old.activeSsid}, newActiveSsid: ${new.activeSsid}, ssidChanged? $ssidChanged")
                // for active networks, changes in routes includes all possible network changes;
                return NetworkChanges(routesChanged, netChanged, mtuChanged, ssidChanged, reason)
            } // active network null or VPN, fallthrough to check list changes
        }
        val v4Changed =
            old.ipv4Net.map { it.network.networkHandle } != new.ipv4Net.map { it.network.networkHandle }
        val v6Changed =
            old.ipv6Net.map { it.network.networkHandle } != new.ipv6Net.map { it.network.networkHandle }
        val netChanged = useActiveChanged || v4Changed || v6Changed
        val netChangedReason =
            "useActive[$useActiveChanged] v4Chg[$v4Changed] v6Chg[$v6Changed], changed? {$netChanged}"

        val oldSsidFirst4 = old.ipv4Net.firstOrNull()?.ssid
        val newSsidFirst4 = new.ipv4Net.firstOrNull()?.ssid
        val oldSsidFirst6 = old.ipv6Net.firstOrNull()?.ssid
        val newSsidFirst6 = new.ipv6Net.firstOrNull()?.ssid
        val ssidChanged =
            oldSsidFirst4 != newSsidFirst4 ||
                oldSsidFirst6 != newSsidFirst6 ||
                old.activeSsid != new.activeSsid
        val ssidChangedReason =
            "v4[o:$oldSsidFirst4,n:$newSsidFirst4] v6[o:$oldSsidFirst6,n:$newSsidFirst6] a[o:${old.activeSsid},n:${new.activeSsid}] chg?{$ssidChanged}"

        logd("tun: v4Changed: $v4Changed, v6Changed: $v6Changed, useActiveChanged: $useActiveChanged, netChanged? $netChanged")
        logd("tun: oldSsidFirst4: $oldSsidFirst4, newSsidFirst4: $newSsidFirst4, oldSsidFirst6: $oldSsidFirst6, newSsidFirst6: $newSsidFirst6, ssidChanged? $ssidChanged")
        var reason = ""
        if (routesChanged) { reason += routeChangeReason }
        if (netChanged) { reason += netChangedReason }
        if (mtuChanged) { reason += mtuChangedReason }
        if (ssidChanged) { reason += ssidChangedReason }

        return NetworkChanges(routesChanged, netChanged, mtuChanged, ssidChanged, reason)
    }

    private suspend fun setNetworkAndDefaultDnsIfNeeded(
        forceUpdate: Boolean = false,
        cause: String = "unknown"
    ) {
        val ctx = this
        withContext(serializer) {
            val currNet = underlyingNetworks
            // get dns servers from the first network or active network
            val active = cm.safeActiveNetwork()
            val dnsServers: MutableSet<InetAddress> =
            if (cm.safeGetNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                Logger.i(LOG_TAG_VPN, "active network is vpn, so no need get dns servers")
                mutableSetOf()
            } else {
                val lp = cm.safeGetLinkProperties(active)
                // here dnsServers are validated with underlyingNetworks, so there may be a case
                // where v6 address is added when v6 network is not available
                // so, dnsServers will have both v4 and v6 addresses
                lp?.dnsServers?.toMutableSet() ?: mutableSetOf()
            }

            if (dnsServers.isEmpty()) {
                // first network is considered to be active network
                val ipv4 = currNet?.ipv4Net?.firstOrNull()
                val ipv6 = currNet?.ipv6Net?.firstOrNull()
                val dns4 = ipv4?.linkProperties?.dnsServers
                val dns6 = ipv6?.linkProperties?.dnsServers
                // if active network is not found in the list of networks, then use dns from
                // first network
                val dl = mutableSetOf<InetAddress>()
                // add all the dns servers from the first network, depending on the current
                // route, netstack will make use of the dns servers
                dns4?.let { dl.addAll(it) }
                dns6?.let { dl.addAll(it) }
                Logger.i(LOG_TAG_VPN, "dns servers for network: $dl")
                dnsServers.addAll(dl)
            } else {
                Logger.i(LOG_TAG_VPN, "dns servers for network: $dnsServers")
            }

            if (dnsServers.isEmpty()) {
                // TODO: send an alert/notification instead?
                Logger.w(LOG_TAG_VPN, "No system dns servers found")
                if (appConfig.isSystemDns()) {
                    // on null dns servers, show toast
                    ui {
                        showToastUiCentered(
                            ctx,
                            getString(R.string.system_dns_connection_failure),
                            Toast.LENGTH_LONG
                        )
                    }
                } else {
                    // no-op
                }
            }
            vpnScope.launch(CoroutineName("setSystemAndDefaultDns") + serializer) {
                // ref: kotlinlang.org/docs/equality.html#structural-equality
                val existing = prevDns
                val same = dnsServers == existing

                Logger.i(
                    LOG_TAG_VPN,
                    "dns: $dnsServers, existing: $existing, force: $forceUpdate, same? $same"
                )
                if (same && !forceUpdate) {
                    return@launch
                }
                if (vpnAdapter == null) {
                    prevDns = emptySet()
                    Logger.i(LOG_TAG_VPN, "setSystemAndDefaultDns: vpnAdapter is null, not setting system/default dns")
                    return@launch
                }
                try {
                    // publish snapshot only after a successful apply
                    val dns = dnsServers.map { it.hostAddress }
                    val isSysDnsSet = vpnAdapter?.setSystemDns(dns, "sysDns:$cause")
                    val needDefault = isDefaultDnsNone()
                    var defSet: Boolean? = false
                    // set default dns server for the tunnel if none is set
                    if (needDefault) {
                        val dnsCsv = dns.joinToString(",")
                        defSet = vpnAdapter?.addDefaultTransport(dnsCsv, "sysDns:$cause")
                    }
                    Logger.i(LOG_TAG_VPN, "setSystemAndDefaultDns ($cause): sys-dns set? $isSysDnsSet, def-set? $defSet/none? $needDefault")

                    // a failed required default-transport must not be snapshotted,
                    // else a later non-forced update would skip the retry
                    if (isSysDnsSet == true && (!needDefault || defSet == true)) {
                        prevDns = dnsServers.toSet()
                    }
                    resetBootstrapDnsHealthMonitor(dismissNotification = true)
                    val id = if (appConfig.isSmartDnsEnabled()) Backend.Plus else Backend.Preferred
                    val mainDnsStatus = vpnAdapter?.getDnsStatus(id)
                    val mainDnsOK = mainDnsStatus != null && mainDnsStatus != Backend.DEnd
                    Logger.i(LOG_TAG_VPN, "preferred/plus set? ${mainDnsOK}, if not set it again ($cause)")

                    if (!mainDnsOK) {
                        vpnAdapter?.addTransport("sysDnsRecover:$cause")
                    }
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_VPN, "setSystemAndDefaultDns ($cause) failed: ${e.message}", e)
                    eventLogger.logHigh(EventType.VPN_ERROR, "set system/default dns failed",
                        EventSource.VPN, userAction = false, details = "cause=$cause, err: ${e.message}")
                }
            }
        }
    }

    private fun isDefaultDnsNone(): Boolean {
        // if none is set then the url will either be empty or will not be one of the default dns
        return persistentState.defaultDnsUrl.isEmpty() ||
                !Constants.DEFAULT_DNS_LIST.any { it.url == persistentState.defaultDnsUrl }
    }

    private fun handleVpnLockdownStateAsync() {
        if (!syncLockdownState()) return

        Logger.i(LOG_TAG_VPN, "vpn lockdown mode change, restarting")
        io("lockdownSync") {
            val reason = "lockdown: ${VpnController.isVpnLockdown()}"
            requestVpnRestart(reason)
            vpnAdapter?.notifyLoopback()
        }
    }

    private fun syncLockdownState(): Boolean {
        if (!isAtleastQ()) return false

        val curr = isLockdownEnabled
        // cannot set the lockdown status while the vpn is being created, it will return false
        // until the vpn is created. so the sync will be done after the vpn is created
        // when the first flow call is made.
        val prev = isLockDownPrevious.get()

        if (curr == prev) {
            underlyingNetworks?.vpnLockdown = prev
            return false
        }

        val set = isLockDownPrevious.compareAndSet(prev, curr)
        if (set) {
            underlyingNetworks?.vpnLockdown = curr
        }
        return set
    }

    private fun notifyUserOnVpnFailure() {
        ui {
            val vibrationPattern = longArrayOf(1000) // Vibrate for one second.
            // Show revocation warning
            val builder: NotificationCompat.Builder
            if (isAtleastO()) {
                val name: CharSequence = getString(R.string.notif_channel_vpn_failure)
                val description = getString(R.string.notif_channel_desc_vpn_failure)
                val importance = NotificationManager.IMPORTANCE_HIGH
                val channel = NotificationChannel(WARNING_CHANNEL_ID, name, importance)
                channel.description = description
                channel.enableVibration(true)
                channel.vibrationPattern = vibrationPattern
                notificationManager.createNotificationChannel(channel)
                builder = NotificationCompat.Builder(this, WARNING_CHANNEL_ID)
            } else {
                builder = NotificationCompat.Builder(this, WARNING_CHANNEL_ID)
                builder.setVibrate(vibrationPattern)
            }

            val pendingIntent =
                Utilities.getActivityPendingIntent(
                    this,
                    Utilities.getMainActivityIntent(this),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    mutable = false
                )
            builder
                .setSmallIcon(R.drawable.ic_notification_icon)
                .setContentTitle(resources.getText(R.string.warning_title))
                // fixme: should the string need to be changed based on failure type?
                .setContentText(resources.getText(R.string.notification_content))
                .setContentIntent(pendingIntent)
                // Open the main UI if possible.
                .setAutoCancel(true)
            notificationManager.notifySafely(0, builder.build())
        }
    }

    /**
     * compares the user-selected protocols against the protocols actually present on the
     * current underlying network(s). mismatch can exist only for the (IPv4 / IPv6) modes.
     * when the chosen stack is absent from the network while the other one
     * is present (e.g. ipv4 selected on an ipv6-only network). The modes "Auto"
     * (IPv46) and "IPv4 & IPv6" (ALWAYSv46) adjust to whatever is reachable, so they
     * never count as a mismatch.
     */
    private fun isIpProtocolMismatch(networks: ConnectionMonitor.UnderlyingNetworks): Boolean {
        val hasV4 = networks.ipv4Net.isNotEmpty()
        val hasV6 = networks.ipv6Net.isNotEmpty()
        if (!hasV4 && !hasV6) return false
        return when (InternetProtocol.getInternetProtocol(persistentState.internetProtocolType)) {
            InternetProtocol.IPv4 -> !hasV4 && hasV6
            InternetProtocol.IPv6 -> !hasV6 && hasV4
            else -> false // IPv46 (Auto) & ALWAYSv46 (IPv4 & IPv6) adapt to available networks
        }
    }

    /**
     * Posts the protocol-mismatch warning once per mismatch and dismisses it the moment the
     * network recovers or the user switches modes. Uses [compareAndSet] so that the
     * back-to-back network-change callbacks never duplicate or flood the notification.
     */
    private fun handleIpProtocolMismatch(networks: ConnectionMonitor.UnderlyingNetworks) {
        if (isIpProtocolMismatch(networks)) {
            if (ipMismatchNotifShown.compareAndSet(false, true)) {
                Logger.i(
                    LOG_TAG_VPN,
                    "ip proto mismatch; selected: ${persistentState.internetProtocolType}, v4 nets: ${networks.ipv4Net.size}, v6 nets: ${networks.ipv6Net.size}"
                )
                showIpMismatchNotification()
            }
        } else if (ipMismatchNotifShown.compareAndSet(true, false)) {
            Logger.i(LOG_TAG_VPN, "ip proto mismatch resolved; removing notification")
            cancelIpMismatchNotification()
        }
    }

    private fun showIpMismatchNotification() {
        ui {
            // NOTIF_CHANNEL_ID_FIREWALL_ALERTS, make sure it exists on this path too.
            if (isAtleastO()) {
                val name: CharSequence = getString(R.string.notif_channel_vpn_failure)
                val channel = NotificationChannel(
                    NOTIF_CHANNEL_ID_FIREWALL_ALERTS, name, NotificationManager.IMPORTANCE_HIGH
                )
                channel.description = getString(R.string.notif_channel_desc_firewall_alerts)
                channel.enableVibration(true)
                channel.vibrationPattern = longArrayOf(1000)
                notificationManager.createNotificationChannel(channel)
            }

            // tapping the notification deep-links the user straight into TunnelSettingsActivity
            // (or TV Settings on Android TV) where they can switch to "IPv4 & IPv6" or "Auto".
            val intent = if (Utilities.isTvFlavour()) {
                Intent().apply {
                    setClassName(packageName, "com.celzero.bravedns.tv.ui.TvHomeActivity")
                    putExtra(NotificationHandlerActivity.EXTRA_RPN_ROUTE, "settings")
                }
            } else {
                Intent(this, TunnelSettingsActivity::class.java)
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                NOTIF_ACTION_MODE_IP_MISMATCH,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val content = getString(R.string.ip_mismatch_notification_content)
            val builder = NotificationCompat.Builder(this, NOTIF_CHANNEL_ID_FIREWALL_ALERTS)
                .setSmallIcon(R.drawable.ic_notification_icon)
                .setContentTitle(getString(R.string.ip_mismatch_notification_title))
                .setContentText(content)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
            builder.color = ContextCompat.getColor(this, getAccentColor(persistentState.theme))
            notificationManager.notifySafely(IP_MISMATCH_NOTIFICATION_ID, builder.build())
        }
    }

    private fun cancelIpMismatchNotification() {
        ui {
            try {
                notificationManager.cancel(IP_MISMATCH_NOTIFICATION_ID)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "err cancelling ip mismatch notification: ${e.message}")
            }
        }
    }

    private fun handleBootstrapDnsResponse(summary: DNSSummary?) {
        if (summary == null || isAppRunningOnTv() || vpnStopRequested.get()) return
        if (!persistentState.connectivityChecks || isDefaultDnsNone()) {
            if (bootstrapDnsHealthMonitor.reset()) {
                cancelBootstrapDnsUnreachableNotification()
            }
            return
        }

        when (val action = bootstrapDnsHealthMonitor.onDnsResponse(summary.id, summary.status, summary.cached)) {
            is BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity -> {
                bootstrapProbeJob = io("bootstrapProbe") { checkNonDnsConnectivityAndNotify(action) }
            }
            BootstrapDnsHealthMonitor.ResponseAction.DismissNotification -> {
                Logger.i(LOG_TAG_VPN, "bootstrap dns recovered; removing notification")
                bootstrapProbeJob?.cancel()
                bootstrapProbeJob = null
                cancelBootstrapDnsUnreachableNotification()
            }
            BootstrapDnsHealthMonitor.ResponseAction.None -> {}
        }
    }

    private suspend fun checkNonDnsConnectivityAndNotify(
        action: BootstrapDnsHealthMonitor.ResponseAction.ProbeConnectivity
    ) {
        var isOnlineWithoutDns = false
        try {
            if (vpnStopRequested.get() || isAppRunningOnTv() || !persistentState.connectivityChecks || isDefaultDnsNone()) {
                bootstrapDnsHealthMonitor.onProbeResult(action.generation, isOnlineWithoutDns = false)
                return
            }

            val nws = underlyingNetworks
            if (nws == null || nws.isActiveNetworkCaptive || (nws.ipv4Net.isEmpty() && nws.ipv6Net.isEmpty())) {
                bootstrapDnsHealthMonitor.onProbeResult(action.generation, isOnlineWithoutDns = false)
                return
            }

            isOnlineWithoutDns = probeNonDnsIpReachability(nws)
        } catch (e: CancellationException) {
            bootstrapDnsHealthMonitor.onProbeResult(action.generation, isOnlineWithoutDns = false)
            throw e
        } catch (e: Exception) {
            Logger.w(LOG_TAG_VPN, "bootstrap dns connectivity probe failed: ${e.message}")
            bootstrapDnsHealthMonitor.onProbeResult(action.generation, isOnlineWithoutDns = false)
            return
        }

        val outcome = bootstrapDnsHealthMonitor.onProbeResult(action.generation, isOnlineWithoutDns)
        if (outcome is BootstrapDnsHealthMonitor.ProbeAction.ShowNotification &&
            !vpnStopRequested.get() &&
            !isAppRunningOnTv() &&
            persistentState.connectivityChecks &&
            !isDefaultDnsNone()
        ) {
            val bootstrapName = resolveBootstrapDnsDisplayName()
            val lastStatus = Transaction.Status.fromId(action.lastStatus)
            Logger.w(
                LOG_TAG_VPN,
                "bootstrap dns unreachable ($bootstrapName); failures=${action.failureCount}, lastStatus=$lastStatus, non-dns probe ok"
            )
            eventLogger.logHigh(
                EventType.DNS_FAIL,
                "bootstrap dns unreachable",
                EventSource.DNS,
                userAction = false,
                details = "bootstrap=$bootstrapName, failures=${action.failureCount}, lastStatus=$lastStatus"
            )
            showBootstrapDnsUnreachableNotification(bootstrapName)
        }
    }

    private suspend fun probeNonDnsIpReachability(
        nws: ConnectionMonitor.UnderlyingNetworks
    ): Boolean {
        val proto = InternetProtocol.getInternetProtocol(persistentState.internetProtocolType)
        val useAuto = persistentState.performAutoNetworkConnectivityChecks

        if (proto != InternetProtocol.IPv6 &&
            probeNonDnsIpFamily(
                networks = nws.ipv4Net,
                ipsCsv = persistentState.pingv4Ips,
                fallbackIps = Constants.ip4probes,
                protocol = ConnectionMonitor.PROTOCOL_V4,
                useAuto = useAuto
            )
        ) {
            return true
        }

        if (proto != InternetProtocol.IPv4 &&
            probeNonDnsIpFamily(
                networks = nws.ipv6Net,
                ipsCsv = persistentState.pingv6Ips,
                fallbackIps = Constants.ip6probes,
                protocol = ConnectionMonitor.PROTOCOL_V6,
                useAuto = useAuto
            )
        ) {
            return true
        }

        return false
    }

    private suspend fun probeNonDnsIpFamily(
        networks: Collection<ConnectionMonitor.NetworkProperties>,
        ipsCsv: String,
        fallbackIps: List<String>,
        protocol: String,
        useAuto: Boolean
    ): Boolean {
        if (networks.isEmpty()) return false
        val ips =
            ipsCsv
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .ifEmpty { fallbackIps }
        for (prop in networks) {
            val ok =
                if (useAuto) {
                    ConnectivityCheckHelper.probeConnectivityInAutoMode(
                        nw = prop.network,
                        scheme = ConnectionMonitor.SCHEME_IP,
                        protocol = protocol,
                        ipOrUrl = ips,
                        useKotlinChecks = ConnectionMonitor.USE_KOTLIN_REACHABILITY_CHECKS
                    )
                } else {
                    ConnectivityCheckHelper.probeConnectivityInManualMode(
                        ipOrUrls = ips,
                        nw = prop.network,
                        useKotlinChecks = ConnectionMonitor.USE_KOTLIN_REACHABILITY_CHECKS
                    )
                }
            if (ok) return true
        }
        return false
    }

    private fun resolveBootstrapDnsDisplayName(): String {
        val url = persistentState.defaultDnsUrl
        if (url.isEmpty()) return Constants.DEFAULT_DNS_LIST[0].name
        return Constants.DEFAULT_DNS_LIST.firstOrNull { it.url == url }?.name ?: url
    }

    private fun showBootstrapDnsUnreachableNotification(bootstrapName: String) {
        ui {
            if (!bootstrapDnsHealthMonitor.isAlertActive() || vpnStopRequested.get() || isAppRunningOnTv()) {
                return@ui
            }
            if (!::notificationManager.isInitialized) return@ui

            if (isAtleastO()) {
                val name: CharSequence = getString(R.string.notif_channel_firewall_alerts)
                val channel = NotificationChannel(
                    NOTIF_CHANNEL_ID_FIREWALL_ALERTS,
                    name,
                    NotificationManager.IMPORTANCE_HIGH
                )
                channel.description = getString(R.string.notif_channel_desc_firewall_alerts)
                notificationManager.createNotificationChannel(channel)
            }

            val intent = Intent(this, NotificationHandlerActivity::class.java).apply {
                putExtra(
                    Constants.NOTIF_INTENT_EXTRA_BOOTSTRAP_DNS_NAME,
                    Constants.NOTIF_INTENT_EXTRA_BOOTSTRAP_DNS_VALUE
                )
            }
            val pendingIntent = Utilities.getActivityPendingIntent(
                this,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                mutable = false,
                requestCode = NOTIF_ACTION_MODE_BOOTSTRAP_DNS
            )

            val content = getString(R.string.bootstrap_dns_unreachable_notification_content, bootstrapName)
            val builder = NotificationCompat.Builder(this, NOTIF_CHANNEL_ID_FIREWALL_ALERTS)
                .setSmallIcon(R.drawable.ic_notification_icon)
                .setContentTitle(getString(R.string.bootstrap_dns_unreachable_notification_title))
                .setContentText(content)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
            builder.color = ContextCompat.getColor(this, getAccentColor(persistentState.theme))
            notificationManager.notifySafely(BOOTSTRAP_DNS_UNREACHABLE_NOTIFICATION_ID, builder.build())
        }
    }

    private fun cancelBootstrapDnsUnreachableNotification() {
        if (!::notificationManager.isInitialized) return
        val doCancel = {
            try {
                notificationManager.cancel(BOOTSTRAP_DNS_UNREACHABLE_NOTIFICATION_ID)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "err cancelling bootstrap dns notification: ${e.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            doCancel()
        } else {
            ui {
                if (!bootstrapDnsHealthMonitor.isAlertActive() || vpnStopRequested.get()) {
                    doCancel()
                }
            }
        }
    }

    private fun resetBootstrapDnsHealthMonitor(dismissNotification: Boolean) {
        bootstrapProbeJob?.cancel()
        bootstrapProbeJob = null
        val wasAlertShown = bootstrapDnsHealthMonitor.reset()
        if (dismissNotification && wasAlertShown) {
            cancelBootstrapDnsUnreachableNotification()
        }
    }

    override fun onDestroy() {
        // Dismiss the firewall bubble and tear down its observer.
        //
        // Lifecycle note: onDestroy() is called ONLY when the VPN is truly stopping
        // (via signalStopService -> stopSelf). Seamless restarts use establishVpn() for
        // hand-off and do NOT destroy the service, so the bubble stays alive across
        // restarts without any flicker. Therefore it is safe — and correct — to dismiss
        // the bubble here: this is the "VPN turned off" signal.
        //
        // The bubble is re-shown on the next VPN start via handleFirewallBubbleIfNeeded()
        // in onCreate(). When permissions are already granted, showBubble() posts the
        // backing notification with setSuppressNotification(true), so the bubble appears
        // silently (no shade entry, no heads-up).
        if (isAtleastQ()) {
            try {
                unobserveBubbleBlockedConns()
                BubbleHelper.dismissBubble(this)
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "Bubble cleanup on destroy error: ${e.message}")
            }
        }

        try {
            unregisterAccessibilityServiceState()
            unregisterUserPresentReceiver()
        } catch (e: IllegalArgumentException) {
            Logger.w(LOG_TAG_VPN, "Unregister receiver error: ${e.message}")
        }
        persistentState.setVpnEnabled(false)
        clearRemoteServiceOnTeardown()
        lastExcludedS5Forwarder = null
        lastExcludedHttpForwarder = null
        lastExcludedOrbotForwarder = null
        lastHandledOrbotState = null
        RemoteServiceFlowManager.setActiveLanPrefixes(emptyList())
        RemoteServiceFlowManager.markOrphanedActiveClosed()
        stopPauseTimer()
        // reset the underlying networks
        underlyingNetworks = null
        // reset the observer-tracked network set (observer is already stopped by now)
        observedNetworks = linkedSetOf()
        recentlyLostObservedHandles = linkedSetOf()
        publishObservedStateSnapshots()
        lastObserverEventType = NetworkLifecycleObserver.EventType.NETWORK_LOST
        observerProxySyncPending.set(false)

        // TunFlowManager is a singleton that outlives the service; clear its
        // conn-tracking state so the next VPN session doesn't inherit stale
        // active connections / closable cids / rx-traffic timer from this one
        TunFlowManager.clear()
        // same for TunDnsManager's fid -> dns-filter-decision cache
        TunDnsManager.clearTrackedDnsFilterReasons()

        unobserveOrbotStartStatus()
        unobserveAppInfos()
        unobserveDnsRelay()
        persistentState.sharedPreferences.unregisterOnSharedPreferenceChangeListener(this)

        // Unregister callbacks and diagnostics synchronously before cancelling vpnScope so
        // NetworkCallbacks and DiagnosticsManager's executor are never leaked on teardown.
        connectionMonitor.onVpnStop()
        networkLifecycleObserver.stop()
        GlobalProxyHandler.stop()
        wgProxyPingController.stopAll()
        VpnController.onVpnDestroyed()
        // stop the inapp billing handler if it exists
        //InAppBillingHandler.endConnection()
        isForegroundPromoted.set(false)
        notifTrafficRefreshPending.set(false)
        trafficNotifJob?.cancel()
        trafficNotifJob = null
        activityNotifJob?.cancel()
        activityNotifJob = null
        lastActivityNotifUpdateMs.set(0L)
        if (!isAppRunningOnTv()) {
            try {
                trafficStatsAggregator.stopNow()
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "traffic sampler stop failed: ${e.message}")
            }
        }
        try {
            val danglingAdapter = vpnAdapter
            vpnAdapter = null
            if (danglingAdapter != null) {
                appScope.launch(CoroutineName("vpnDestroyClose")) {
                    danglingAdapter.closeTun("onDestroy")
                }
            }
            activeStartJob.getAndSet(null)?.cancel()
            resetBootstrapDnsHealthMonitor(dismissNotification = true)
            cancelBootstrapDnsUnreachableNotification()
            observersRegistered.set(false)
            lastDiagsRestartMs.set(-1L)
            vpnRestartChannel.close()
            vpnScope.cancel("vpnDestroy")
            initializedCoFactories.forEach { factory ->
                try {
                    factory.close()
                } catch (_: Exception) { }
            }
            initializedCoFactories.clear()
            try {
                serializer.close()
            } catch (_: Exception) { }
        } catch (_: IllegalStateException) {
        } catch (_: CancellationException) {
        } catch (_: Exception) { }

        Logger.w(LOG_TAG_VPN, "Destroying VPN service")

        // Use STOP_FOREGROUND_REMOVE so the persistent VPN-active notification clears
        // when the service ends. STOP_FOREGROUND_DETACH only strips the service's
        // foreground status while leaving the notification visible — which causes
        // a stale "RethinkDNS protected" notification to linger after the user has
        // stopped the VPN, until the user manually swipes it away or the service is
        // re-created. REMOVE is the right semantics for "we're done, clean up."
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun startPauseTimer() {
        PauseTimer.start(PauseTimer.DEFAULT_PAUSE_TIME_MS)
    }

    private fun stopPauseTimer() {
        PauseTimer.stop()
    }

    fun increasePauseDuration(durationMs: Long) {
        PauseTimer.addDuration(durationMs)
    }

    fun decreasePauseDuration(durationMs: Long) {
        PauseTimer.subtractDuration(durationMs)
    }

    fun getPauseCountDownObserver(): MutableLiveData<Long> {
        return PauseTimer.getPauseCountDownObserver()
    }

    private fun isAppPaused(): Boolean {
        return VpnController.isAppPaused()
    }

    fun pauseApp() {
        startPauseTimer()
        handleVpnServiceOnAppStateChange()
        Logger.i(LOG_TAG_VPN, "App paused")
    }

    fun resumeApp() {
        stopPauseTimer()
        handleVpnServiceOnAppStateChange()
        Logger.i(LOG_TAG_VPN, "App resumed")
    }

    private fun handleVpnServiceOnAppStateChange() { // paused or resumed
        val reason = if (isAppPaused()) "pause" else "resume"
        requestVpnRestart(reason)
        ui { notificationManager.notifySafely(SERVICE_ID, updateNotificationBuilder()) }
    }

    // The VPN service and tun2socks must agree on the layout of the network.  By convention, we
    // assign the following values to the final byte of an address within a subnet.
    // Value of the final byte, to be substituted into the template.
    private enum class LanIp(private val value: Int) {
        GATEWAY(1),
        ROUTER(2),
        DNS(3);

        fun make(template: String): String {
            val format = String.format(Locale.ROOT, template, value)
            return HostName(format).toString()
        }

        // accepts ip template and port number, converts into address or host with port
        // introduced IPAddressString, as IPv6 is not well-formed after appending port number
        // with the formatted(String.format) ip
        fun make(template: String, port: Int): String {
            val format = String.format(Locale.ROOT, template, value)
            // Hostname() accepts IPAddress, port(Int) as parameters
            return try {
                HostName(IPAddressString(format).address, port).toString()
            } catch (e: Exception) {
                Logger.e(LOG_TAG_VPN, "err make lan ip: ${e.message}", e)
                ""
            }
        }
    }

    // var to update the controller with the protocol set for the vpn
    private var builderRoutes: Pair<Boolean, Boolean> = Pair(false, false)

    private fun determineRoutes(n: Networks): Pair<Boolean, Boolean> {
        var has6 = route6(n)
        var has4 = route4(n)

        val isAuto = InternetProtocol.isAuto(persistentState.internetProtocolType)
        // in auto mode, assume v4 route is available if only v6 route is available, which is true
        // for scenarios like 464Xlat and other 4to6 translation mechanisms
        if (ROUTE4IN6 && isAuto && (has6 && !has4)) {
            Logger.w(LOG_TAG_VPN, "Adding v4 route in v6-only network")
            has4 = true
        }

        if (!has4 && !has6 && !n.overlayNws.failOpen) {
            // When overlay networks has v6 routes but active network has v4 routes
            // both has4 and has6 will be false and fail-open may open up BOTH routes
            // What's desirable is for the active network route to take precedence, that is,
            // to only add v4 route in case of a mismatch. Failing open will falsely make
            // apps think the underlying active network is dual-stack when it is not causing
            // all sorts of delays (due to happy eyeballs).
            // fixme: this code doesn't seem to be doing anything, because route4 and route6
            // will always be false
            val n2 = Networks(n.underlyingNws, /*fail-open overlay*/ OverlayNetworks())
            has4 = route4(n2)
            has6 = route6(n2)
        }
        if (!has4 && !has6) {
            val failOpen = !persistentState.stallOnNoNetwork
            // no route available for both v4 and v6, add all routes
            // connectivity manager is expected to retry when no route is available
            // see ConnectionMonitor#repopulateTrackedNetworks
            Logger.i(LOG_TAG_VPN, "No routes, fail-open? $failOpen")
            has4 = failOpen
            has6 = failOpen
        } else {
            Logger.i(LOG_TAG_VPN, "Building vpn for v4? $has4, v6? $has6")
        }

        return Pair(has4, has6)
    }

    private fun isVpnPreparedSafely(): Boolean? {
        return try {
            prepare(this) == null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun establishVpn(networks: Networks, mtu: Int): ParcelFileDescriptor? {
        try {
            lastEstablishVpnError = null
            val s = StringBuilder()
            val pendingIntent =
                Utilities.getActivityPendingIntent(
                    this,
                    Utilities.getMainActivityIntent(this),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    mutable = false
                )

            // val mtu = mtu() // get mtu from the underlyingnetworks
            var builder: Builder = newBuilder().setSession("Rethink").setMtu(mtu)

            // set the PendingIntent to an activity for users to configure the vpn connection.
            // if it is not set, the button to configure will not be shown in system-managed dialogs
            builder.setConfigureIntent(pendingIntent)

            val (has4, has6) = determineRoutes(networks)

            // TODO: do we need to still exclude the routes in case of noRoutes?
            val noRoutes = !has4 && !has6

            builderRoutes = Pair(has4, has6)
            val dnsMode = appConfig.getBraveMode().isDnsActive()
            val firewallMode = appConfig.getBraveMode().isFirewallActive()

            // setup the gateway addr
            if (has4 || noRoutes) {
                builder = addIfAddress4(builder)
            }
            if (has6 || noRoutes) {
                builder = addIfAddress6(builder)
            }

            if (dnsMode) {
                // setup dns addrs and dns routes
                if (has4) {
                    builder = addDnsRoute4(builder)
                    builder = addDnsServer4(builder)
                }
                if (has6) {
                    builder = addDnsRoute6(builder)
                    builder = addDnsServer6(builder)
                }
            }
            if (firewallMode) {
                // setup catch-all / default routes
                if (has4) {
                    builder = addRoute4(builder)
                }
                if (has6) {
                    builder = addRoute6(builder)
                }
            } else {
                // when not routing all traffic (firewall inactive) allow v4/v6 families
                // to be routed based on the underlying network (bypassing the tunnel)
                Logger.i(LOG_TAG_VPN, "dns-only mode, allowFamily: v4: $has4, v6: $has6")
                if (has4 && !noRoutes) {
                    builder.allowFamily(AF_INET)
                }
                if (has6 && !noRoutes) {
                    builder.allowFamily(AF_INET6)
                }
            }

            // nw engine expects the fd to be non-blocking
            // builder.setBlocking(false)

            Logger.i(
                LOG_TAG_VPN,
                "$TAG; establish vpn, mtu: $mtu, has4: $has4, has6: $has6, noRoutes: $noRoutes, dnsMode? $dnsMode, firewallMode? $firewallMode"
            )

            s.append("mtu: $mtu\n   has4: $has4\n   has6: $has6\n   noRoutes: $noRoutes\n   dnsMode? $dnsMode\n   firewallMode? $firewallMode")
            builderStats = s.toString()

            val establish = withContext(Dispatchers.Main) {
                builder.establish()
            }
            if (establish == null) {
                lastEstablishVpnError =
                    "builder.establish() returned null (prepared=${isVpnPreparedSafely()}, lockdown=${isLockdown()}, routes=v4:$has4/v6:$has6, mtu=$mtu)"
            }
            if (establish != null && !isAppRunningOnTv()) {
                trafficStatsAggregator.invalidateVpnInterface()
            }
            return establish
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastEstablishVpnError = "${e::class.java.simpleName}: ${e.message}"
            Logger.crash(LOG_TAG_VPN, e.message ?: "err establishVpn", e)
            return null
        }
    }

    private fun route6(nws: Networks): Boolean {
        return when (appConfig.getInternetProtocol()) {
            InternetProtocol.IPv4 -> {
                false
            }

            InternetProtocol.IPv6 -> {
                true
            }

            InternetProtocol.ALWAYSv46 -> {
                true
            }

            InternetProtocol.IPv46 -> {
                // null overlayNetwork means no active wireguard network, default to true so
                // that the route is added based on the underlying network
                val overlayIpv6 = nws.overlayNws.has6 || nws.overlayNws.failOpen

                val underlay = nws.underlyingNws
                // when no underlying-networks are unknown, or if use-multiple-networks is enabled,
                // simply check whether there are ANY v6 networks available; otherwise, if the vpn
                // must only use the active-network (always the first network in allNet), then check
                // if active-network has v6 connectivity (that is, it must be present in ipv6Net).
                // check if isReachable is true, if not, don't need to add route for v6 (return
                // false)
                logd("r6: underlay: ${underlay?.useActive}, ${underlay?.ipv6Net?.size}")
                if (underlay?.useActive != true) {
                    val underlayIpv6 = (underlay?.ipv6Net?.size ?: 0) > 0
                    if (!underlayIpv6) {
                        Logger.i(LOG_TAG_VPN, "r6: No IPv6 networks available")
                        false
                    } else {
                        Logger.i(LOG_TAG_VPN, "r6: IPv6 available, overlay: $overlayIpv6")
                        // underlay network is available, check if overlay network is available
                        overlayIpv6
                    }
                } else {
                    val activeNetwork = activeNonVpnNetwork()

                    if (activeNetwork == null) {
                        Logger.i(LOG_TAG_VPN, "r6: missing active network, use the first network")
                        return underlay.ipv6Net.isNotEmpty() && overlayIpv6
                    }
                    underlay.ipv6Net.forEach {
                        val underlayIpv6 = isNetworkSame(it.network, activeNetwork)
                        if (underlayIpv6) {
                            Logger.i(LOG_TAG_VPN, "r6: Active network ok: ov: $overlayIpv6")
                            // underlay network is available, check if overlay network is available
                            return overlayIpv6
                        }
                    }
                    Logger.i(LOG_TAG_VPN, "r6: active network not available")
                    false
                }
            }
        }
    }

    /**
     * Recomputes overlay-network state using live proxy connectivity checks.
     * Runs off the serializer; state updates are handled by [onOverlayNetworkChanged].
     */
    private fun refreshOverlayNetworks(reason: String) {
        overlayRefreshPending.set(true)
        if (!overlayRefreshInProgress.compareAndSet(false, true)) {
            logd("refreshOverlayNetworks: in progress, rerun ($reason)")
            return
        }
        io("proxyReach") {
            try {
                while (overlayRefreshPending.getAndSet(false)) {
                    try {
                        val nw = vpnAdapter?.proxyReaches() ?: OverlayNetworks()
                        logd("refreshOverlayNetworks ($reason): $nw")
                        onOverlayNetworkChanged(nw)
                    } catch (e: Exception) {
                        Logger.e(LOG_TAG_VPN, "$TAG err refreshing overlay networks ($reason): ${e.message}", e)
                    }
                }
            } finally {
                overlayRefreshInProgress.set(false)
                // a request may have arrived between the loop exit and the reset
                if (overlayRefreshPending.get()) refreshOverlayNetworks("$reason+rerun")
            }
        }
    }

    private suspend fun onOverlayNetworkChanged(nw: OverlayNetworks) =
        withContext(CoroutineName("ovch") + serializer) {
            // compare the overlay network pair with the overlayNetworkIpStates to determine if the
            // overlay network is changed, if so, restart the vpn
            val interestingNet = interestingNetworkChanges(aux = nw)
            val isRoutesChanged = interestingNet.routesChanged
            val isMtuChanged = interestingNet.mtuChanged
            Logger.i(
                LOG_TAG_VPN,
                "overlay: routes changed? $isRoutesChanged, mtu changed? $isMtuChanged"
            )
            overlayNetworks = nw
            if (isRoutesChanged || isMtuChanged) {
                Logger.i(LOG_TAG_VPN, "overlay changed $overlayNetworks, restart vpn")
                // There may be cases where both overlay and underlay networks have the same routes.
                // In such scenarios, no restart is required. However, here the routeChange is
                // considered
                // only for overlay network changes. Therefore, the VPN needs to be restarted
                // to recalculate the decision of adding routes.
                val reason = "overlayNwChanged [reason: ${interestingNet.reason}], routes: $isRoutesChanged, mtu: $isMtuChanged, at: ${elapsedRealtime()}"
                requestVpnRestart(reason)
            } else {
                Logger.i(LOG_TAG_VPN, "overlay routes or mtu not changed, no restart needed")
            }
        }

    private fun route4(nws: Networks): Boolean {
        return when (appConfig.getInternetProtocol()) {
            InternetProtocol.IPv4 -> {
                true
            }

            InternetProtocol.IPv6 -> {
                false
            }

            InternetProtocol.ALWAYSv46 -> {
                true
            }

            InternetProtocol.IPv46 -> {
                // null overlayNetwork means no active wireguard network, default to true so
                // that the route is added based on the underlying network
                val overlayIpv4 = nws.overlayNws.has4 || nws.overlayNws.failOpen

                val underlay = nws.underlyingNws
                // when no underlying-networks are unknown, or if use-multiple-networks is enabled,
                // simply check whether there are ANY v4 networks available; otherwise, if the vpn
                // must only use the active-network (always the first network in allNet), then check
                // if active-network has v4 connectivity (that is, it must be present in ipv4Net).
                // check if isReachable is true, if not, don't need to add route for v4 (return
                // false)
                logd("r4: useActive? ${underlay?.useActive}, sz: ${underlay?.ipv4Net?.size}")
                if (underlay?.useActive != true) {
                    val underlayIpv4 = (underlay?.ipv4Net?.size ?: 0) > 0
                    if (!underlayIpv4) {
                        Logger.i(LOG_TAG_VPN, "r4: No IPv4 networks available")
                        return false
                    } else {
                        Logger.i(LOG_TAG_VPN, "r4: IPv4 networks available")
                        // underlay network is available, check if overlay network is available
                        return overlayIpv4
                    }
                } else {
                    val activeNetwork = activeNonVpnNetwork()
                    if (activeNetwork == null) {
                        Logger.i(LOG_TAG_VPN, "r4: missing active network, use the first network")
                        return underlay.ipv4Net.isNotEmpty() && overlayIpv4
                    }

                    underlay.ipv4Net.forEach {
                        val underlayIpv4 = isNetworkSame(it.network, activeNetwork)
                        if (underlayIpv4) {
                            Logger.i(LOG_TAG_VPN, "r4: reachable, ov: $overlayIpv4")
                            // underlay network is available, check if overlay network is available
                            return overlayIpv4
                        }
                    }
                    return false
                }
            }
        }
    }

    private fun addRoute6(b: Builder): Builder {
        // TODO: as of now, vpn lockdown mode is not handled, check if this is required
        if (persistentState.privateIps) {
            Logger.i(LOG_TAG_VPN, "addRoute6: privateIps is true, adding routes")
            // exclude LAN traffic, add only unicast routes
            // add only unicast routes
            // range 0000:0000:0000:0000:0000:0000:0000:0000-
            // 0000:0000:0000:0000:ffff:ffff:ffff:ffff
            // fixme: see if the ranges overlap with the default route
            b.addRoute("0000::", 64)
            b.addRoute("2000::", 3) // 2000:: - 3fff::
            b.addRoute("4000::", 3) // 4000:: - 5fff::
            b.addRoute("6000::", 3) // 6000:: - 7fff::
            b.addRoute("8000::", 3) // 8000:: - 9fff::
            b.addRoute("a000::", 3) // a000:: - bfff::
            b.addRoute("c000::", 3) // c000:: - dfff::
            b.addRoute("e000::", 4) // e000:: - efff::
            b.addRoute("f000::", 5) // f000:: - f7ff::
            b.addRoute("64:ff9b:1::", 48) // RFC8215/alg
            b.addRoute("64:ff9b::", 96) // RFC6052/dns64

            // b.addRoute("f800::", 6) // unicast routes
            // b.addRoute("fe00::", 9) // unicast routes
            // b.addRoute("ff00::", 8) // multicast routes
            // not considering 100::/64 and other reserved ranges
        } else {
            // no need to exclude LAN traffic, add default route which is ::/0
            Logger.i(LOG_TAG_VPN, "addRoute6: privateIps is false, adding default route")
            b.addRoute(Constants.UNSPECIFIED_IP_IPV6, Constants.UNSPECIFIED_PORT)
        }

        return b
    }

    private fun addRoute4(b: Builder): Builder {
        // TODO: as of now, vpn lockdown mode is not handled, check if this is required
        val exclude: MutableList<IPUtil.CIDR> = ArrayList()
        if (persistentState.privateIps) {
            exclude.addAll(TunnelRoutes.PRIVATE_V4)
        }
        if (persistentState.excludeCarrierIps) {
            // https://en.wikipedia.org/wiki/Mobile_country_code
            val config = resources.configuration
            exclude.addAll(TunnelRoutes.carrier(config.mcc, config.mnc))
            val carrier = TunnelRoutes.carrierName(config.mcc, config.mnc) ?: "none"
            Logger.i(LOG_TAG_VPN, "addRoute4: carrier wi-fi calling exclusion: $carrier")
        }

        if (exclude.isEmpty()) {
            Logger.i(LOG_TAG_VPN, "addRoute4: nothing to exclude, adding default route")
            // no need to exclude LAN traffic, add default route which is 0.0.0.0/0
            b.addRoute(Constants.UNSPECIFIED_IP_IPV4, Constants.UNSPECIFIED_PORT)
            return b
        }

        // https://developer.android.com/reference/android/net/VpnService.Builder.html#addRoute(java.lang.String,%20int)
        // Adds a route to the VPN's routing table. The VPN will forward all traffic to the
        // destination through the VPN interface. The destination is specified by address and
        // prefixLength.
        // ref: github.com/celzero/rethink-app/issues/26
        // github.com/M66B/NetGuard/blob/master/app/src/main/java/eu/faircode/netguard/ServiceSinkhole.java#L1276-L1353
        val routes = try {
            TunnelRoutes.excluding(exclude)
        } catch (ex: Exception) {
            Logger.e(LOG_TAG_VPN, "addRoute4: ${ex.message}", ex)
            null
        }
        if (routes == null) {
            // route everything rather than leave the tunnel without any route
            b.addRoute(Constants.UNSPECIFIED_IP_IPV4, Constants.UNSPECIFIED_PORT)
            return b
        }
        Logger.i(
            LOG_TAG_VPN,
            "addRoute4: excluding ${exclude.size} ranges, adding ${routes.size} routes"
        )
        routes.forEach {
            try {
                it.address?.let { addr -> b.addRoute(addr, it.prefix) }
            } catch (ex: Exception) {
                Logger.e(LOG_TAG_VPN, "exception while adding route: ${ex.message}", ex)
            }
        }
        // the gateway, dns and router addresses sit inside the excluded private ranges
        if (persistentState.privateIps) {
            if (persistentState.customLanIpMode) {
                // gateway
                val gatewayIp4 = persistentState.customLanGatewayIpv4
                val ipParts = gatewayIp4.split("/")
                val gwIp4 = ipParts[0]
                val prefixGwIp4 = ipParts[1].toIntOrNull() ?: 32
                b.addRoute(HostName(gwIp4).toString(), prefixGwIp4)
                // dns
                val customDns4 = persistentState.customLanDnsIpv4
                val dnsIpParts = customDns4.split("/")
                val dnsIp4 = dnsIpParts[0]
                val prefixDnsIp4 = dnsIpParts[1].toIntOrNull() ?: 32
                b.addRoute(HostName(dnsIp4).toString(), prefixDnsIp4)
                // router
                val router4 = persistentState.customLanRouterIpv4
                val routerIpParts = router4.split("/")
                val routerIp4 = routerIpParts[0]
                val prefixRouterIp4 = routerIpParts[1].toIntOrNull() ?: 32
                b.addRoute(HostName(routerIp4).toString(), prefixRouterIp4)
            } else {
                b.addRoute(LanIp.GATEWAY.make(IPV4_TEMPLATE), 32)
                b.addRoute(LanIp.DNS.make(IPV4_TEMPLATE), 32)
                b.addRoute(LanIp.ROUTER.make(IPV4_TEMPLATE), 32)
            }
        }

        return b
    }

    private fun addIfAddress4(b: Builder): Builder {
        val isCustomGateway = persistentState.customLanIpMode
        if (isCustomGateway) {
            val customIp = persistentState.customLanGatewayIpv4
            Logger.i(LOG_TAG_VPN, "addIfAddress4: using custom gateway ip: $customIp")
            // split the address and prefix length "$ip/$prefix"
            val ip4Parts = customIp.split("/")
            val ip4 = HostName(ip4Parts[0]).toString()
            b.addAddress(ip4, ip4Parts[1].toIntOrNull() ?: IPV4_PREFIX_LENGTH)
        } else {
            b.addAddress(LanIp.GATEWAY.make(IPV4_TEMPLATE), IPV4_PREFIX_LENGTH)
        }
        return b
    }

    private fun addIfAddress6(b: Builder): Builder {
        val isCustomGateway = persistentState.customLanIpMode
        if (isCustomGateway) {
            val customIp = persistentState.customLanGatewayIpv6
            Logger.i(LOG_TAG_VPN, "addIfAddress6: using custom gateway ip: $customIp")
            // split the address and prefix length "$ip/$prefix"
            val ipParts = customIp.split("/")
            val ip6 = HostName(ipParts[0]).toString()
            b.addAddress(ip6, ipParts[1].toIntOrNull() ?: IPV6_PREFIX_LENGTH)
        } else {
            b.addAddress(LanIp.GATEWAY.make(IPV6_TEMPLATE), IPV6_PREFIX_LENGTH)
        }
        return b
    }

    private fun addDnsServer4(b: Builder): Builder {
        val isCustomLanDns = persistentState.customLanIpMode
        if (isCustomLanDns) {
            val customDns = persistentState.customLanDnsIpv4
            Logger.i(LOG_TAG_VPN, "addDnsServer4: using custom dns ip: $customDns")
            val dnsIp = customDns.split("/")
            val dns = HostName(dnsIp[0]).toString()
            b.addDnsServer(dns)
        } else {
            b.addDnsServer(LanIp.DNS.make(IPV4_TEMPLATE))
        }
        return b
    }

    private fun addDnsServer6(b: Builder): Builder {
        val isCustomLanDns = persistentState.customLanIpMode
        if (isCustomLanDns) {
            val customDns = persistentState.customLanDnsIpv6
            Logger.i(LOG_TAG_VPN, "addDnsServer6: using custom dns ip: $customDns")
            val dnsIp = customDns.split("/")
            val dns = HostName(dnsIp[0]).toString()
            b.addDnsServer(dns)
        } else {
            b.addDnsServer(LanIp.DNS.make(IPV6_TEMPLATE))
        }
        return b
    }

    private fun addDnsRoute4(b: Builder): Builder {
        val isCustomLanDns = persistentState.customLanIpMode
        if (isCustomLanDns) {
            val customDns = persistentState.customLanDnsIpv4
            Logger.i(LOG_TAG_VPN, "addDnsRoute4: using custom dns ip: $customDns")
            val ipParts = customDns.split("/")
            val ip = HostName(ipParts[0]).toString()
            b.addRoute(ip, ipParts[1].toIntOrNull() ?: 32)
        } else {
            b.addRoute(LanIp.DNS.make(IPV4_TEMPLATE), 32)
        }
        return b
    }

    // builder.addRoute() when the app is in DNS only mode
    private fun addDnsRoute6(b: Builder): Builder {
        val isCustomLanDns = persistentState.customLanIpMode
        if (isCustomLanDns) {
            val customDns = persistentState.customLanDnsIpv6
            Logger.i(LOG_TAG_VPN, "addDnsRoute6: using custom dns ip: $customDns")
            val ipParts = customDns.split("/")
            val ip = HostName(ipParts[0]).toString()
            b.addRoute(ip, ipParts[1].toIntOrNull() ?: 128)
        } else {
            b.addRoute(LanIp.DNS.make(IPV6_TEMPLATE), 128)
        }
        return b
    }

    private fun getFakeDns(): String {
        val isCustomLanDns = persistentState.customLanIpMode
        if (isCustomLanDns) {
            val customDnsV4 = persistentState.customLanDnsIpv4
            val customDnsV6 = persistentState.customLanDnsIpv6
            Logger.i(
                LOG_TAG_VPN,
                "getFakeDns: using custom dns ips: v4: $customDnsV4, v6: $customDnsV6"
            )
            val ipv4 = customDnsV4.split(",") .joinToString(",") {
                val ipParts = it.split("/")
                HostName(IPAddressString(ipParts[0]).address, KnownPorts.DNS_PORT).toString()
            }
            val ipv6 = customDnsV6.split(",") .joinToString(",") {
                val ipParts = it.split("/")
                HostName(IPAddressString(ipParts[0]).address, KnownPorts.DNS_PORT).toString()
            }
            return "$ipv4,$ipv6"
        } else {
            val ipv4 = LanIp.DNS.make(IPV4_TEMPLATE, KnownPorts.DNS_PORT)
            val ipv6 = LanIp.DNS.make(IPV6_TEMPLATE, KnownPorts.DNS_PORT)
            // now fakedns will be only set during first time vpn is started, so set both ipv4 and ipv6
            // addresses, so that if the network changes doesn't affect
            return "$ipv4,$ipv6"
        }
    }

    private fun getAddresses(): String {
        val isCustomLanIp = persistentState.customLanIpMode
        if (isCustomLanIp) {
            val customGatewayV4 = persistentState.customLanGatewayIpv4
            val customGatewayV6 = persistentState.customLanGatewayIpv6
            Logger.i(
                LOG_TAG_VPN,
                "getAddresses: using custom gateway ips: v4: $customGatewayV4, v6: $customGatewayV6"
            )
            val ip4Parts = customGatewayV4.split("/")
            val prefix4 = ip4Parts[1].toIntOrNull() ?: IPV4_PREFIX_LENGTH
            val ipv4 = IPAddressString("${ip4Parts[0]}/$prefix4").address.toNormalizedString()
            val ip6Parts = customGatewayV6.split("/")
            val prefix6 = ip6Parts[1].toIntOrNull() ?: IPV6_PREFIX_LENGTH
            val ipv6 = IPAddressString("${ip6Parts[0]}/$prefix6").address.toNormalizedString()
            return "$ipv4,$ipv6"
        } else {
            val ipv4 = IPAddressString("${LanIp.GATEWAY.make(IPV4_TEMPLATE)}/$IPV4_PREFIX_LENGTH")
            val ipv6 = IPAddressString("${LanIp.GATEWAY.make(IPV6_TEMPLATE)}/$IPV6_PREFIX_LENGTH")
            return "${ipv4.address.toNormalizedString()},${ipv6.address.toNormalizedString()}"
        }
    }

    private fun <T> go2kt(co: CoFactory<T>, f: suspend() -> T): T = runBlocking {
        // runBlocking blocks the current thread until all coroutines within it are complete
        // a call a suspending function from a non-suspending context and obtain the result.
        return@runBlocking co.tryDispatch(f)
    }

    private suspend fun <T> ioCtx(s: String, f: suspend () -> T): T =
        withContext(CoroutineName(s) + Dispatchers.IO) { f() }


    private fun io(s: String, f: suspend () -> Unit) =
        vpnScope.launch(CoroutineName(s) + Dispatchers.IO) { f() }

    private fun ui(f: suspend () -> Unit) = vpnScope.launch(Dispatchers.Main) { f() }

    private suspend fun uiCtx(s: String, f: suspend () -> Unit) =
        withContext(CoroutineName(s) + Dispatchers.Main) { f() }

    override fun onQuery(origin: String, fid: String, uidGostr: String, fqdn: String, qtype: Long): DNSOpts {
        return go2kt(dnsQueryDispatcher) {
            Logger.vv(LOG_TAG_VPN, "onQuery: fid: $fid, origin: $origin, uid: $uidGostr, fqdn: $fqdn, qtype: $qtype")
            val active = activeNonVpnNetwork()
            val activeCap =
                if (active != null && ::cm.isInitialized) cm.safeGetNetworkCapabilities(active) else null
            val proxyState =
                resolveProxyNetworkState(
                    networks = underlyingNetworks,
                    activeNetwork = active,
                    activeCapabilities = activeCap,
                    observedNetworks = observedNetworksSnapshot,
                    useMultipleNetworks = persistentState.useMultipleNetworks,
                    recentlyLostHandles = recentlyLostHandlesSnapshot,
                    preferObserverFallback = true
                )
            val d = TunDnsManager.DnsParams(
                origin,
                uidGostr,
                fqdn,
                qtype,
                isLockdown(),
                proxyState.ssid.takeIf { it.isNotEmpty() },
                proxyState.isMobileActive,
                isCaptivePortal(),
                fid,
                isWifiActive = proxyState.isWifiActive,
                hasActiveNetwork = proxyState.hasActiveNetwork || underlyingNetworks == null
            )
            TunDnsManager.handleOnQuery(d)
        }
    }

    private fun isCaptivePortal(): Boolean {
        return underlyingNetworks?.isActiveNetworkCaptive == true &&
                persistentState.useSystemDnsOnCaptivePortal
    }

    private fun getUnderlyingSsid(): String? {
        val active = activeNonVpnNetwork()
        val activeCap =
            if (active != null && ::cm.isInitialized) cm.safeGetNetworkCapabilities(active) else null
        return resolveProxyNetworkState(
            networks = underlyingNetworks,
            activeNetwork = active,
            activeCapabilities = activeCap,
            observedNetworks = observedNetworksSnapshot,
            useMultipleNetworks = persistentState.useMultipleNetworks,
            recentlyLostHandles = recentlyLostHandlesSnapshot,
            preferObserverFallback = true
        ).ssid.takeIf { it.isNotEmpty() }
    }

    override fun onResponse(summary: DNSSummary?) {
        TunDnsManager.handleOnResponse(summary) { region ->
            if (region != null && regionLiveData.value != region) {
                regionLiveData.postValue(region)
            }
        }
        handleBootstrapDnsResponse(summary)
    }

    fun getRegionLiveData(): LiveData<String> {
        return regionLiveData
    }

    override fun onProxiesStopped() {
        // no need to remove the dnses as tunnel will be taking care of removing all
        logd("onProxiesStopped")
    }

    override fun onProxyAdded(pid: String?, handle: String): Unit = go2kt(proxyAddedDispatcher) {
        if (pid == null) {
            Logger.e(LOG_TAG_VPN, "onProxyAdded: received null id")
            return@go2kt
        }

        if (!pid.contains(ID_WG_BASE, true) && !pid.contains(Backend.RpnWin, true)) {
            // only wireguard / rpn proxies are considered for overlay network
            logd("onProxyAdded: no-op as it is not wg/rpn proxy, added $pid")
            return@go2kt
        }

        // new proxy added, refresh overlay network pair via connectivity checks
        refreshOverlayNetworks("proxyAdded:$pid")

        io("proxyAdded") {
            if (pid.contains(Backend.RpnWin, true) && RpnProxyManager.isRpnActive()) {
                logd("onProxyAdded: rpn proxy added $pid, handle post addition logics")
                vpnAdapter?.handleOnRpnAddedOrUpdated(pid)
            } else if (pid.contains(ID_WG_BASE, true)) {
                logd("onProxyAdded: wg proxy added $pid, handle post addition logics")
                vpnAdapter?.handleOnWgAdded(pid)
                updateSplitProxyInfo(pid)
            }
            refreshOrPauseOrResumeOrReAddProxies("onProxyAdded")
        }
    }

    override fun onProxyRemoved(pid: String?, handle: String) {
        if (pid == null) {
            Logger.e(LOG_TAG_VPN, "onProxyAdded: received null id")
            return
        }

        if (!pid.contains(ID_WG_BASE) && !pid.contains(Backend.RpnWin, ignoreCase = true)) {
            // only wireguard proxies are considered for overlay network
            logd("onProxyRemoved: proxy removed $pid, not wg or rpn proxy, no-op for overlay network")
            return
        }
        // proxy removed, refresh overlay network pair via connectivity checks
        refreshOverlayNetworks("proxyRemoved:$pid")
        if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
            FlightRecorder.snapshot(
                reason = FlightRecorder.TriggerReason.PROXY_ERR,
                delayMs = 5_000L,
                detail = "removed:$pid"
            )
        }
        io("rmvProxyDns") {
            val rmvd = vpnAdapter?.handleOnProxyRemoved(pid)
            Logger.i(LOG_TAG_VPN, "onProxyRemoved: handled proxy removed for $pid, success? $rmvd")
            if (pid.startsWith(Backend.RpnWin, ignoreCase = true)) {
                val removedKey = pid.substring(Backend.RpnWin.length)
                if (removedKey.isEmpty() || removedKey == "**" || removedKey == "??") {
                    if (vpnAdapter?.isWinRegistered() != true) {
                        stopAllRemoteServices()
                    }
                } else if (
                    vpnAdapter?.getWinByKey(removedKey) == null &&
                    vpnAdapter?.getWinByKey(pid) == null
                ) {
                    stopRemoteServicesForServer(removedKey)
                    if (vpnAdapter?.isWinRegistered() != true) {
                        stopAllRemoteServices()
                    }
                }
            }
        }
    }

    override fun onProxyStopped(id: String?, handle: String) {
        // no-op
        Logger.v(LOG_TAG_VPN, "onProxyStopped: $id")
        if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
            FlightRecorder.snapshot(
                reason = FlightRecorder.TriggerReason.PROXY_ERR,
                delayMs = 5_000L,
                detail = "stopped:${id.orEmpty()}"
            )
        }
    }

    override fun onProxyUpdated(pid: String, handle: String) {
        Logger.v(LOG_TAG_VPN, "onProxyUpdated: $pid, handle: $handle")
        io("proxyUpd") {
            if (pid.contains(Backend.RpnWin, true) && RpnProxyManager.isRpnActive()) {
                logd("onProxyUpdated: rpn proxy added $pid, handle post addition logics")
                vpnAdapter?.handleOnRpnAddedOrUpdated(pid)
            } else if (pid.contains(ID_WG_BASE, true)) {
                logd("onProxyUpdated: wg proxy added $pid, handle post addition logics")
                vpnAdapter?.handleOnWgAdded(pid)
                updateSplitProxyInfo(pid)
            }
            if (BuildConfig.ENABLE_FLIGHT_RECORDER) {
                val status = vpnAdapter?.getProxyStatusById(pid)?.first
                if (status == Backend.TKO) {
                    FlightRecorder.snapshot(
                        reason = FlightRecorder.TriggerReason.PROXY_ERR,
                        delayMs = 5_000L,
                        detail = "tko:$pid"
                    )
                }
            }
            // pause/resume option is not handled here as firestack is taking care of maintaining
            // the state of the proxies
        }
    }

    override fun onDNSAdded(id: String?) {
        // no-op
        Logger.v(LOG_TAG_VPN, "onDNSAdded: $id")
    }

    override fun onDNSRemoved(id: String?) {
        // no-op
        Logger.v(LOG_TAG_VPN, "onDNSRemoved: $id")
    }

    override fun onDNSStopped() {
        // no-op
        Logger.v(LOG_TAG_VPN, "onDNSStopped")
    }

    override fun onPrequery(origin: String, fid: String, uidGostr: String, fqdn: String, qtype: Long): DomainOpts? {
        Logger.vv(LOG_TAG_VPN, "onPrequery: fid: $fid, origin: $origin, uid: $uidGostr, fqdn: $fqdn, qtype: $qtype")
        return null
    }

    override fun onSvcComplete(p0: ServerSummary) {
        RemoteServiceFlowManager.handleSvcComplete(p0)
    }

    override fun onUpstreamAnswer(
        id: String,
        fid: String,
        smm: DNSSummary,
        rcvdDnsOpts: DNSOpts,
        ipcsv: String
    ): DNSOpts {
        return go2kt(upstreamQueryDispatcher) {
            val params = TunDnsManager.UpstreamAnswerParams(
                scope = vpnScope,
                id = id,
                smm = smm,
                rcvdDnsOpts = rcvdDnsOpts,
                ipcsv = ipcsv,
                isLockdown = isLockdown(),
                isDeviceLocked = keyguardManager?.isKeyguardLocked == true && persistentState.getBlockWhenDeviceLocked(),
                underlyingNetworks = underlyingNetworks,
                keyguardManager = keyguardManager,
                connectivityManager = cm,
                accessibilityServiceFunctional = accessibilityServiceFunctional(),
                isSpecialApp = { uid -> TunFlowManager.isSpecialApp(uid) },
                isConnectionMetered = { dst -> TunFlowManager.isConnectionMetered(buildFlowContext(), dst) },
                determineProxyDetails = { connTracker, rinr, forUpstreamAnswer ->
                    TunFlowManager.determineProxyDetails(buildFlowContext(), connTracker, rinr, forUpstreamAnswer)
                },
                onDeviceLocked = { TunFlowManager.closeTrackedConnsOnDeviceLock(buildFlowContext()) },
                onAccessibilityFailure = ::handleAccessibilityFailure,
                isCaptivePortal = isCaptivePortal(),
                fid = fid
            )
            TunDnsManager.handleOnUpstreamAnswer(params)
        }
    }

    override fun svcRoute(
        sid: String,
        pid: String,
        cid: String,
        network: String,
        sipport: String,
        dipport: String
    ): Tab {
        return RemoteServiceFlowManager.handleSvcRoute(
            sid = sid,
            pid = pid,
            cid = cid,
            network = network,
            sipport = sipport,
            dipport = dipport
        )
    }

    // no need of go2kt here as it is called from go and just performs db operations
    // requires go2kt if there any calls to go functions
    override fun postflow(s: FlowSummary?) {
        TunFlowManager.handlePostflow(buildFlowContext(), s)
    }

    override fun preflow(protocol: Int, uid: Int, cid: String, src: String?, dst: String?): PreMark = go2kt(preflowDispatcher) {
        TunFlowManager.handlePreflow(buildFlowContext(), protocol, uid, cid, src, dst)
    }

    override fun flow(
        protocol: Int,
        _uid: Int,
        cid: String,
        src: String?,
        dst: String?,
        realIps: String?,
        d: String?,
        probableDomains: String?,
        blocklists: String?,
        isAlg: Boolean
    ): Mark = go2kt(flowDispatcher) {
        TunFlowManager.handleFlow(
            buildFlowContext(),
            protocol, _uid, cid, src, dst, realIps, d, probableDomains, blocklists, isAlg
        )
    }

    override fun inflow(protocol: Int, recvdUid: Int, cid: String, src: String?, dst: String?): Mark =
        go2kt(inflowDispatcher) {
            TunFlowManager.handleInflow(buildFlowContext(), protocol, recvdUid, cid, src, dst)
        }

    // no need of go2kt here as it is called from go and performs db operations with no return value
    // requires go2kt if there any calls to go functions
    override fun flowing(m: Mark?) {
        TunFlowManager.handleFlowing(m)
    }

    // call this method everytime when there is a proxy added or updated
    private suspend fun updateSplitProxyInfo(pid: String) {
        val supportedIpVersion = VpnController.getSupportedIpVersion(pid)
        val splitProxyInfo = vpnAdapter?.isSplitTunnelProxy(pid, supportedIpVersion) ?: false
        // update the info to the wireguard cache, so it can be used during flow requests
        WireguardManager.updateSplitProxyInfo(pid, splitProxyInfo)
    }

    private fun isLockdown(): Boolean {
        return isLockDownPrevious.get()
    }

    private fun isIfaceCellular(dst: String): Boolean {
        if (dst.isEmpty()) {
            val isActiveCellular = isActiveIfaceCellular()
            Logger.vv(LOG_TAG_VPN, "empty destination ip, active cellular? $isActiveCellular")
            return isActiveCellular
        }
        val dest = IPAddressString(dst)
        if (dest.isEmpty) {
            Logger.e(LOG_TAG_VPN, "invalid destination IP: $dst")
            return isActiveIfaceCellular()
        }

        val curnet = underlyingNetworks
        val cap =
            if (dest.isZero || dest.isIPv6) {
                if (curnet?.ipv6Net?.isEmpty() == true) {
                    return isActiveIfaceCellular()
                }
                curnet?.ipv6Net?.firstOrNull()?.capabilities
            } else {
                if (curnet?.ipv4Net?.isEmpty() == true) {
                    return isActiveIfaceCellular()
                }
                curnet?.ipv4Net?.firstOrNull()?.capabilities
            }
        if (cap == null) {
            Logger.e(LOG_TAG_VPN, "no network to be bound for $dst, use active network")
            return isActiveIfaceCellular()
        }
        return cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    private fun isIfaceMetered(dst: String): Boolean {
        val dest = IPAddressString(dst)
        if (dest.isEmpty) {
            Logger.e(LOG_TAG_VPN, "invalid destination IP: $dst")
            return isActiveIfaceMetered()
        }

        val curnet = underlyingNetworks
        val cap =
            if (dest.isZero || dest.isIPv6) {
                if (curnet?.ipv6Net?.isEmpty() == true) {
                    return isActiveIfaceMetered()
                }
                curnet?.ipv6Net?.firstOrNull()?.capabilities
            } else {
                if (curnet?.ipv4Net?.isEmpty() == true) {
                    return isActiveIfaceMetered()
                }
                curnet?.ipv4Net?.firstOrNull()?.capabilities
            }

        if (cap == null) {
            Logger.e(LOG_TAG_VPN, "no network to be bound for $dst, use active network")
            return isActiveIfaceMetered()
        }
        return !cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun isActiveIfaceMetered(): Boolean {
        val curnet = underlyingNetworks ?: return false
        curnet.refreshActiveFlagsIfStale(cm)
        return curnet.isActiveNetworkMetered
    }

    private fun isActiveIfaceCellular(): Boolean {
        val curnet = underlyingNetworks ?: return false
        curnet.refreshActiveFlagsIfStale(cm)
        return curnet.isActiveNetworkCellular
    }

    private fun buildFlowContext(): TunFlowManager.FlowContext {
        return TunFlowManager.FlowContext(
            connectivityManager = cm,
            underlyingNetworks = underlyingNetworks,
            keyguardManager = keyguardManager,
            vpnAdapter = vpnAdapter,
            connTracer = connTracer,
            prevDns = prevDns,
            isPrimaryUser = isPrimaryUser(),
            context = this,
            notificationManager = notificationManager,
            scope = vpnScope,
            isLockdownEnabled = { isLockdown() },
            isAppPaused = { isAppPaused() },
            accessibilityServiceFunctional = { accessibilityServiceFunctional() },
            onAccessibilityFailure = ::handleAccessibilityFailure,
            onVpnLockdownStateChanged = ::handleVpnLockdownStateAsync,
            handleWgOrRpnProxiesToPing = { proxyId -> handleWgOrRpnProxiesToPing(proxyId) },
            isIfaceCellular = { dst -> isIfaceCellular(dst) },
            isIfaceMetered = { dst -> isIfaceMetered(dst) },
            isActiveIfaceCellular = { isActiveIfaceCellular() },
            isActiveIfaceMetered = { isActiveIfaceMetered() },
            observedNetworks = observedNetworksSnapshot,
            recentlyLostHandles = recentlyLostHandlesSnapshot,
        )
    }

    suspend fun hasCid(connId: String, uid: Int): Boolean {
        return TunFlowManager.hasCid(buildFlowContext(), connId, uid)
    }

    suspend fun removeWireGuardProxy(id: Int) {
        logd("remove wg from tunnel: $id")
        vpnAdapter?.removeWgProxy(id)
    }

    suspend fun addWireGuardProxy(id: String, force: Boolean = false) {
        logd("add wg from tunnel: $id")
        vpnAdapter?.addWgProxy(id, force)
    }

    suspend fun readdCustomProxy() {
        logd("readd custom proxy")
        vpnAdapter?.readdCustomProxy()
    }

    suspend fun readdSocks5Proxy() {
        logd("readd socks5 proxy")
        // a turn-off may have run since the caller checked the flag
        socks5Mutex.withLock {
            if (appConfig.isCustomSocks5Enabled()) vpnAdapter?.readdSocks5Proxy()
        }
    }

    // the forwarder app is excluded when the tunnel is built, so a new one needs a restart
    fun onCustomSocks5ForwarderChanged() {
        logd("custom socks5 forwarder changed")
        io("socks5Fwdr") { handleCustomSocks5Change() }
    }

    suspend fun readdHttpProxy() {
        logd("readd http proxy")
        httpMutex.withLock {
            if (appConfig.isCustomHttpProxyEnabled()) vpnAdapter?.readdHttpProxy()
        }
    }

    fun onCustomHttpForwarderChanged() {
        logd("custom http forwarder changed")
        io("httpFwdr") { handleCustomHttpChange() }
    }

    suspend fun readdOrbotProxy() {
        logd("readd orbot proxy")
        orbotMutex.withLock {
            if (appConfig.isOrbotProxyEnabled()) vpnAdapter?.readdOrbotProxy()
        }
    }

    suspend fun pauseMobileOnlyWireGuardOnNoNw(adapter: GoVpnAdapter? = vpnAdapter) {
        if (persistentState.wgTaskerAutomationEnabled) {
            // wg automation is owned by an external app (tasker et al), see VpnControlReceiver
            return
        }
        val activeWgs = WireguardManager.getActiveConfigs()
        activeWgs.forEach { config ->
            val map = WireguardManager.getConfigFilesById(config.getId())
            if (map == null || !map.useOnlyOnMetered) {
                // if the config is not using only on metered, then skip it
                logd("pause wg from tunnel: ${config.getId()} is not using only on metered")
                return@forEach
            }
            val id = ID_WG_BASE + config.getId()
            logd("pause wg from tunnel (mobile): $id")
            // pause the wireguard proxy, so that it won't be used for new connections
            adapter?.pauseWireguard(id)
        }
    }

    suspend fun pauseSsidEnabledWireGuardOnNoNw(adapter: GoVpnAdapter? = vpnAdapter) {
        if (persistentState.wgTaskerAutomationEnabled) {
            // wg automation is owned by an external app (tasker et al), see VpnControlReceiver
            return
        }
        val activeWgs = WireguardManager.getActiveConfigs()
        activeWgs.forEach { config ->
            val map = WireguardManager.getConfigFilesById(config.getId())
            if (map == null || !map.ssidEnabled) {
                // if the config is not using ssid restriction, then skip it
                logd("pause wg from tunnel: ${config.getId()} is not using ssid restriction")
                return@forEach
            }
            val id = ID_WG_BASE + config.getId()
            logd("pause wg from tunnel (ssid): $id")
            // pause the wireguard proxy, so that it won't be used for new connections
            adapter?.pauseWireguard(id)
        }
    }

    internal suspend fun pauseRestrictedProxiesOnDisconnect(expectedConnectEpoch: Long? = null) {
        proxyPauseResumeMutex.withLock {
            val (stillDisconnected, adapter) =
                withContext(CoroutineName("pauseNoNwSnap") + serializer) {
                    val nets = underlyingNetworks
                    val empty = nets == null || (nets.ipv4Net.isEmpty() && nets.ipv6Net.isEmpty())
                    val noNewerConnect =
                        expectedConnectEpoch == null || expectedConnectEpoch == proxyConnectEpoch
                    Pair(empty && noNewerConnect, vpnAdapter)
                }
            if (!stillDisconnected) {
                Logger.d(LOG_TAG_VPN, "$TAG network recovered before disconnect pause, skipping")
                return@withLock
            }
            pauseMobileOnlyWireGuardOnNoNw(adapter)
            pauseSsidEnabledWireGuardOnNoNw(adapter)
            adapter?.pauseMobileOrSsidRpnOnNoNw()
        }
    }

    suspend fun pauseWireGuardProxy(id: String) {
        logd("pause wg from tunnel (external): $id")
        vpnAdapter?.pauseWireguard(id)
    }

    suspend fun resumeWireGuardProxy(id: String) {
        logd("resume wg from tunnel (external): $id")
        vpnAdapter?.resumeWireguard(id)
    }

    private fun snapshotProxyNetworkState(): Pair<ProxyNetworkState, GoVpnAdapter?> {
        val active = activeNonVpnNetwork()
        val activeCap =
            if (active != null && ::cm.isInitialized) cm.safeGetNetworkCapabilities(active) else null
        val state =
            resolveProxyNetworkState(
                networks = underlyingNetworks,
                activeNetwork = active,
                activeCapabilities = activeCap,
                observedNetworks = observedNetworks.toList(),
                useMultipleNetworks = persistentState.useMultipleNetworks,
                recentlyLostHandles = recentlyLostObservedHandles.toSet()
            )
        return Pair(state, vpnAdapter)
    }

    private suspend fun applyProxyPauseResume(adapter: GoVpnAdapter?, state: ProxyNetworkState) {
        val wgConfigs: List<Config> = WireguardManager.getActiveConfigs()
        val rpnConfigs: Set<CountryConfig> = RpnProxyManager.getEnabledConfigs()
        if (wgConfigs.isEmpty() && rpnConfigs.isEmpty()) {
            Logger.i(LOG_TAG_VPN, "$TAG no active wg/rpn configs found for pause/resume")
            return
        }
        adapter?.pauseAndResumeProxies(
            wgConfigs,
            rpnConfigs,
            state.isMobileActive,
            state.isWifiActive,
            state.ssid,
            state.hasActiveNetwork
        )
    }

    private suspend fun reconcileProxyPauseResume(cause: String) {
        proxyPauseResumeMutex.withLock {
            val (state, adapter) =
                withContext(CoroutineName("ref-pro") + serializer) {
                    snapshotProxyNetworkState()
                }
            Logger.v(
                LOG_TAG_VPN,
                "reconcileProxyPauseResume($cause): mobile? ${state.isMobileActive}, wifi? ${state.isWifiActive}, curr-ssid: ${state.ssid}"
            )
            applyProxyPauseResume(adapter, state)
        }
    }

    suspend fun refreshOrPauseOrResumeOrReAddProxies(cause: String = "unknown") {
        logd("refresh wg config ($cause)")
        io("refreshWg") {
            // Unpause newly-eligible proxies before refreshing Firestack so paused (TPU)
            // proxies aren't skipped by refreshProxies(), while keeping slow Firestack I/O
            // outside proxyPauseResumeMutex so observer transitions never stall.
            reconcileProxyPauseResume(cause)
            val refreshAdapter =
                withContext(CoroutineName("ref-pro-adp") + serializer) { vpnAdapter }
            refreshAdapter?.refreshAndReAddProxies(cause)
            reconcileProxyPauseResume(cause)
        }
    }

    /**
     * variant of [refreshOrPauseOrResumeOrReAddProxies] driven entirely by network
     * lifecycle events delivered by [NetworkLifecycleObserver].
     */
    private suspend fun refreshOrPauseOrResumeOrReAddProxiesFromObserver() {
        proxyPauseResumeMutex.withLock {
            val snap =
                withContext(CoroutineName("nwLifecycleSnap") + serializer) {
                    observerProxySyncPending.set(false)
                    val active = activeNonVpnNetwork()
                    val activeCap =
                        if (active != null && ::cm.isInitialized) {
                            cm.safeGetNetworkCapabilities(active)
                        } else {
                            null
                        }
                    val resolved =
                        resolveProxyNetworkState(
                            networks = underlyingNetworks,
                            activeNetwork = active,
                            activeCapabilities = activeCap,
                            observedNetworks = observedNetworks.toList(),
                            useMultipleNetworks = persistentState.useMultipleNetworks,
                            recentlyLostHandles = recentlyLostObservedHandles.toSet(),
                            preferObserverFallback = true
                        )
                    ObserverProxySnapshot(
                        state = resolved,
                        adapter = vpnAdapter,
                        observedCount = observedNetworks.size,
                        eventType = lastObserverEventType
                    )
                }
            logd("refresh wg config from observer; event: ${snap.eventType.name}")
            Logger.v(
                LOG_TAG_VPN,
                "refreshOrPauseOrResumeOrReAddProxiesFromObserver: event: ${snap.eventType.name}, observed: ${snap.observedCount}, mobile? ${snap.state.isMobileActive}, wifi? ${snap.state.isWifiActive}, curr-ssid: ${snap.state.ssid}"
            )
            applyProxyPauseResume(snap.adapter, snap.state)
        }
    }

    /**
     * updates [observedNetworks] for a single observer event. NETWORK_LOST removes the
     * network; NETWORK_ADDED and CAPABILITY_CHANGE has its [ConnectionMonitor.NetworkProperties]
     * from the live capabilities looked up via the connectivity manager. The SSID resolved
     * by the observer (can be non-null only for WiFi) is preserved across capability changes
     * when null. Capabilities are required by [ConnectionMonitor.NetworkProperties].
     */
    private fun updateObservedNetworks(
        network: Network,
        eventType: NetworkLifecycleObserver.EventType,
        ssid: String?
    ): Boolean {
        when (eventType) {
            NetworkLifecycleObserver.EventType.NETWORK_LOST -> {
                val removedObserved = observedNetworks.removeIf { isNetworkSame(it.network, network) }
                val inUnderlying =
                    underlyingNetworks?.ipv4Net?.any { isNetworkSame(it.network, network) } == true ||
                        underlyingNetworks?.ipv6Net?.any { isNetworkSame(it.network, network) } == true
                recentlyLostObservedHandles.remove(network.networkHandle)
                while (recentlyLostObservedHandles.size >= 64) {
                    val oldest = recentlyLostObservedHandles.firstOrNull() ?: break
                    recentlyLostObservedHandles.remove(oldest)
                }
                recentlyLostObservedHandles.add(network.networkHandle)
                return removedObserved || inUnderlying
            }

            NetworkLifecycleObserver.EventType.NETWORK_ADDED,
            NetworkLifecycleObserver.EventType.CAPABILITY_CHANGE -> {
                recentlyLostObservedHandles.remove(network.networkHandle)
                if (!::cm.isInitialized) return false
                val prevSsid =
                    observedNetworks.firstOrNull { isNetworkSame(it.network, network) }?.ssid
                val wasObserved = observedNetworks.removeIf { isNetworkSame(it.network, network) }
                val cap = cm.safeGetNetworkCapabilities(network) ?: return wasObserved
                if (
                    cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                        !cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                ) {
                    return wasObserved
                }
                val nwType = ConnectionMonitor.networkType(cap)
                val resolvedSsid =
                    if (cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        ssid ?: prevSsid
                    } else {
                        null
                    }
                // linkProperties are unused by rearrange/refresh; pass null to keep the
                // observer path lightweight (no extra cm.getLinkProperties call).
                observedNetworks.add(
                    ConnectionMonitor.NetworkProperties(network, cap, null, nwType, resolvedSsid)
                )
                return true
            }

            NetworkLifecycleObserver.EventType.LINK_PROPERTY_CHANGE -> {
                // no-op: handled by the early-return in onNetworkEvent; kept exhaustive.
                return false
            }
        }
    }

    /**
     * reorder the active network first (if present),
     * then non-metered networks, then metered networks. Mirrors
     * ConnectionMonitor.NetworkRequestHandler.rearrangeNetworks
     */
    private fun rearrangeObservedNetworks(
        networks: LinkedHashSet<ConnectionMonitor.NetworkProperties>
    ): LinkedHashSet<ConnectionMonitor.NetworkProperties> {
        if (networks.isEmpty()) return networks
        val newNetworks: LinkedHashSet<ConnectionMonitor.NetworkProperties> = linkedSetOf()
        val activeNetwork = activeNonVpnNetwork()
        // add active network first
        networks.firstOrNull { isNetworkSame(it.network, activeNetwork) }?.let {
            newNetworks.add(it)
        }
        // then non-metered networks
        networks.filter { isConnectionNotMetered(it.capabilities) }.forEach { newNetworks.add(it) }
        // then remaining (metered) networks
        networks.filter { !isConnectionNotMetered(it.capabilities) }.forEach { newNetworks.add(it) }
        return newNetworks
    }

    private fun isConnectionNotMetered(capabilities: NetworkCapabilities?): Boolean {
        return capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ?: false
    }

    suspend fun getDnsStatus(id: String): Int? {
        return vpnAdapter?.getDnsStatus(id)
    }

    suspend fun getRDNS(type: RethinkBlocklistManager.RethinkBlocklistType): RDNS? {
        return vpnAdapter?.getRDNS(type)
    }

    suspend fun getProxyStatusById(id: String): Pair<Int?, String> {
        return vpnAdapter?.getProxyStatusById(id) ?: Pair(null, "adapter is null")
    }

    suspend fun getProxyAddrById(id: String): String? {
        return vpnAdapter?.getProxyAddrById(id)
    }

    suspend fun getProxyStats(id: String): RouterStats? {
        return vpnAdapter?.getProxyStats(id)
    }

    suspend fun getWireGuardStats(id: String): WireguardManager.WgStats? {
        return vpnAdapter?.getWireGuardStats(id)
    }

    suspend fun getLocalProxyStatsById(id: String): ProxyManager.ProxyStats? {
        return vpnAdapter?.getLocalProxyStatsById(id)
    }

    suspend fun getRpnStats(id: String): RpnProxyManager.RpnStats? {
        return vpnAdapter?.getRpnStats(id)
    }

    suspend fun getDnsIps(id: String): String? {
        return vpnAdapter?.getDnsIps(id)
    }

    suspend fun getRpnAddlInfo(id: String): RpnProxyManager.ActiveRpnAddlInfo? {
        return vpnAdapter?.getRpnAddlInfo(id)
    }

    suspend fun getSupportedIpVersion(id: String): Pair<Boolean, Boolean>? {
        return vpnAdapter?.getSupportedIpVersion(id) ?: return Pair(false, false)
    }

    suspend fun isSplitTunnelProxy(id: String, pair: Pair<Boolean, Boolean>): Boolean {
        return vpnAdapter?.isSplitTunnelProxy(id, pair) ?: false
    }

    suspend fun p50(id: String): Long {
        return vpnAdapter?.p50(id) ?: -1L
    }

    override fun onTrimMemory(level: Int) {
        // override onLowMemory is deprecated, so use onTrimMemory
        // ref: developer.android.com/reference/android/net/VpnService
        super.onTrimMemory(level)
        Logger.i(LOG_TAG_VPN, "onTrimMemory: $level")
        if (level >= TRIM_MEMORY_BACKGROUND) {
            // TODO: call go to clear the cache
            // show notification to user, that the app is consuming more memory
            showMemoryNotification()
        }
        io("onLowMem") { vpnAdapter?.onLowMemory() }
    }

    private fun showMemoryNotification() {
        val pendingIntent =
            Utilities.getActivityPendingIntent(
                this,
                Utilities.getMainActivityIntent(this),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                mutable = false
            )

        val builder =
            NotificationCompat.Builder(this, WARNING_CHANNEL_ID)
                .setContentTitle(getString(R.string.memory_notification_text))
                .setSmallIcon(R.drawable.ic_notification_icon)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
        builder.color = ContextCompat.getColor(this, getAccentColor(persistentState.theme))
        val notificationManager =
            getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notifySafely(MEMORY_NOTIFICATION_ID, builder.build())
    }

    override fun onRevoke() {
        // System invokes onRevoke when the user takes an explicit action that
        // disables this VPN: (a) toggles RethinkDNS off in Android Settings →
        // Network & internet → VPN, (b) selects a different VPN app, or
        // (c) switches Always-On VPN to a different app. In every one of those
        // cases the user IS deliberately stopping us — not a crash, not a
        // transient error. Treat as user-initiated so signalStopService can
        // clear "VPN should be running" persistent state; otherwise the
        // autostart receiver relaunches us on the next boot / unlock /
        // package-replace because activationRequested is still true.
        val alwaysOn = runCatching { Utilities.isAlwaysOnEnabled(this, this) }.getOrNull()
        Logger.i(LOG_TAG_VPN, "onRevoke, treating as user-initiated stop (alwaysOn=$alwaysOn)")
        VpnAutoRestartManager.cancel(this, persistentState, "revoked")
        signalStopService(
            "revoked: onRevoke callback (alwaysOn=$alwaysOn, lockdown=${isLockdown()})",
            userInitiated = true
        )
    }

    suspend fun getSystemDns(): String {
        return vpnAdapter?.getSystemDns().orEmpty()
    }

    suspend fun getNetStat(): NetStat? {
        return vpnAdapter?.getNetStat()
    }

    fun writeConsoleLog(log: ConsoleLog) {
        netLogTracker.writeConsoleLog(log)
    }

    fun writeRpnLog(log: RpnLog) {
        netLogTracker.writeRpnLog(log)
    }

    suspend fun isRpnReachable(csv: String): Boolean { // can be ippcsv or hostpcsv
        return vpnAdapter?.isRpnReachable(csv) == true
    }

    suspend fun testRpnProxy(): Boolean {
        return vpnAdapter?.testRpnProxy() == true
    }

    suspend fun testHop(src: String, hop: String): Pair<Boolean, String?> {
        return vpnAdapter?.testHop(src, hop) ?: Pair(false, "vpn not active")
    }

    suspend fun hopStatus(src: String, via: String): Pair<Int?, String> {
        return vpnAdapter?.hopStatus(src, via) ?: Pair(null, "vpn not active")
    }

    suspend fun removeHop(src: String): Pair<Boolean, String> {
        return vpnAdapter?.removeHop(src) ?: Pair(false, "vpn not active")
    }

    suspend fun getRpnProps(type: RpnType): Pair<RpnProxyManager.RpnProps?, String?> {
        return vpnAdapter?.getRpnProps(type) ?: Pair(null, null)
    }

    suspend fun getRpnLocations(type: RpnType): Pair<RpnServers?, String?> {
        return vpnAdapter?.getRpnLocations(type) ?: Pair(null, null)
    }

    suspend fun registerAndFetchWinIfNeeded(entitlementBytes: ByteArray?, stateBytes: ByteArray?, deviceId: String): ByteArray? {
        val bytes = vpnAdapter?.registerAndFetchWinIfNeeded(entitlementBytes, stateBytes, deviceId)
        if (bytes == null && activeRemoteServices.isNotEmpty() && !isWinRegistered()) {
            stopAllRemoteServices()
        }
        return bytes
    }

    suspend fun getEntitlementDetails(prevBytes: ByteArray?, deviceId: String): RpnEntitlement? {
        return vpnAdapter?.getEntitlementDetails(prevBytes, deviceId)
    }

    suspend fun isWinRegistered(): Boolean {
        return vpnAdapter?.isWinRegistered() == true
    }

    suspend fun unregisterWin(): Boolean {
        stopAllRemoteServices()
        return vpnAdapter?.unregisterWin() == true
    }

    suspend fun updateWin(): WinUpdateResult {
        return vpnAdapter?.updateWin() ?: WinUpdateResult.Failed("no vpn adapter")
    }

    suspend fun onRpnOptsChange() {
        vpnAdapter?.onRpnOptsChange()
    }

    suspend fun hasProxy(id: String): Boolean {
        return vpnAdapter?.hasProxy(id) ?: false
    }

    suspend fun hasRpnProxy(id: String): Boolean {
        return vpnAdapter?.hasRpnProxy(id) ?: false
    }

    suspend fun stopRpnProxy(): Boolean {
        stopAllRemoteServices()
        return vpnAdapter?.stopRpnProxy() == true
    }

    suspend fun getWinExpiryTs(): Long? {
        return vpnAdapter?.getWinExpiryTs()
    }

    suspend fun createWgHop(origin: String, hop: String): Pair<Boolean, String> {
        return (vpnAdapter?.createHop(origin, hop)) ?: Pair(false, "adapter is null")
    }

    suspend fun vpnStats(): String {
        // create a string with the stats, add stats of firewall, dns, proxy, builder
        // other key stats
        val stats = StringBuilder()
        stats.append("VPN Stats:\n")
        stats.append("Builder:\n${builderStats()}\n")
        stats.append("General:\n${generalStats()}\n")
        stats.append("Firewall:\n${firewallStats()}\n")
        stats.append("IpRules:\n${ipRulesStats()}\n")
        stats.append("DomainRules:\n${domainRulesStats()}\n")
        stats.append("Proxy:\n${proxyStats()}\n")
        stats.append("WireGuard:\n${wireguardStats()}\n")
        stats.append("RPN:\n${rpnStats()}\n")
        return stats.toString()
    }

    fun performConnectivityCheck(controller: Controller, id: String, addrPort: String): Boolean {
        return vpnAdapter?.performConnectivityCheck(controller, id, addrPort) ?: false
    }

    fun performAutoConnectivityCheck(controller: Controller, id: String, mode: String): Boolean {
        return vpnAdapter?.performAutoConnectivityCheck(controller, id, mode) ?: false
    }

    private suspend fun firewallStats(): String {
        return FirewallManager.stats()
    }

    private fun dnsStats(): String {
        return prevDns.joinToString()
    }


    private fun generalStats(): String {
        return appConfig.stats()
    }

    suspend fun getWinByKey(key: String): Proxy? {
        return vpnAdapter?.getWinByKey(key)
    }

    suspend fun getActiveEntitlement(): RpnEntitlement? {
        return vpnAdapter?.getActiveEntitlement()
    }

    suspend fun getWinIdentifier(): String? {
        return vpnAdapter?.getWinIdentifier()
    }

    suspend fun getWinProxyId(): String? {
        return vpnAdapter?.getWinProxyId()
    }

    suspend fun addNewWinServer(key: String): Pair<Boolean, String> {
        return vpnAdapter?.addNewWinServer(key) ?: Pair(false, "adapter is null")
    }

    suspend fun handleRpnHop(key: String, configChanged: Boolean): Pair<Boolean, String> {
        return vpnAdapter?.handleRpnHop(key, configChanged) ?: Pair(false, "adapter is null")
    }

    suspend fun removeWinServer(key: String): Pair<Boolean, String> {
        if (!RemoteServiceConfig.isAutoServerKey(key)) {
            stopRemoteServicesForServer(key)
        }
        return vpnAdapter?.removeWinServer(key) ?: Pair(false, "adapter is null")
    }

    suspend fun refreshRpnProxy(id: String, cause: String = "unknown"): Boolean {
        return vpnAdapter?.refreshRpnProxy(id, cause) ?: false
    }

    suspend fun getRpnClientInfoById(id: String): Client? {
        return vpnAdapter?.getRpnClientInfoById(id)
    }

    suspend fun getWgClientInfoById(id: String): Client? {
        return vpnAdapter?.getWgClientInfoById(id)
    }

    suspend fun reconnectRpnProxy(id: String): Boolean {
        return vpnAdapter?.reconnectRpnProxy(id) ?: false
    }

    private suspend fun proxyStats(): String {
        return ProxyManager.stats()
    }

    private suspend fun ipRulesStats(): String {
        return IpRulesManager.stats()
    }

    private suspend fun domainRulesStats(): String {
        return DomainRulesManager.stats()
    }

    private suspend fun wireguardStats(): String {
        return WireguardManager.stats()
    }

    private suspend fun rpnStats(): String {
        return RpnProxyManager.stats()
    }

    suspend fun crashTun(type: Long) {
        vpnAdapter?.crashTun(type)
    }

    fun screenUnlock() {
        isUserPresent = true
        if (!isAppRunningOnTv()) {
            trafficStatsAggregator.setScreenInteractive(true)
        }
        if (!isAppRunningOnTv() && notifTrafficRefreshPending.compareAndSet(true, false)) {
            ui {
                if (!vpnStopRequested.get() && isForegroundPromoted.get()) {
                    val candidateKey =
                        if (isAppPaused()) null
                        else formatTrafficNotificationText()?.dedupKey
                    if (candidateKey != lastRenderedTrafficNotifKey) {
                        lastActivityNotifUpdateMs.set(elapsedRealtime())
                        notificationManager.notifySafely(
                            SERVICE_ID,
                            updateNotificationBuilder(ensureChannel = false)
                        )
                    }
                }
            }
        }
        io("screenUnlock") {
            // initiate wireguard ping for one wg, catch-all, hop proxies
            val proxies = WireguardManager.getActiveConfigs()
            Logger.i(LOG_TAG_VPN, "rpnProxiesToPing: initiate ping for one-wg/catchall/hop/rpn proxies")
            proxies.forEach { c ->
                val isOneWg = WireguardManager.getOneWireGuardProxyId() == c.getId()
                val isCatchAll = WireguardManager.getActiveCatchAllConfig().any { it.id == c.getId()}
                val isPartOfHop = WgHopManager.isWgEitherHopOrSrc(c.getId())
                if (isOneWg || isCatchAll || isPartOfHop) {
                    val id = ID_WG_BASE + c.getId()
                    if (persistentState.smartPersistentKeepalive) wgProxyPingController.startPing(id)
                    else initiateWgPing(id) // ping once
                }
            }
            if (RpnProxyManager.isRpnActive()) {
                val autoConfig = RpnProxyManager.getAutoServer()
                if (autoConfig?.catchAll == true) {
                    wgProxyPingController.startPing(Backend.RpnWin)
                } else {
                    initiateRpnPing(Backend.RpnWin) // ping once
                }
                // active win proxies will give the kids
                val activeProxyIds = vpnAdapter?.getActiveWinKidsProxies()
                activeProxyIds?.forEach {
                    val config = RpnProxyManager.getCountryConfigByKey(it.removePrefix(Backend.RpnWin))
                    if (config == null) {
                        Logger.e(LOG_TAG_VPN, "rpnProxiesToPing: kids returned from adapter has $it but missing from config")
                        return@forEach
                    }
                    if (config.catchAll) {
                        if (persistentState.smartPersistentKeepalive) wgProxyPingController.startPing(it)
                        else initiateRpnPing(it) // ping once
                    }
                }
            }
        }
    }

    // initiate ping for wg or rpn proxies if smart persistent keepalive is enabled,
    // this will initiate the ping if the proxy is not already running and is one of the following:
    suspend fun handleWgOrRpnProxiesToPing(proxyId: String) {
        if (!RpnProxyManager.isRpnActive() && !WireguardManager.isAnyWgActive()) {
            Logger.w(LOG_TAG_VPN, "rpnProxiesToPing: rpn/wg is not active, skip ping for $proxyId, selected proxy can be lockdown")
            return
        }

        val winId = if (RpnProxyManager.isRpnActive()) VpnController.getWinProxyId() else ""
        val active: Boolean = when {
            proxyId == winId -> {
                val config = RpnProxyManager.getAutoServer()
                if (config == null) {
                    Logger.w(LOG_TAG_VPN, "rpnProxiesToPing: auto config is null")
                    return
                }
                config.isEnabled
            }
            proxyId.startsWith(Backend.RpnWin) -> {
                val config = RpnProxyManager.getCountryConfigByKey(
                    proxyId.removePrefix(Backend.RpnWin)
                ) ?: run {
                    Logger.w(LOG_TAG_VPN, "rpnProxiesToPing: config is null for $proxyId")
                    return
                }
                config.isEnabled
            }
            proxyId.startsWith(ID_WG_BASE) -> {
                val config = try {
                    WireguardManager.getConfigFilesById(
                        proxyId.removePrefix(ID_WG_BASE).toInt()
                    )
                } catch (_: Exception) {
                    null
                } ?: run {
                    Logger.w(LOG_TAG_VPN, "rpnProxiesToPing: config is null for $proxyId")
                    return
                }
                config.isActive
            }
            else -> return
        }

        if (active) {
            Logger.d(LOG_TAG_VPN, "rpnProxiesToPing: start ping for proxy $proxyId")
            wgProxyPingController.startPing(proxyId)
        } else {
            Logger.vv(
                LOG_TAG_VPN,
                "rpnProxiesToPing: proxy $proxyId is not active, skip ping"
            )
        }
    }

    suspend fun memProfile(filepath: String) {
        vpnAdapter?.memProfile(filepath)
    }

    suspend fun cpuProfile(filepath: String) {
        vpnAdapter?.cpuProfile(filepath)
    }

    suspend fun initiateWgPing(proxyId: String) {
        vpnAdapter?.initiateWgPing(proxyId)
    }

    suspend fun initiateRpnPing(proxyId: String) {
        vpnAdapter?.initiateRpnPing(proxyId)
    }

    suspend fun peekTrace(cid: String): String {
        return vpnAdapter?.peekTrace(cid) ?: ""
    }

    suspend fun getAllTraceLogsAsBytes(): ByteArray? {
        return vpnAdapter?.getAllTraceLogsAsBytes()
    }

    fun screenLock() {
        isUserPresent = false
        if (!isAppRunningOnTv()) {
            trafficStatsAggregator.setScreenInteractive(false)
        }
        io("screenLock") {
            // no need to check for catch-all/hop/one-wg while stopping the ping, if pid is not
            // there stopPing is no-op
            val proxies = WireguardManager.getActiveConfigs()
            proxies.forEach { c ->
                val id = ID_WG_BASE + c.getId()
                wgProxyPingController.stopPing(id)
                Logger.d(LOG_TAG_VPN, "rpnProxiesToPing: stop ping for wg proxy $id during screen lock")
            }
            if (RpnProxyManager.isRpnActive()) {
                wgProxyPingController.stopPing(Backend.RpnWin)
                Logger.d(LOG_TAG_VPN, "rpnProxiesToPing: stop ping for auto win proxy during screen lock")
                val activeProxyIds = vpnAdapter?.getActiveWinKidsProxies()
                activeProxyIds?.forEach {
                    val config = RpnProxyManager.getCountryConfigByKey(it.removePrefix(Backend.RpnWin))
                    if (config == null) {
                        Logger.w(LOG_TAG_VPN, "rpnProxiesToPing: kids returned from adapter has $it but missing from config")
                        return@forEach
                    }
                    if (config.catchAll) {
                        wgProxyPingController.stopPing(it)
                        Logger.d(LOG_TAG_VPN, "rpnProxiesToPing: stop ping for catch-all kid proxy $it during screen lock")
                    }
                }
            }
        }
    }

    private fun builderStats(): String {
        val n = Networks(underlyingNetworks, overlayNetworks)
        val (route4, route6) = determineRoutes(n)

        val ipv4NwHandles = n.underlyingNws?.ipv4Net?.map { netid(it.network.networkHandle) } ?: emptyList()
        val ipv6NwHandles = n.underlyingNws?.ipv6Net?.map { netid(it.network.networkHandle) } ?: emptyList()
        val linkAddresses4 = n.underlyingNws?.ipv4Net?.map { it.linkProperties?.linkAddresses?.filter { IPAddressString(it.address.hostAddress).isIPv4 } } ?: emptyList()
        val linkAddresses6 = n.underlyingNws?.ipv6Net?.map { it.linkProperties?.linkAddresses?.filter { IPAddressString(it.address.hostAddress).isIPv6 } } ?: emptyList()
        val link4Mtu = if (isAtleastQ()) n.underlyingNws?.ipv4Net?.map { it.linkProperties?.mtu ?: 0 } ?: listOf(-1) else listOf(-1)
        val link6Mtu = if (isAtleastQ()) n.underlyingNws?.ipv6Net?.map { it.linkProperties?.mtu ?: 0 } ?: listOf(-1) else listOf(-1)
        val ssid = getUnderlyingSsid() ?: "N/A"

        val linkAddr4String = if (linkAddresses4.isEmpty()) {
            "N/A"
        } else {
            linkAddresses4.joinToString(", ") { it?.joinToString(", ") { addr -> addr.address.hostAddress } ?: "N/A" }
        }
        val linkAddr6String = if (linkAddresses6.isEmpty()) {
            "N/A"
        } else {
            linkAddresses6.joinToString(", ") { it?.joinToString(", ") { addr -> addr.address.hostAddress } ?: "N/A" }
        }
        val vpnServiceLockdown = if (isAtleastQ()) {
            isLockdownEnabled
        } else {
            ">Q"
        }
        val sb = StringBuilder()
        sb.append("  $builderStats\n")
        sb.append("   builderRoutes: ${builderRoutes}\n")
        sb.append("   fd: ${testFd.get()}\n")
        sb.append("   dns: ${dnsStats()}\n")
        sb.append("   stall: ${persistentState.stallOnNoNetwork}\n")
        sb.append("   setUnderlyingNws: $tunUnderlyingNetworks\n")
        sb.append("   loopback: ${persistentState.routeRethinkInRethink}\n")
        sb.append("   lockdown: ${isLockdown()}/${underlyingNetworks?.vpnLockdown ?: "null"}/$vpnServiceLockdown\n")
        sb.append("   Restart mechanism: ${persistentState.vpnBuilderPolicy}\n")
        sb.append("   Underlay\n")
        sb.append("      4: ${n.underlyingNws?.ipv4Net?.size}\n")
        sb.append("      6: ${n.underlyingNws?.ipv6Net?.size}\n")
        sb.append("      vpnRoutes: ${n.underlyingNws?.vpnRoutes}\n")
        sb.append("      useActive: ${n.underlyingNws?.useActive}\n")
        sb.append("      mtu: ${n.underlyingNws?.minMtu}\n")
        sb.append("   Overlay\n")
        sb.append("      4: ${n.overlayNws.has4}\n")
        sb.append("      6: ${n.overlayNws.has6}\n")
        sb.append("      mtu:${n.overlayNws.mtu}\n")
        sb.append("      determine4: $route4\n")
        sb.append("      determine6: $route6\n")
        sb.append("   Net ID\n")
        sb.append("      4: $ipv4NwHandles\n")
        sb.append("      6: $ipv6NwHandles\n")
        sb.append("   Link Addresses\n")
        sb.append("      4: $linkAddr4String\n")
        sb.append("      6: $linkAddr6String\n")
        sb.append("   Link MTU\n")
        sb.append("      4: $link4Mtu\n")
        sb.append("      6: $link6Mtu\n")
        sb.append("   SSID: $ssid\n")
        return sb.toString()
    }

    fun isUnderlyingVpnNetworkEmpty(): Boolean {
        val tunUnderlyingNetworks = tunUnderlyingNetworks ?: return false
        // return the current underlying networks in the vpn adapter
        return tunUnderlyingNetworks.isEmpty()
    }

    /*override fun onUnbind(intent: Intent?): Boolean {
        Logger.w(LOG_TAG_VPN, "onUnbind, stop vpn adapter")
        // onUnbind is called when the vpn is disconnected by signalStopService or if
        // some other vpn service is started by the user, so stop the vpn adapter in onUnbind which
        // will close tunFd which is a prerequisite for onDestroy()
        stopVpnAdapter()
        return super.onUnbind(intent)
    }*/

    @RequiresApi(VERSION_CODES.Q)
    private fun handleFirewallBubbleIfNeeded() {
        if (!persistentState.firewallBubbleEnabled) {
            Logger.w(TAG, "Bubble disabled by user")
            unobserveBubbleBlockedConns()
            BubbleHelper.dismissBubble(this)
            return
        }

        // A notification (and therefore a bubble) cannot be shown without the
        // POST_NOTIFICATIONS permission on Android 13+. Treat it the same as disabled.
        if (!BubbleHelper.isNotificationPermissionGranted(this)) {
            Logger.w(TAG, "Notification permission not granted; not showing bubble")
            unobserveBubbleBlockedConns()
            BubbleHelper.dismissBubble(this)
            return
        }

        initializeBubble()
    }

    private fun unobserveBubbleBlockedConns() {
        if (this::blockedConnsObserver.isInitialized) {
            connTrackRepository.getBlockedConnectionsCountLiveData().removeObserver(blockedConnsObserver)
        }
        lastBlockedCount = -1
        Logger.i(TAG, "Bubble observer removed")
    }

    @RequiresApi(VERSION_CODES.Q)
    private fun initializeBubble() {
        io("bubbleInit") {
            try {
                // ShortcutManagerCompat / NotificationManager calls inside showBubble() are
                // synchronous binder IPC to system_server and can stall for seconds when it
                // is busy; run them off the main thread to avoid ANRs during onCreate().
                // Request bubble. Bubbles are always backed by a notification, but we suppress the
                // shade entry via BubbleMetadata#setSuppressNotification(true).
                val eligible = BubbleHelper.showBubble(this@BraveVPNService, persistentState)
                Logger.i(TAG, "Bubble notification posted (eligible=$eligible)")

                // If the coroutine was cancelled while showBubble() was executing (e.g. VPN
                // stopped), dismiss the just-posted bubble and rethrow; do not install
                // observers on a torn-down service.
                currentCoroutineContext().ensureActive()

                withContext(Dispatchers.Main) {
                    // If not eligible, do not install observers / update loops.
                    // Do not post any fallback notification (bubble-only UX).
                    if (!eligible) {
                        unobserveBubbleBlockedConns()
                        return@withContext
                    }

                    blockedConnsObserver = makeFirewallBlockedConnsObserver()
                    connTrackRepository.getBlockedConnectionsCountLiveData()
                        .observeForever(blockedConnsObserver)
                }
            } catch (e: CancellationException) {
                Logger.w(TAG, "Bubble init cancelled; dismissing bubble: ${e.message}")
                try {
                    BubbleHelper.dismissBubble(this@BraveVPNService)
                } catch (ex: Exception) {
                    Logger.w(TAG, "err dismissing bubble: ${ex.message}")
                }
                throw e
            } catch (e: Exception) {
                Logger.e(TAG, "Bubble init failed: ${e.message}", e)
            }
        }
    }
    private var lastBlockedCount = -1
    @RequiresApi(VERSION_CODES.Q)
    private fun makeFirewallBlockedConnsObserver(): Observer<Int> {
        return Observer { t ->
            // If user disabled bubble (or it was auto-disabled), stop observing.
            if (!persistentState.firewallBubbleEnabled) {
                try {
                    BubbleHelper.dismissBubble(this)
                    removeBubbleObserver()
                } catch (e: Exception) {
                    Logger.w(TAG, "err stopping bubble observer: ${e.message}")
                }
                return@Observer
            }

            if (t != lastBlockedCount) {
                // Pass persistentState so it can be disabled if bubbles are not allowed
                BubbleHelper.updateBubble(this, t, persistentState)
                lastBlockedCount = t
                Logger.d(TAG, "Bubble updated: $t blocked")

                // updateBubble can flip the toggle off (permission revoked). If that happened,
                // stop observing and clean up.
                if (!persistentState.firewallBubbleEnabled) {
                    BubbleHelper.dismissBubble(this)
                    removeBubbleObserver()
                }
            }
        }
    }

    @RequiresApi(VERSION_CODES.Q)
    private fun removeBubbleObserver() {
        if (this::blockedConnsObserver.isInitialized) {
            connTrackRepository.getBlockedConnectionsCountLiveData().removeObserver(blockedConnsObserver)
        }
        lastBlockedCount = -1
        Logger.i(TAG, "Bubble observer removed")
    }
}
