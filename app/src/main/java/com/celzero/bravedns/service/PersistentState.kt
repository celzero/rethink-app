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

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import com.celzero.bravedns.R
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.DnsCryptRelayEndpoint
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.net.go.RemoteServiceConfig
import com.celzero.bravedns.net.go.RemoteServicePortPair
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.ui.activity.AntiCensorshipActivity
import com.celzero.bravedns.ui.bottomsheet.BlockFreeDnsModeBottomSheet
import com.celzero.bravedns.ui.stats.StatsViewMode
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.INIT_TIME_MS
import com.celzero.bravedns.util.Constants.Companion.INVALID_PORT
import com.celzero.bravedns.util.FirebaseErrorReporting
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.LogLifespan
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.PcapMode
import com.celzero.bravedns.util.ResourceRecordTypes
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastR
import hu.autsoft.krate.SimpleKrate
import hu.autsoft.krate.booleanPref
import hu.autsoft.krate.default.withDefault
import hu.autsoft.krate.intPref
import hu.autsoft.krate.longPref
import hu.autsoft.krate.stringPref
import org.koin.core.component.KoinComponent

class PersistentState(context: Context) : SimpleKrate(context), KoinComponent {

    // constructor param promoted to a property so it is accessible from
    // methods (SimpleKrate in krate 2.0.0 does not expose the context)
    private val appContext: Context = context

    companion object {
        const val BRAVE_MODE = "brave_mode"
        const val BACKGROUND_MODE = "background_mode"
        const val LOCAL_BLOCK_LIST = "enable_local_list"
        const val LOCAL_BLOCK_LIST_STAMP = "local_block_list_stamp"
        const val LOCAL_BLOCK_LIST_UPDATE = "local_block_list_downloaded_time"
        const val PROXY_TYPE = "proxy_proxytype"
        const val CUSTOM_SOCKS5_ENABLED = "proxy_custom_socks5_enabled"
        const val CUSTOM_HTTP_ENABLED = "proxy_custom_http_enabled"
        const val ORBOT_ENABLED = "proxy_orbot_enabled"
        const val ORBOT_PROXY_TYPE = "proxy_orbot_type"
        const val NETWORK = "add_all_networks_to_vpn"
        const val NOTIFICATION_ACTION = "notification_action"
        const val SHOW_NOTIFICATION_TRAFFIC_STATS = "show_notification_traffic_stats"
        const val LOCAL_LOGS = "local_logs"
        const val DNS_CHANGE = "connected_dns_name"
        const val INTERNET_PROTOCOL = "internet_protocol"
        const val PROTOCOL_TRANSLATION = "protocol_translation"
        const val DEFAULT_DNS_SERVER = "default_dns_query"
        const val PCAP_MODE = "pcap_mode"
        const val PCAP_FILE_PATH = "pcap_file_path"
        const val PCAP_START_TIME = "pcap_start_time"
        const val REMOTE_BLOCKLIST_UPDATE = "remote_block_list_downloaded_time"
        const val DNS_ALG = "dns_alg"
        const val SPLIT_DNS = "split_dns"
        const val PROXY_DNS = "proxy_dns"
        const val BLOCK_FREE_DNS_MODE = "block_free_dns_mode"
        const val APP_TRIGGER_PACKAGES = "app_trigger_packages"
        const val DNS_TASKER_AUTOMATION_ENABLED = "dns_tasker_automation_enabled"
        const val APP_VERSION = "app_version"
        const val PRIVATE_IPS = "private_ips"
        const val EXCLUDE_CARRIER_IPS = "exclude_carrier_ips"
        const val RETHINK_IN_RETHINK = "route_rethink_in_rethink"
        const val PREVENT_DNS_LEAKS = "prevent_dns_leaks"
        const val CONNECTIVITY_CHECKS = "connectivity_check"
        const val PERFORM_AUTO_NETWORK_CONNECTIVITY_CHECKS = "perform_auto_network_connectivity_checks"
        const val NOTIFICATION_PERMISSION = "notification_permission_request"
        const val EXCLUDE_APPS_IN_PROXY = "exclude_apps_in_proxy"
        const val BIOMETRIC_AUTH = "biometric_authentication"
        const val ANTI_CENSORSHIP_TYPE = "dial_strategy"
        const val RETRY_STRATEGY = "retry_strategy"
        const val ENDPOINT_INDEPENDENCE = "endpoint_independence"
        const val TCP_KEEP_ALIVE = "tcp_keep_alive"
        const val USE_SYSTEM_DNS_FOR_UNDELEGATED_DOMAINS = "use_system_dns_for_undelegated_domains"
        const val NETWORK_ENGINE_EXPERIMENTAL = "network_engine_experimental"
        const val USE_RPN = "rpn_state"
        const val RPN_MODE = "rpn_mode"
        const val DIAL_TIMEOUT_SEC = "dial_timeout_sec"
        const val AUTO_DIALS_PARALLEL = "auto_dials_parallel"
        const val STALL_ON_NO_NETWORK = "fail_open_on_no_network"
        const val TUN_NETWORK_POLICY = "tun_network_handling_policy"
        const val USE_MAX_MTU = "use_max_mtu"
        const val SET_VPN_BUILDER_TO_METERED = "set_vpn_builder_to_metered"
        const val ALLOW_BYPASS = "allow_bypass"

        // SE Proxy for Anti-Censorship
        const val AUTO_PROXY_ENABLED = "auto_proxy_enabled"

        // Custom LAN IP settings for VPN tunnel
        const val CUSTOM_LAN_MODE_IPS_CHANGED = "custom_lan_mode_ip_changed"

        const val FIREWALL_BUBBLE = "pref_firewall_bubble_enabled"

        // RPN server-side DNS mode (0=Default, 1=AntiAd, 2=Parental, 3=Security)
        const val RPN_DNS_URL = "rpn_dns_mode"

        // CSV of DnsMode.tunType values selected in the multi-select DNS filter UI
        // e.g. "default", "privacy,family", "privacy,family,security"
        const val RPN_DNS_TUN_TYPES = "rpn_dns_tun_types"

        // debug-only remote service (connect a laptop) listener settings
        const val REMOTE_SVC_SOCKS5_PORT = "remote_svc_socks5_port"
        const val REMOTE_SVC_SOCKS5_USER = "remote_svc_socks5_user"
        const val REMOTE_SVC_SOCKS5_PASSWORD = "remote_svc_socks5_password"
        const val REMOTE_SVC_HTTP_PORT = "remote_svc_http_port"
        const val REMOTE_SVC_HTTP_USER = "remote_svc_http_user"
        const val REMOTE_SVC_HTTP_PASSWORD = "remote_svc_http_password"
        const val REMOTE_SVC_SERVER_PORTS = "remote_svc_server_ports"

        // -1 = no override; other values = ProtoTranslationMode.id override
        const val ADV_SETTINGS_FORCE_PT_MODE_ID = "adv_setting_force_pt_mode_id"

        // Guided tour version bump this constant to re-show the tour after major UI changes.
        // Any stored version lower than this will cause the tour to re-trigger.
        // v2: added Rethink+ premium nav-item step (step 6) + fixed tour button text contrast.
        // v3: rewrote step copy; firewall step now targets the apps card; added Universal &
        // Per-App Rules step targeting the firewall card.
        const val GUIDED_TOUR_CURRENT_VERSION = 3

        // RPN (ServerSelection) onboarding tour version. Bump to re-show the premium
        // RPN onboarding to existing subscribers after a major dashboard UI change.
        // v1: initial post-purchase onboarding (quick tiles, relay, bypass, per-app
        // routing, stats, DNS-filter settings).
        const val RPN_ONBOARDING_CURRENT_VERSION = 1

        const val FLOOD_WIREGUARD = "flood_wireguard"

        const val SOCKET_BUFFER_SIZE_BYTES = "socket_buffer_size_bytes"

        const val INCLUDE_FILE_TRACE = "include_file_trace"

        const val GO_MAX_MEMORY = "go_max_memory"

        // SAF tree URI (content://...) of the directory chosen by the user to store
        // memory-profile heap dumps. Empty when the user hasn't picked a location yet.
        const val MEMORY_PROFILE_DIR_URI = "memory_profile_dir_uri"

        // VPN auto-restart preferences
        const val VPN_AUTO_RESTART_MINUTES = "vpn_auto_restart_minutes"
        const val VPN_AUTO_RESTART_SCHEDULED_AT_MS = "vpn_auto_restart_scheduled_at_ms"
        const val VPN_AUTO_RESTART_GENERATION = "vpn_auto_restart_generation"
        const val VPN_AUTO_RESTART_STATE_PREFS = "vpn_auto_restart_state"
        const val DEFAULT_VPN_AUTO_RESTART_MINUTES = 0

        // Default custom LAN IPs for the VPN tunnel (used with the withDefault{} values
        // above and by restoreTunnelSettingsDefaults())
        private const val DEFAULT_LAN_GATEWAY_IPV4 = "10.111.222.1/24"
        private const val DEFAULT_LAN_GATEWAY_IPV6 = "fd66:f83a:c650::1/120"
        private const val DEFAULT_LAN_ROUTER_IPV4 = "10.111.222.2/32"
        private const val DEFAULT_LAN_ROUTER_IPV6 = "fd66:f83a:c650::2/128"
        private const val DEFAULT_LAN_DNS_IPV4 = "10.111.222.3/32"
        private const val DEFAULT_LAN_DNS_IPV6 = "fd66:f83a:c650::3/128"

        // Default socket buffer size: 512 KB (512 * 1024)
        private const val DEFAULT_SOCKET_BUFFER_SIZE_BYTES = 524288

        // Default VPN builder network policy (0 = auto)
        private const val DEFAULT_VPN_BUILDER_POLICY = 0
    }

    // when vpn is started by the user, this is set to true; set to false when user stops
    // the vpn. In case vpn crashes, this value remains true, which is expected.
    private var _vpnEnabled by booleanPref("enabled").withDefault<Boolean>(false)

    // OOBE (out-of-the-box experience) screens are shown if the user
    // launches the app for the very first time (after install or post clear-data)
    var firstTimeLaunch by booleanPref("is_first_time_launch").withDefault<Boolean>(true)

    // One among AppConfig.BraveMode enum; 2's default, which is BraveMode.DNS_FIREWAL
    var braveMode by intPref("brave_mode").withDefault<Int>(AppConfig.BraveMode.DNS_FIREWALL.mode)

    // Default duration (in minutes) when pausing protection directly from Home
    var pauseDurationMinutes by intPref("pause_duration_minutes").withDefault<Int>(15)

    // enable / disable logging dns and tcp/udp connections to db
    var logsEnabled by booleanPref(LOCAL_LOGS).withDefault<Boolean>(true)

    // the last-set app version; useful to detect an update where the current
    // app version is going to be greater than the one stored, and so, update flow
    // can be triggered accordingly, if any,
    var appVersion by intPref("app_version").withDefault<Int>(0)

    // Last known time when app update checks were done (successful?)
    var lastAppUpdateCheck by longPref("app_update_last_check").withDefault<Long>(0)

    // total blocklists set by the user for RethinkDNS+ (server-side dns blocking)
    private var numberOfRemoteBlocklists by intPref("remote_block_list_count").withDefault<Int>(0)

    // total blocklists set by the user (on-device dns blocking)
    var numberOfLocalBlocklists by intPref("local_block_list_count").withDefault<Int>(0)

    // whether all udp connection except dns must be dropped
    private var _udpBlocked by
        booleanPref("block_udp_traffic_other_than_dns").withDefault<Boolean>(false)

    // user chosen blocklists stored custom dictionary indexed in base64
    var localBlocklistStamp by
        stringPref("local_block_list_stamp")
            .withDefault<String>("")

    // whether to drop packets when the source app originating the reqs couldn't be determined
    private var _blockUnknownConnections by
        booleanPref("block_unknown_connections").withDefault<Boolean>(false)

    // whether user has enable on-device blocklists
    var blocklistEnabled by
        booleanPref("enable_local_list").withDefault<Boolean>(false)

    // set when an explicit downloadLocalBlocklist(..., enableOnSuccess = true) joins an
    // already-running local download (e.g. auto-recovery with enableOnSuccess = false)
    var pendingEnableLocalBlocklistOnDownload by
        booleanPref("pending_enable_local_blocklist_on_download").withDefault<Boolean>(false)

    // the version (which is a unix timestamp) of the current rethinkdns+ remote blocklist files
    var remoteBlocklistTimestamp by
        longPref("remote_block_list_downloaded_time").withDefault<Long>(INIT_TIME_MS)

    // the version (which is a unix timestamp) of the current on-device blocklist files
    var localBlocklistTimestamp by longPref("local_block_list_downloaded_time").withDefault<Long>(0)

    // user set http proxy port
    var httpProxyPort by intPref("http_proxy_port").withDefault<Int>(INVALID_PORT)

    // user set http proxy ip / hostname
    var httpProxyHostAddress by
        stringPref("http_proxy_ipaddress").withDefault<String>("http://127.0.0.1:8118")

    // debug-only remote service listener settings; port 0 lets go pick a free port
    var remoteSvcSocks5Port by intPref(REMOTE_SVC_SOCKS5_PORT).withDefault<Int>(RemoteServiceConfig.AUTO_PORT)
    var remoteSvcSocks5User by stringPref(REMOTE_SVC_SOCKS5_USER).withDefault<String>("")
    var remoteSvcSocks5Password by stringPref(REMOTE_SVC_SOCKS5_PASSWORD).withDefault<String>("")
    var remoteSvcHttpPort by intPref(REMOTE_SVC_HTTP_PORT).withDefault<Int>(RemoteServiceConfig.AUTO_PORT)
    var remoteSvcHttpUser by stringPref(REMOTE_SVC_HTTP_USER).withDefault<String>("")
    var remoteSvcHttpPassword by stringPref(REMOTE_SVC_HTTP_PASSWORD).withDefault<String>("")
    var remoteSvcServerPortsJson by stringPref(REMOTE_SVC_SERVER_PORTS).withDefault<String>("")

    fun getRemoteServiceGlobalUser(): String {
        if (remoteSvcSocks5User.isNotBlank() && remoteSvcSocks5Password.isNotBlank()) {
            return remoteSvcSocks5User.trim()
        }
        if (remoteSvcHttpUser.isNotBlank() && remoteSvcHttpPassword.isNotBlank()) {
            return remoteSvcHttpUser.trim()
        }
        return ""
    }

    fun getRemoteServiceGlobalPassword(): String {
        if (remoteSvcSocks5User.isNotBlank() && remoteSvcSocks5Password.isNotBlank()) {
            return remoteSvcSocks5Password
        }
        if (remoteSvcHttpUser.isNotBlank() && remoteSvcHttpPassword.isNotBlank()) {
            return remoteSvcHttpPassword
        }
        return ""
    }

    fun hasRemoteServiceGlobalAuth(): Boolean {
        return getRemoteServiceGlobalUser().isNotBlank() &&
            getRemoteServiceGlobalPassword().isNotBlank()
    }

    fun setRemoteServiceGlobalAuth(user: String, password: String) {
        val trimmedUser = user.trim()
        val effectiveUser = if (trimmedUser.isNotEmpty() && password.isNotBlank()) trimmedUser else ""
        val effectivePass = if (effectiveUser.isNotEmpty()) password else ""
        remoteSvcSocks5User = effectiveUser
        remoteSvcSocks5Password = effectivePass
        remoteSvcHttpUser = effectiveUser
        remoteSvcHttpPassword = effectivePass
    }

    fun getRemoteServicePort(
        serverKey: String,
        type: GoVpnAdapter.RemoteServiceType
    ): Int {
        return RemoteServiceConfig.configuredPort(
            serverKey = serverKey,
            type = type,
            autoSocks5Port = remoteSvcSocks5Port,
            autoHttpPort = remoteSvcHttpPort,
            serverPortsJson = remoteSvcServerPortsJson
        )
    }

    fun getAllRemoteServicePorts(): Map<String, RemoteServicePortPair> {
        val map = linkedMapOf<String, RemoteServicePortPair>()
        map[RemoteServiceConfig.AUTO_KEY] = RemoteServicePortPair(
            socks5Port = remoteSvcSocks5Port,
            httpPort = remoteSvcHttpPort
        )
        map.putAll(RemoteServiceConfig.parseServerPortsJson(remoteSvcServerPortsJson))
        return map
    }

    fun setRemoteServicePorts(
        serverKey: String,
        socks5Port: Int,
        httpPort: Int
    ) {
        val norm = RemoteServiceConfig.normalizeServerKey(serverKey)
        if (norm == RemoteServiceConfig.AUTO_KEY) {
            remoteSvcSocks5Port = socks5Port
            remoteSvcHttpPort = httpPort
            return
        }
        val map = RemoteServiceConfig.parseServerPortsJson(remoteSvcServerPortsJson).toMutableMap()
        val matchingKeys = map.keys.filter { it.equals(norm, ignoreCase = true) }
        matchingKeys.forEach { map.remove(it) }
        val pair = RemoteServicePortPair(socks5Port = socks5Port, httpPort = httpPort)
        if (!pair.isAllAuto) {
            map[norm] = pair
        }
        remoteSvcServerPortsJson = RemoteServiceConfig.encodeServerPortsJson(map)
    }

    fun removeRemoteServicePorts(serverKey: String) {
        val norm = RemoteServiceConfig.normalizeServerKey(serverKey)
        if (norm == RemoteServiceConfig.AUTO_KEY) return
        val map = RemoteServiceConfig.parseServerPortsJson(remoteSvcServerPortsJson).toMutableMap()
        val matchingKeys = map.keys.filter { it.equals(norm, ignoreCase = true) }
        if (matchingKeys.isNotEmpty()) {
            matchingKeys.forEach { map.remove(it) }
            remoteSvcServerPortsJson = RemoteServiceConfig.encodeServerPortsJson(map)
        }
    }

    fun clearNonAutoRemoteServicePorts() {
        remoteSvcServerPortsJson = ""
    }

    fun buildRemoteServiceConfig(
        serverKey: String,
        type: GoVpnAdapter.RemoteServiceType
    ): RemoteServiceConfig? {
        val hasHalfSocksAuth = remoteSvcSocks5User.isNotBlank() != remoteSvcSocks5Password.isNotBlank()
        val hasHalfHttpAuth = remoteSvcHttpUser.isNotBlank() != remoteSvcHttpPassword.isNotBlank()
        if (!hasRemoteServiceGlobalAuth() && (hasHalfSocksAuth || hasHalfHttpAuth)) {
            return null
        }
        val config = RemoteServiceConfig(
            port = getRemoteServicePort(serverKey, type),
            userName = getRemoteServiceGlobalUser(),
            password = getRemoteServiceGlobalPassword()
        )
        return if (config.isValid) config else null
    }

    // whether the apps can bypass the tunnel on-demand
    // default: true for play store flavor
    var allowBypass by booleanPref("allow_bypass").withDefault<Boolean>(Utilities.isPlayStoreFlavour())

    // user set among AppConfig.DnsType enum; RETHINK_REMOTE is default which is Rethink-DoH
    var dnsType by
        intPref("dns_type")
            .withDefault<Int>(AppConfig.DnsType.RETHINK_REMOTE.type)

    // whether the app must attempt to startup on reboot if it was running before shutdown
    var prefAutoStartBootUp by booleanPref("auto_start_on_boot").withDefault<Boolean>(true)

    // duration in minutes after which the VPN should auto-restart when stopped by the user (0 = off)
    var vpnAutoRestartMinutes by
        intPref(VPN_AUTO_RESTART_MINUTES).withDefault<Int>(DEFAULT_VPN_AUTO_RESTART_MINUTES)

    /** Device-local persisted snapshot of the auto-restart generation and display deadline. */
    internal data class AutoRestartState(val generation: Long, val scheduledAtMs: Long)

    // Dedicated device-local SharedPreferences so generation and deadline commit atomically via
    // checked commit() and stay isolated from backup/restore archives.
    private val autoRestartPrefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(VPN_AUTO_RESTART_STATE_PREFS, Context.MODE_PRIVATE)
    }

    // monotonic generation ID persisted across process death for auto-restart identity
    var vpnAutoRestartGeneration: Long
        get() = autoRestartPrefs.getLong(VPN_AUTO_RESTART_GENERATION, 0L)
        set(value) {
            if (!autoRestartPrefs.edit().putLong(VPN_AUTO_RESTART_GENERATION, value).commit()) {
                Logger.w(
                    Logger.LOG_TAG_VPN,
                    "PersistentState: failed to commit auto-restart generation ($value)"
                )
            }
        }

    // user set preference whether firewall should block all connections when device is locked
    private var _blockWhenDeviceLocked by booleanPref("screen_state").withDefault<Boolean>(false)

    // whether to block connections from apps not in the foreground
    private var _blockAppWhenBackground by
        booleanPref("background_mode").withDefault<Boolean>(false)

    // whether to check for app updates once-a-week (on website / play-store builds)
    var checkForAppUpdate by booleanPref("check_for_app_update").withDefault<Boolean>(true)

    // last connected dns label name and url
    var connectedDnsName by
        stringPref("connected_dns_name")
            .withDefault<String>(context.getString(R.string.default_dns_name))

    // the current light/dark theme; 0's the default which is "Set by System"
    var theme by intPref("app_theme").withDefault<Int>(0)

    // user selected notification action type, ref: Constants#NOTIFICATION_ACTION_STOP
    var notificationActionType by intPref("notification_action").withDefault<Int>(0)

    // add all networks (say, both wifi / mobile) with internet capability to the vpn tunnel
    var useMultipleNetworks by booleanPref("add_all_networks_to_vpn").withDefault<Boolean>(false)

    // user selected proxy type (e.g., http, socks5)
    var proxyType by
        stringPref("proxy_proxytype").withDefault<String>(AppConfig.ProxyType.NONE.name)

    // user selected proxy provider, as of now two providers (custom, orbot)
    var proxyProvider by
        stringPref("proxy_proxyprovider").withDefault<String>(AppConfig.ProxyProvider.NONE.name)

    // custom socks5 is tracked apart from proxyProvider/proxyType so that it can run
    // alongside wireguard (or any other provider); see AppConfig#isCustomSocks5Enabled
    var customSocks5Enabled by booleanPref(CUSTOM_SOCKS5_ENABLED).withDefault<Boolean>(false)

    // when true, custom socks5 routes all apps alongside any other active proxies
    var customSocks5AllApps by booleanPref("proxy_custom_socks5_all_apps").withDefault<Boolean>(false)

    // set once the legacy CUSTOM/SOCKS5 provider state has been moved to customSocks5Enabled
    var customSocks5Migrated by booleanPref("proxy_custom_socks5_migrated").withDefault<Boolean>(false)

    // custom http is tracked apart from proxyProvider/proxyType so it can run alongside all other proxies
    var customHttpEnabled by booleanPref(CUSTOM_HTTP_ENABLED).withDefault<Boolean>(false)

    // when true, custom http routes all apps alongside any other active proxies
    var customHttpAllApps by booleanPref("proxy_custom_http_all_apps").withDefault<Boolean>(false)

    // comma-separated per-profile custom proxy IDs (e.g. "S51,HTTP2") with route-all-apps enabled
    var customProxyAllAppsIds by stringPref("proxy_custom_all_apps_ids").withDefault<String>("")

    // set once legacy per-protocol all-apps flags have been migrated into customProxyAllAppsIds
    var customProxyAllAppsMigrated by booleanPref("proxy_custom_all_apps_migrated").withDefault<Boolean>(false)

    // orbot is tracked apart from proxyProvider/proxyType so it can run alongside all other proxies
    var orbotEnabled by booleanPref(ORBOT_ENABLED).withDefault<Boolean>(false)

    // selected orbot mode (SOCKS5, HTTP, HTTP_SOCKS5, NONE)
    var orbotProxyType by
        stringPref(ORBOT_PROXY_TYPE).withDefault<String>(AppConfig.ProxyType.NONE.name)

    // wireguard active state persisted independently of proxyProvider/proxyType
    var wireguardEnabled by booleanPref("proxy_wireguard_enabled").withDefault<Boolean>(false)

    // set once legacy WIREGUARD, CUSTOM/HTTP, and ORBOT provider states have been migrated
    var multiProxyMigrated by booleanPref("proxy_multi_migrated").withDefault<Boolean>(false)

    // the last collected app exit info's timestamp
    var lastAppExitInfoTimestamp by longPref("prev_trace_timestamp").withDefault<Long>(INIT_TIME_MS)

    // fetch fav icons for domains in dns request
    var fetchFavIcon by
        booleanPref("fav_icon_enabled").withDefault<Boolean>(!Utilities.isFdroidFlavour())

    // whether to show "what's new" chip on the homescreen, usually
    // shown after a update and until the user dismisses it
    var showWhatsNewChip by booleanPref("show_whats_new_chip").withDefault<Boolean>(true)

    // block dns which are not resolved by app
    private var _disallowDnsBypass by booleanPref("disallow_dns_bypass").withDefault<Boolean>(false)

    // trap all packets on port 53 to be sent to a dns endpoint or just the packets sent to vpn's
    // dns-ip
    var preventDnsLeaks by booleanPref("prevent_dns_leaks").withDefault<Boolean>(true)

    // block all newly installed apps
    private var _blockNewlyInstalledApp by booleanPref("block_new_app").withDefault<Boolean>(false)

    // user setting to use custom download manager or android's default download manager
    // default: true, i.e., use in-build download manager, as we see lot of failures with
    // android's download manager because of the blocking nature of the app
    var useCustomDownloadManager by
        booleanPref("use_custom_download_managet").withDefault<Boolean>(true)

    // custom download manager's last generated id
    var customDownloaderLastGeneratedId by
        longPref("custom_downloader_last_generated_id").withDefault<Long>(0)

    // last download failure reason
    var lastDownloadFailureReason by
        stringPref("last_download_failure_reason").withDefault<String>("")

    // android download manager's active download ids (comma-separated)
    var androidDownloadManagerIds by
        stringPref("android_download_manager_ids").withDefault<String>("")

    // local timestamp for which the update is available
    var newestLocalBlocklistTimestamp by
        longPref("local_blocklist_update_ts").withDefault<Long>(INIT_TIME_MS)

    // remote timestamp for which the update is available
    var newestRemoteBlocklistTimestamp by
        longPref("remote_blocklist_update_ts").withDefault<Long>(INIT_TIME_MS)

    // auto-check for blocklist update periodically (once in a day)
    var periodicallyCheckBlocklistUpdate by
        booleanPref("check_blocklist_update").withDefault<Boolean>(false)

    // user-preferred Internet Protocol type, default IPv4
    var internetProtocolType by
        intPref(INTERNET_PROTOCOL)
            .withDefault<Int>(InternetProtocol.IPv4.id)

    // user-preferred 6to4 protocol translation, on IPv6 mode (default: PTMODEAUTO)
    var protocolTranslationType by booleanPref(PROTOCOL_TRANSLATION).withDefault<Boolean>(false)

    // filter IPv6 compatible IPv4 address in custom ips
    var filterIpv4inIpv6 by booleanPref("filter_ip4_ipv6").withDefault<Boolean>(true)

    // universal firewall settings to block all http connections
    private var _blockHttpConnections by
        booleanPref("block_http_connections").withDefault<Boolean>(false)

    // universal firewall settings to block all metered connections
    private var _blockMeteredConnections by
        booleanPref("block_metered_connections").withDefault<Boolean>(false)

    // universal firewall settings to lockdown all apps
    private var _universalLockdown by booleanPref("universal_lockdown").withDefault<Boolean>(false)

    // notification permission request (Android 13 ana above)
    var shouldRequestNotificationPermission by
        booleanPref("notification_permission_request").withDefault<Boolean>(true)

    // make notification persistent (Android 13 and above), default false
    var persistentNotification by booleanPref("persistent_notification").withDefault<Boolean>(false)

    // show traffic and blocked activity summary in the ongoing VPN notification
    var showNotificationTrafficStats by
        booleanPref(SHOW_NOTIFICATION_TRAFFIC_STATS).withDefault<Boolean>(true)

    // biometric authentication TODO: remove this
    var biometricAuth by booleanPref("biometric_authentication").withDefault<Boolean>(false)

    // bio-metric authentication type
    var biometricAuthType by intPref("biometric_authentication_type").withDefault<Int>(0)

    // enable dns alg
    var enableDnsAlg by booleanPref("dns_alg").withDefault<Boolean>(false)

    // default dns url
    var defaultDnsUrl by stringPref("default_dns_query").withDefault<String>(Constants.DEFAULT_DNS_LIST[1].url)

    // packet capture type
    var pcapMode by intPref("pcap_mode").withDefault<Int>(PcapMode.NONE.id)

    // packet capture file path
    var pcapFilePath by stringPref("pcap_file_path").withDefault<String>("")

    // epoch ms when packet capture to file was last enabled, 0 when not active
    var pcapStartTime by longPref(PCAP_START_TIME).withDefault<Long>(0L)

    // dns caching in tunnel
    var enableDnsCache by booleanPref("dns_cache").withDefault<Boolean>(true)

    // private ips, default false (route private ips to tunnel)
    var privateIps by booleanPref("private_ips").withDefault<Boolean>(Utilities.isPlayStoreFlavour())

    // do not route the sim carrier's wi-fi calling ip ranges, on by default only on play-store builds
    var excludeCarrierIps by booleanPref("exclude_carrier_ips").withDefault<Boolean>(Utilities.isPlayStoreFlavour())

    // biometric last auth time
    var biometricAuthTime by longPref("biometric_auth_time").withDefault<Long>(INIT_TIME_MS)

    // go logger level, default 3 -> info
    var goLoggerLevel by longPref("go_logger_level").withDefault<Long>(3)

    // log lifespan, default 7 days
    var logLifespan by longPref("log_lifespan").withDefault<Long>(LogLifespan.SEVEN_DAYS.id)

    // firewall bubble feature toggle
    var firewallBubbleEnabled by booleanPref("pref_firewall_bubble_enabled").withDefault<Boolean>(false)

    // previous data usage check timestamp
    var prevDataUsageCheck by longPref("prev_data_usage_check").withDefault<Long>(INIT_TIME_MS)

    // route rethink in rethink
    var routeRethinkInRethink by booleanPref("route_rethink_in_rethink").withDefault<Boolean>(false)

    // perform connectivity checks
    var connectivityChecks by
        booleanPref("connectivity_check").withDefault<Boolean>(Utilities.isPlayStoreFlavour())

    // proxy dns requests over proxy
    var proxyDns by booleanPref(PROXY_DNS).withDefault<Boolean>(true)

    // exclude apps which are configured in proxy (socks5, http, dns proxy)
    var excludeAppsInProxy by booleanPref("exclude_apps_in_proxy").withDefault<Boolean>(true)

    var pingv4Ips by stringPref("ping_ipv4_ips").withDefault<String>(Constants.ip4probes.joinToString(","))

    var pingv6Ips by stringPref("ping_ipv6_ips").withDefault<String>(Constants.ip6probes.joinToString(","))

    var pingv4Url by stringPref("ping_ipv4_url").withDefault<String>(Constants.urlV4probes.joinToString(","))

    var pingv6Url by stringPref("ping_ipv6_url").withDefault<String>(Constants.urlV6probes.joinToString(","))


    // anti-censorship type (auto, split_tls, split_tcp, desync)
    var dialStrategy by intPref("dial_strategy").withDefault<Int>(AntiCensorshipActivity.DialStrategies.SPLIT_AUTO.mode)

    // retry strategy type (before split, after split, never)
    var retryStrategy by intPref("retry_strategy").withDefault<Int>(AntiCensorshipActivity.RetryStrategies.RETRY_AFTER_SPLIT.mode)

    // randomize listen port for advanced wireguard configuration, default false
    // restart of tunnel when wireguard is enabled is required to randomize the port to work properly
    // this is not a user facing option, but a developer option
    var randomizeListenPort by booleanPref("randomize_listen_port").withDefault<Boolean>(true)

    // endpoint independent mapping/filtering
    var endpointIndependence by booleanPref("endpoint_independence").withDefault<Boolean>(false)

    var tcpKeepAlive by booleanPref("tcp_keep_alive").withDefault<Boolean>(false)

    // enable split dns, default on Android R and above, as we can identify app which is sending dns
    var splitDns by booleanPref(SPLIT_DNS).withDefault<Boolean>(isAtleastR())

    // use system dns for undelegatedDomains
    var useSystemDnsForUndelegatedDomains by booleanPref("use_system_dns_for_undelegated_domains").withDefault<Boolean>(false)

    // route dns queries to system dns until the captive portal sign-in completes
    var useSystemDnsOnCaptivePortal by booleanPref("use_system_dns_on_captive_portal").withDefault<Boolean>(true)

    // different modes the rpn proxy can function, see enum RpnMode
    var rpnMode by intPref("rpn_mode").withDefault<Int>(1)

    // current rpn state, see enum RpnState
    var rpnState by intPref("rpn_state").withDefault<Int>(RpnProxyManager.RpnState.DISABLED.id)

    var nwEngExperimentalFeatures by booleanPref("network_engine_experimental").withDefault<Boolean>(false)

    var dialTimeoutSec by intPref("dial_timeout_sec").withDefault<Int>(0)

    // treat only mobile data as metered
    var treatOnlyMobileNetworkAsMetered by booleanPref("treat_only_mobile_nw_as_metered").withDefault<Boolean>(false)

    var autoDialsParallel by booleanPref("auto_dials_parallel").withDefault<Boolean>(false)

    // user setting whether to download ip info for the given ip address
    var downloadIpInfo by booleanPref("download_ip_info").withDefault<Boolean>(Utilities.isPlayStoreFlavour())

    // user setting to allow only added packages can trigger the app
    var appTriggerPackages by stringPref(APP_TRIGGER_PACKAGES).withDefault<String>("")

    // external automation for wireguard related actions (via broadcasts)
    var wgTaskerAutomationEnabled by booleanPref("wg_tasker_automation_enabled").withDefault<Boolean>(false)

    // external automation for dns related actions (via broadcasts)
    var dnsTaskerAutomationEnabled by booleanPref(DNS_TASKER_AUTOMATION_ENABLED).withDefault<Boolean>(false)

    // perform auto or manual network connectivity checks
    var performAutoNetworkConnectivityChecks by booleanPref(PERFORM_AUTO_NETWORK_CONNECTIVITY_CHECKS).withDefault<Boolean>(true)

    // stall on no network
    // TODO: add routes as normal but do not send fd to netstack
    // repopulateTrackedNetworks also fails open see isAnyNwValidated
    var stallOnNoNetwork by booleanPref("fail_open_on_no_network").withDefault<Boolean>(false)

    var newSettings by stringPref("new_settings").withDefault<String>("")
    var newSettingsSeen by stringPref("new_settings_seen").withDefault<String>("")
    var appUpdateTimeTs by longPref("app_update_time_ts").withDefault<Long>(INIT_TIME_MS)

    // 0 - auto, 1 - relaxed, 2 - aggressive, 3 - fixed
    var vpnBuilderPolicy by intPref("tun_network_handling_policy").withDefault<Int>(DEFAULT_VPN_BUILDER_POLICY)

    // Block-free DNS: stored as "TYPE::url" e.g. "DOH::https://dns.google/dns-query"
    // Empty string means no block-free DNS configured
    var blockFreeDns by stringPref("block_free_dns").withDefault<String>("")

    // DNS bypass mode for block-free DNS: 1=fallback, 2=global, 3=auto
    // Default is FALLBACK on Android < 11 (API < 30), AUTO on Android 11+
    var blockFreeDnsMode by intPref(BLOCK_FREE_DNS_MODE).withDefault<Int>(
        if (isAtleastR()) BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO.mode
        else BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK.mode)

    // Firebase error reporting enabled (only for play and website variants)
    var firebaseErrorReportingEnabled by booleanPref("firebase_error_reporting").withDefault<Boolean>(Utilities.isPlayStoreFlavour())

    // setting to enable/disable tombstone apps feature
    var tombstoneApps by booleanPref("tombstone_apps").withDefault<Boolean>(false)

    // Token for Firebase userId
    var firebaseUserToken by stringPref("firebase_user_token").withDefault("")
    var firebaseUserTokenTimestamp by longPref("firebase_user_token_timestamp").withDefault(0L)

    // Name of the last tombstone file that was successfully reported to Firebase Crashlytics.
    // Used on app restart to skip files already uploaded and to decide which files to delete.
    var lastReportedTombstoneFile by stringPref("last_reported_tombstone_file").withDefault("")

    // Persisted SAF tree URI of the directory where memory-profile heap dumps are written.
    // Empty string means the user has not yet chosen a location.
    var memoryProfileDirUri by stringPref(MEMORY_PROFILE_DIR_URI).withDefault("")

    // experimental feature to use max mtu
    var useMaxMtu by booleanPref("use_max_mtu").withDefault<Boolean>(false)

    // set vpn builder to metered/unmetered
    var setVpnBuilderToMetered by booleanPref("set_vpn_builder_to_metered").withDefault<Boolean>(false)

    // global lockdown for wireguard proxy
    var wgGlobalLockdown by booleanPref("wg_global_lockdown").withDefault<Boolean>(false)

    // smart persistent keep alive for wireguard proxy
    var smartPersistentKeepalive by booleanPref("smart_persistent_keepalive").withDefault<Boolean>(false)

    // true once the encrypted wireguard config files have been migrated to plain files
    var wireguardPlainFileMigrationDone by booleanPref("wg_plain_file_migration_done").withDefault<Boolean>(false)

    // RPN encrypted-file storage migration (external -> internal).
    var rpnInternalStorageMigrationVersion by intPref("rpn_internal_storage_migration_version").withDefault<Int>(0)

    // true once the TV launcher self-exemption has been persisted (consumer is TV-only)
    var tvSelfExemptionDone by booleanPref("tv_self_exemption_done").withDefault<Boolean>(false)

    var appTestMode by booleanPref("app_test_mode").withDefault<Boolean>(false)

    // -1 = no override; any other value is a ProtoTranslationMode.id to force in DEBUG mode
    var advSettingForcePTModeId by intPref("adv_setting_force_pt_mode_id").withDefault<Int>(-1)

    var floodWireGuard by booleanPref("flood_wireguard").withDefault(false)

    var socketBufferSizeBytes by intPref("socket_buffer_size_bytes").withDefault<Int>(DEFAULT_SOCKET_BUFFER_SIZE_BYTES)

    // include file trace in logs
    var includeFileTrace by booleanPref(INCLUDE_FILE_TRACE).withDefault<Boolean>(false)

    // stats screen presentation mode, see enum StatsViewMode (0 - list, 1 - insights)
    var statsViewMode by intPref("stats_view_mode").withDefault<Int>(StatsViewMode.INSIGHTS.id)

    var orbotConnectionStatus: MutableLiveData<Boolean> = MutableLiveData()
    var vpnEnabledLiveData: MutableLiveData<Boolean> = MutableLiveData()
    val vpnAutoRestartScheduledAtLiveData: MutableLiveData<Long> = MutableLiveData()
    var universalRulesCount: MutableLiveData<Int> = MutableLiveData()
    private val proxyStatus: MutableLiveData<Int> = MutableLiveData()

    // data class to store dnscrypt relay details
    data class DnsCryptRelayDetails(val relay: DnsCryptRelayEndpoint, val added: Boolean)

    var dnsCryptRelays: MutableLiveData<DnsCryptRelayDetails> = MutableLiveData()

    var remoteBlocklistCount: MutableLiveData<Int> = MutableLiveData()

    fun setVpnEnabled(isOn: Boolean) {
        vpnEnabledLiveData.postValue(isOn)
        _vpnEnabled = isOn
        // Push the quick-settings tile to re-bind and re-seed its state. Tile
        // updates are dropped by SystemUI while the tile is not listening, so
        // without this push the tile would keep showing its last-rendered
        // state until the user next pulls down the shade.
        QuickSettingsTileHelper.requestTileUpdate(appContext)
    }

    fun getVpnEnabled(): Boolean {
        return _vpnEnabled
    }

    internal fun getVpnAutoRestartState(): AutoRestartState =
        AutoRestartState(
            generation = autoRestartPrefs.getLong(VPN_AUTO_RESTART_GENERATION, 0L),
            scheduledAtMs = autoRestartPrefs.getLong(VPN_AUTO_RESTART_SCHEDULED_AT_MS, 0L)
        )

    internal fun commitVpnAutoRestartState(generation: Long, scheduledAtMs: Long): Boolean {
        val committed =
            autoRestartPrefs
                .edit()
                .putLong(VPN_AUTO_RESTART_GENERATION, generation)
                .putLong(VPN_AUTO_RESTART_SCHEDULED_AT_MS, scheduledAtMs)
                .commit()
        if (committed) {
            vpnAutoRestartScheduledAtLiveData.postValue(scheduledAtMs)
        } else {
            Logger.w(
                Logger.LOG_TAG_VPN,
                "PersistentState: failed to commit auto-restart state (gen=$generation, at=$scheduledAtMs)"
            )
        }
        return committed
    }

    fun setVpnAutoRestartScheduledAtMs(scheduledAtMs: Long) {
        val committed =
            autoRestartPrefs
                .edit()
                .putLong(VPN_AUTO_RESTART_SCHEDULED_AT_MS, scheduledAtMs)
                .commit()
        if (committed) {
            vpnAutoRestartScheduledAtLiveData.postValue(scheduledAtMs)
        } else {
            Logger.w(
                Logger.LOG_TAG_VPN,
                "PersistentState: failed to commit auto-restart deadline ($scheduledAtMs)"
            )
        }
    }

    fun getVpnAutoRestartScheduledAtMs(): Long =
        autoRestartPrefs.getLong(VPN_AUTO_RESTART_SCHEDULED_AT_MS, 0L)

    fun setRemoteBlocklistCount(c: Int) {
        numberOfRemoteBlocklists = c
        remoteBlocklistCount.postValue(c)
    }

    fun getRemoteBlocklistCount(): Int {
        return numberOfRemoteBlocklists
    }

    private fun setUniversalRulesCount() {
        val list =
            listOf(
                _blockHttpConnections,
                _blockMeteredConnections,
                _universalLockdown,
                _blockNewlyInstalledApp,
                _disallowDnsBypass,
                _udpBlocked,
                _blockUnknownConnections,
                _blockAppWhenBackground,
                _blockWhenDeviceLocked
            )
        universalRulesCount.postValue(list.count { it })
    }

    fun getUniversalRulesCount(): Int {
        if (universalRulesCount.value == null) setUniversalRulesCount()
        return universalRulesCount.value ?: 0
    }

    fun setBlockHttpConnections(b: Boolean) {
        _blockHttpConnections = b
        setUniversalRulesCount()
    }

    fun getBlockHttpConnections(): Boolean {
        return _blockHttpConnections
    }

    fun setBlockMeteredConnections(b: Boolean) {
        _blockMeteredConnections = b
        setUniversalRulesCount()
    }

    fun getBlockMeteredConnections(): Boolean {
        return _blockMeteredConnections
    }

    fun setUniversalLockdown(b: Boolean) {
        _universalLockdown = b
        setUniversalRulesCount()
    }

    fun getUniversalLockdown(): Boolean {
        return _universalLockdown
    }

    fun setBlockNewlyInstalledApp(b: Boolean) {
        _blockNewlyInstalledApp = b
        setUniversalRulesCount()
    }

    fun getBlockNewlyInstalledApp(): Boolean {
        return _blockNewlyInstalledApp
    }

    fun setDisallowDnsBypass(b: Boolean) {
        _disallowDnsBypass = b
        setUniversalRulesCount()
    }

    fun getDisallowDnsBypass(): Boolean {
        return _disallowDnsBypass
    }

    fun setUdpBlocked(b: Boolean) {
        _udpBlocked = b
        setUniversalRulesCount()
    }

    fun getUdpBlocked(): Boolean {
        return _udpBlocked
    }

    fun setBlockUnknownConnections(b: Boolean) {
        _blockUnknownConnections = b
        setUniversalRulesCount()
    }

    fun getBlockUnknownConnections(): Boolean {
        return _blockUnknownConnections
    }

    fun setBlockAppWhenBackground(b: Boolean) {
        _blockAppWhenBackground = b
        setUniversalRulesCount()
    }

    fun getBlockAppWhenBackground(): Boolean {
        return _blockAppWhenBackground
    }

    fun setBlockWhenDeviceLocked(b: Boolean) {
        _blockWhenDeviceLocked = b
        setUniversalRulesCount()
    }

    fun getBlockWhenDeviceLocked(): Boolean {
        return _blockWhenDeviceLocked
    }

    fun getProxyStatus(): MutableLiveData<Int> {
        return updateProxyStatus()
    }

    fun updateProxyStatus(): MutableLiveData<Int> {
        val wgOn =
            wireguardEnabled ||
                WireguardManager.isAnyWgActive() ||
                AppConfig.ProxyProvider.getProxyProvider(proxyProvider) ==
                    AppConfig.ProxyProvider.WIREGUARD
        val s5On =
            customSocks5Enabled ||
                (AppConfig.ProxyProvider.getProxyProvider(proxyProvider) ==
                    AppConfig.ProxyProvider.CUSTOM &&
                    AppConfig.ProxyType.of(proxyType).isSocks5Enabled())
        val httpOn =
            customHttpEnabled ||
                (AppConfig.ProxyProvider.getProxyProvider(proxyProvider) ==
                    AppConfig.ProxyProvider.CUSTOM &&
                    AppConfig.ProxyType.of(proxyType).isProxyTypeHasHttp())
        val orbotOn =
            orbotEnabled ||
                AppConfig.ProxyProvider.getProxyProvider(proxyProvider) ==
                    AppConfig.ProxyProvider.ORBOT
        val tcpOn =
            AppConfig.ProxyProvider.getProxyProvider(proxyProvider) ==
                AppConfig.ProxyProvider.TCP
        val rpnOn = RpnProxyManager.isRpnActive()

        val activeCount = listOf(wgOn, s5On, httpOn, orbotOn, tcpOn, rpnOn).count { it }
        val status =
            when {
                activeCount == 0 -> -1
                activeCount == 1 && wgOn -> R.string.lbl_wireguard
                activeCount == 1 && s5On -> R.string.lbl_socks5
                activeCount == 1 && httpOn -> R.string.lbl_http
                activeCount == 1 && orbotOn -> R.string.orbot
                activeCount == 1 && tcpOn -> R.string.orbot_socks5
                activeCount == 1 && rpnOn -> R.string.rpn_title
                activeCount == 2 && wgOn && s5On -> R.string.lbl_wireguard_socks5
                activeCount == 2 && httpOn && s5On -> R.string.lbl_http_socks5
                else -> R.string.settings_proxy_header
            }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            proxyStatus.value = status
        } else {
            proxyStatus.postValue(status)
        }
        return proxyStatus
    }

    /**
     * Enable settings which are dependent on stability program participation.
     * Currently, only Firebase error reporting is enabled here.
     * @return true if the state was changed (i.e., it was newly enabled), false otherwise.
     */
    fun enableStabilityDependentSettings(): Boolean {
        // Stability program is backed by Firebase error reporting, which is
        // available in the play flavour only; skip for website and fdroid.
        if (!Utilities.isPlayStoreFlavour()) {
            return false
        }

        // Enable Firebase error reporting for the play variant
        if (!firebaseErrorReportingEnabled) {
            firebaseErrorReportingEnabled = true
            FirebaseErrorReporting.setEnabled(firebaseErrorReportingEnabled)
            return true
        }

        return false
    }

    // Allowed DNS record types (stored as comma-separated enum names)
    // Default: A, AAAA, CNAME, HTTPS, SVCB, IPSECKEY
    internal var allowedDnsRecordTypesString by stringPref("allowed_dns_record_types")
        .withDefault(defaultAllowedDnsRecordTypes())

    // Auto mode for DNS record types - when enabled, all record types are allowed
    // Default: true (Auto mode ON)
    var dnsRecordTypesAutoMode by booleanPref("dns_record_types_auto_mode")
        .withDefault(true)

    fun getAllowedDnsRecordTypes(): Set<String> {
        // If Auto mode is enabled, return all record types
        if (dnsRecordTypesAutoMode) {
            return ResourceRecordTypes.entries
                .filter { it != ResourceRecordTypes.UNKNOWN }
                .map { it.name }
                .toSet()
        }

        val value = allowedDnsRecordTypesString
        return if (value.isEmpty()) {
            emptySet()
        } else {
            value.split(",").filter { it.isNotEmpty() }.toSet()
        }
    }

    fun setAllowedDnsRecordTypes(types: Set<String>) {
        allowedDnsRecordTypesString = types.joinToString(",")
    }

    fun getAllowedDnsRecordTypesAsEnum(): Set<ResourceRecordTypes> {
        return getAllowedDnsRecordTypes().mapNotNull { name ->
            try {
                ResourceRecordTypes.valueOf(name)
            } catch (_: IllegalArgumentException) {
                null
            }
        }.toSet()
    }

    // Anti-censor: true when DialStrategies.TCP_PROXY and RetryStrategies.Retry is set to NEVER
    var autoProxyEnabled by booleanPref(AUTO_PROXY_ENABLED).withDefault<Boolean>(false)

    // Custom LAN IP configuration mode: 0 = AUTO (default), 1 = MANUAL
    var customLanIpMode by booleanPref("custom_lan_ip_mode").withDefault<Boolean>(false)

    // Custom LAN IPs. Store IP and prefix together as a single value (e.g., "10.111.222.1/24").
    // Empty string means: use defaults.
    var customLanGatewayIpv4 by stringPref("custom_lan_gateway_ipv4").withDefault<String>(DEFAULT_LAN_GATEWAY_IPV4)
    var customLanGatewayIpv6 by stringPref("custom_lan_gateway_ipv6").withDefault<String>(DEFAULT_LAN_GATEWAY_IPV6)

    var customLanRouterIpv4 by stringPref("custom_lan_router_ipv4").withDefault<String>(DEFAULT_LAN_ROUTER_IPV4)
    var customLanRouterIpv6 by stringPref("custom_lan_router_ipv6").withDefault<String>(DEFAULT_LAN_ROUTER_IPV6)

    var customLanDnsIpv4 by stringPref("custom_lan_dns_ipv4").withDefault<String>(DEFAULT_LAN_DNS_IPV4)
    var customLanDnsIpv6 by stringPref("custom_lan_dns_ipv6").withDefault<String>(DEFAULT_LAN_DNS_IPV6)

    var customModeOrIpChanged by booleanPref("custom_lan_mode_ip_changed").withDefault<Boolean>(false)

    // RPN DNS url
    var rpnDnsUrl by stringPref(RPN_DNS_URL).withDefault<String>(RpnProxyManager.DnsMode.DEFAULT.url)

    // comma-separated [RpnProxyManager.DnsMode.tunType] values for the multi-select DNS filter
    var rpnDnsTunTypes by stringPref(RPN_DNS_TUN_TYPES).withDefault<String>(RpnProxyManager.DnsMode.PRIVACY.tunType)

    // RPN configuration handling mode: false = AUTO (app decides), true = MANUAL (user decides)
    var rpnConfigHandlingManual by booleanPref("rpn_config_handling_manual").withDefault<Boolean>(false)

    // RPN always change identity on each connection: only effective when rpnConfigHandlingManual=true
    var rpnAlwaysChangeIdentity by booleanPref("rpn_always_change_identity").withDefault<Boolean>(false)

    // RPN connection port: 0=AUTO, or a specific port (80, 443, 53, 61222)
    // Only effective when rpnConfigHandlingManual=true
    var rpnPort by intPref("rpn_port").withDefault<Int>(0)

    // RPN use permanent configuration: only effective when rpnConfigHandlingManual=true
    var rpnUsePermanentConfig by booleanPref("rpn_use_permanent_config").withDefault<Boolean>(false)

    // true when a TV RDNS Plus blocklist selection change is pending an endpoint apply
    var rdnsPlusApplyPending by booleanPref("rdns_plus_apply_pending").withDefault<Boolean>(false)

    /** Comma-separated country codes (e.g. "US,DE,FR") excluded from AUTO server selection.
     *  Empty string = no exclusions (default). */
    var rpnAutoExcludedCcs by stringPref("rpn_auto_excluded_ccs").withDefault<String>("")

    // timestamp of the last successful /g/device registration call.
    var deviceRegistrationTimestamp by longPref("device_registration_timestamp").withDefault<Long>(0L)

    // monthly entitlement reconcile
    var lastForcedReconcileTimestamp by longPref("last_forced_reconcile_timestamp").withDefault<Long>(0L)

    // timestamp of the first empty SUBS snapshot in the current window.
    var iabEmptySubsFirstSeenTs by longPref("iab_empty_subs_first_seen_ts").withDefault<Long>(0L)

    // timestamp of the last identity recovery attempt.
    var identityRecoveryAttemptTs by longPref("identity_recovery_attempt_ts").withDefault<Long>(0L)

    // whether the guided tour has been completed; false = show the tour
    var guidedTourCompleted by booleanPref("guided_tour_completed").withDefault<Boolean>(false)

    // the version of the guided tour that was last shown; used to re-trigger on UI changes
    var guidedTourVersion by intPref("guided_tour_version").withDefault<Int>(0)

    // whether the RPN (ServerSelection) onboarding tour has been completed;
    // false = show the premium onboarding on the next dashboard visit
    var rpnOnboardingCompleted by booleanPref("rpn_onboarding_completed").withDefault<Boolean>(false)

    // the version of the RPN onboarding tour that was last shown
    var rpnOnboardingVersion by intPref("rpn_onboarding_version").withDefault<Int>(0)

    // maximum memory the go engine can consume in bytes (ideally value*1024*1024)
    var goMaxMemory by longPref(GO_MAX_MEMORY).withDefault<Long>(-1L)

    var blockDnsForUnknownApp by booleanPref("block_dns_for_unknown_app").withDefault<Boolean>(false)

    var showRethinkBlockNotification by booleanPref("show_rethink_block_notification").withDefault<Boolean>(true)

    private fun defaultAllowedDnsRecordTypes(): String {
        return setOf(
            ResourceRecordTypes.A.name,
            ResourceRecordTypes.AAAA.name,
            ResourceRecordTypes.CNAME.name,
            ResourceRecordTypes.HTTPS.name,
            ResourceRecordTypes.SVCB.name,
            ResourceRecordTypes.IPSECKEY.name
        ).joinToString(",")
    }

    /**
     * Restores all settings shown on the DNS settings screen (DnsSettingsFragment)
     * to their default values. Flavor (fdroid / play / website) and Android version
     * dependent defaults (e.g., split DNS on Android R+, favicon on non-fdroid
     * flavours, block-free DNS mode) are honored, mirroring the withDefault{} values
     * of the respective properties.
     */
    fun restoreDnsSettingsDefaults() {
        // flavour dependent: enabled on play / website, disabled on fdroid
        fetchFavIcon = !Utilities.isFdroidFlavour()
        enableDnsAlg = false
        periodicallyCheckBlocklistUpdate = false
        useCustomDownloadManager = true
        enableDnsCache = true
        useSystemDnsForUndelegatedDomains = false
        blockDnsForUnknownApp = false
        preventDnsLeaks = true
        proxyDns = true
        // android version dependent: split dns is default-on only on Android R and above
        splitDns = isAtleastR()
        // below Android R, split dns requires dns alg; keep both off (mirrors UI dependency)
        if (!isAtleastR()) enableDnsAlg = false
        blockFreeDns = ""
        // android version dependent: AUTO on Android R+, FALLBACK below
        blockFreeDnsMode = if (isAtleastR()) {
            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.AUTO.mode
        } else {
            BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.FALLBACK.mode
        }
        dnsRecordTypesAutoMode = true
        allowedDnsRecordTypesString = defaultAllowedDnsRecordTypes()
    }

    /**
     * Restores all settings shown on the tunnel settings screen (TunnelSettingsActivity)
     * to their default values. Flavor (fdroid / play / website) dependent defaults
     * (e.g., private IPs and connectivity checks on play-store builds) are honored,
     * mirroring the withDefault{} values of the respective properties.
     */
    fun restoreTunnelSettingsDefaults() {
        allowBypass = Utilities.isPlayStoreFlavour()
        useMultipleNetworks = false
        // flavour dependent: on by default only on play-store builds
        privateIps = Utilities.isPlayStoreFlavour()
        excludeCarrierIps = Utilities.isPlayStoreFlavour()
        excludeAppsInProxy = true
        protocolTranslationType = false
        treatOnlyMobileNetworkAsMetered = false
        stallOnNoNetwork = false
        randomizeListenPort = true
        wgGlobalLockdown = false
        floodWireGuard = false
        smartPersistentKeepalive = false
        endpointIndependence = false
        nwEngExperimentalFeatures = false
        tcpKeepAlive = false
        dialTimeoutSec = 0
        socketBufferSizeBytes = DEFAULT_SOCKET_BUFFER_SIZE_BYTES
        useMaxMtu = false
        setVpnBuilderToMetered = false
        vpnBuilderPolicy = DEFAULT_VPN_BUILDER_POLICY
        internetProtocolType = InternetProtocol.IPv4.id
        defaultDnsUrl = Constants.DEFAULT_DNS_LIST[1].url
        // flavour dependent: on by default only on play-store builds
        connectivityChecks = Utilities.isPlayStoreFlavour()
        performAutoNetworkConnectivityChecks = true
        routeRethinkInRethink = false
        customLanIpMode = false
        customModeOrIpChanged = false
        customLanGatewayIpv4 = DEFAULT_LAN_GATEWAY_IPV4
        customLanGatewayIpv6 = DEFAULT_LAN_GATEWAY_IPV6
        customLanRouterIpv4 = DEFAULT_LAN_ROUTER_IPV4
        customLanRouterIpv6 = DEFAULT_LAN_ROUTER_IPV6
        customLanDnsIpv4 = DEFAULT_LAN_DNS_IPV4
        customLanDnsIpv6 = DEFAULT_LAN_DNS_IPV6
    }
}
