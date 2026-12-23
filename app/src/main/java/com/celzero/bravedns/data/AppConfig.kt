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
package com.celzero.bravedns.data

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.MutableLiveData
import com.celzero.bravedns.R
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.DnsCryptEndpoint
import com.celzero.bravedns.database.DnsCryptEndpointRepository
import com.celzero.bravedns.database.DnsCryptRelayEndpoint
import com.celzero.bravedns.database.DnsCryptRelayEndpointRepository
import com.celzero.bravedns.database.DnsLogRepository
import com.celzero.bravedns.database.DnsProxyEndpoint
import com.celzero.bravedns.database.DnsProxyEndpointRepository
import com.celzero.bravedns.database.DoHEndpoint
import com.celzero.bravedns.database.DoHEndpointRepository
import com.celzero.bravedns.database.DoTEndpoint
import com.celzero.bravedns.database.DoTEndpointRepository
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.ODoHEndpoint
import com.celzero.bravedns.database.ODoHEndpointRepository
import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.database.ProxyEndpointRepository
import com.celzero.bravedns.database.RethinkDnsEndpoint
import com.celzero.bravedns.database.RethinkDnsEndpointRepository
import com.celzero.bravedns.database.RethinkLogRepository
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.database.SmartDnsEndpoint
import com.celzero.bravedns.database.SmartDnsEndpointRepository
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.TcpProxyHelper
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.ui.bottomsheet.BlockFreeDnsModeBottomSheet
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Constants.Companion.MAX_ENDPOINT
import com.celzero.bravedns.util.InternetProtocol
import com.celzero.bravedns.util.InternetProtocol.Companion.getInternetProtocol
import com.celzero.bravedns.util.OrbotHelper
import com.celzero.bravedns.util.PcapMode
import com.celzero.bravedns.util.Utilities.isAtleastQ
import com.celzero.firestack.intra.Bridge
import com.celzero.firestack.settings.Settings

class AppConfig
internal constructor(
    private val context: Context,
    private val rethinkDnsEndpointRepository: RethinkDnsEndpointRepository,
    private val dnsProxyEndpointRepository: DnsProxyEndpointRepository,
    private val doHEndpointRepository: DoHEndpointRepository,
    private val dnsCryptEndpointRepository: DnsCryptEndpointRepository,
    private val dnsCryptRelayEndpointRepository: DnsCryptRelayEndpointRepository,
    private val doTEndpointRepository: DoTEndpointRepository,
    private val oDoHEndpointRepository: ODoHEndpointRepository,
    private val smartDnsEndpointRepository: SmartDnsEndpointRepository,
    private val proxyEndpointRepository: ProxyEndpointRepository,
    private val persistentState: PersistentState,
    private val networkLogs: ConnectionTrackerRepository,
    private val dnsLogs: DnsLogRepository,
    private val rethinkLogs: RethinkLogRepository,
    private val eventLogger: EventLogger
) {
    private val braveModeObserver: MutableLiveData<Int> = MutableLiveData()
    private var pcapFilePath: String = ""
    @Volatile private var customSocks5Endpoint: ProxyEndpoint? = null
    @Volatile private var customHttpEndpoint: ProxyEndpoint? = null
    @Volatile private var orbotEndpoint: ProxyEndpoint? = null

    companion object {
        private val connectedDns: MutableLiveData<String> = MutableLiveData()

        private const val ORBOT_DNS = "Orbot"

        const val BOOTSTRAP_DNS_IF_NET_DNS_EMPTY = "9.9.9.9,2620:fe::fe"

        // used to add index to the transport ids added as part of Plus transport
        // for now only DOH, DoT are supported
        const val DOH_INDEX = '1'
        const val DOT_INDEX = '2'
        const val ODOH_INDEX = '3'
        const val DNS_CRYPT_INDEX = '4'
    }

    init {
        // now connectedDnsName has the dns name and url, extract the dns name and update
        // csv is <dns-name,url>, url maybe empty
        val dnsName = persistentState.connectedDnsName.split(",").firstOrNull() ?: ""

        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            connectedDns.value = dnsName
        } else {
            connectedDns.postValue(dnsName)
        }

        // initialize pcapFilePath from persistent state
        pcapFilePath = persistentState.pcapFilePath

        // validate pcap settings: if mode is EXTERNAL_FILE but path is empty/invalid, reset to NONE
        if (PcapMode.getPcapType(persistentState.pcapMode) == PcapMode.EXTERNAL_FILE) {
            if (pcapFilePath.isEmpty() || !java.io.File(pcapFilePath).exists()) {
                Logger.w(LOG_TAG_VPN, "Pcap file path invalid or missing, resetting pcap mode to NONE")
                persistentState.pcapMode = PcapMode.NONE.id
                persistentState.pcapFilePath = ""
                persistentState.pcapStartTime = 0L
                pcapFilePath = ""
            }
        }
    }

    data class TunnelOptions(
        val tunDnsMode: TunDnsMode,
        val tunFirewallMode: TunFirewallMode,
        val tunProxyMode: TunProxyMode,
        val ptMode: ProtoTranslationMode,
        val bridge: Bridge,
        val defaultDns: String,
        val fakeDns: String
    )

    enum class BraveMode(val mode: Int) {
        DNS(0),
        FIREWALL(1),
        DNS_FIREWALL(2);

        fun isFirewallActive(): Boolean {
            return isFirewallMode() || isDnsFirewallMode()
        }

        fun isDnsActive(): Boolean {
            return isDnsMode() || isDnsFirewallMode()
        }

        fun isFirewallMode(): Boolean {
            return mode == FIREWALL.mode
        }

        fun isDnsMode(): Boolean {
            return mode == DNS.mode
        }

        fun isDnsFirewallMode(): Boolean {
            return mode == DNS_FIREWALL.mode
        }

        companion object {
            fun getMode(id: Int): BraveMode {
                return when (id) {
                    DNS.mode -> DNS
                    FIREWALL.mode -> FIREWALL
                    DNS_FIREWALL.mode -> DNS_FIREWALL
                    else -> DNS_FIREWALL
                }
            }
        }
    }

    enum class TunFirewallMode(val mode: Int) {
        FILTER_ANDROID9_ABOVE(Settings.BlockModeFilter),
        SINK(Settings.BlockModeSink),
        FILTER_ANDROID8_BELOW(Settings.BlockModeFilterProc),
        NONE(Settings.BlockModeNone);

        fun isFirewallSinkMode(): Boolean {
            return mode == SINK.mode
        }
    }

    enum class DnsType(val type: Int) {
        // fixme: remove the type RETHINK_REMOTE and merge it with type DOH
        DOH(1),
        DNSCRYPT(2),
        DNS_PROXY(3),
        RETHINK_REMOTE(4),
        SYSTEM_DNS(5),
        DOT(6),
        ODOH(7),
        SMART_DNS(8); // // treat Plus as SMART

        fun isDnsProxy(): Boolean {
            return this == DNS_PROXY
        }

        fun isRethinkRemote(): Boolean {
            return this == RETHINK_REMOTE
        }

        fun isSystemDns(): Boolean {
            return this == SYSTEM_DNS
        }

        fun isSmartDns(): Boolean {
            return this == SMART_DNS
        }

        fun isValidDnsType(): Boolean {
            return this == DOH ||
                this == DNSCRYPT ||
                this == DNS_PROXY ||
                this == RETHINK_REMOTE ||
                this == SYSTEM_DNS ||
                this == DOT ||
                this == ODOH ||
                this == SMART_DNS
        }

        companion object {
            fun getDnsType(id: Int): DnsType {
                return when (id) {
                    DOH.type -> DOH
                    DNSCRYPT.type -> DNSCRYPT
                    DNS_PROXY.type -> DNS_PROXY
                    RETHINK_REMOTE.type -> RETHINK_REMOTE
                    SYSTEM_DNS.type -> SYSTEM_DNS
                    DOT.type -> DOT
                    ODOH.type -> ODOH
                    SMART_DNS.type -> SMART_DNS
                    else -> DOH
                }
            }
        }
    }

    enum class TunDnsMode(val mode: Long) {
        NONE(Settings.DNSModeNone.toLong()),
        DNS_IP(Settings.DNSModeIP.toLong()),
        DNS_PORT(Settings.DNSModePort.toLong())
    }

    // TODO: untangle the mess of proxy modes and providers
    enum class TunProxyMode {
        NONE,
        HTTPS,
        SOCKS5,
        ORBOT,
        TCP,
        WIREGUARD;

        fun isTunProxyOrbot(): Boolean {
            return this == ORBOT
        }

        fun isTunProxySocks5(): Boolean {
            return this == SOCKS5
        }

        fun isTunProxyHttps(): Boolean {
            return this == HTTPS
        }

        fun isTunProxyWireguard(): Boolean {
            return this == WIREGUARD
        }

        fun isTunProxyTcp(): Boolean {
            return this == TCP
        }
    }

    // Provider - Custom - SOCKS5, Http proxy setup.
    // ORBOT - One touch Orbot integration.
    enum class ProxyProvider {
        NONE,
        CUSTOM,
        ORBOT,
        TCP,
        WIREGUARD;

        fun isProxyProviderCustom(): Boolean {
            return CUSTOM.name == name
        }

        fun isProxyProviderNone(): Boolean {
            return NONE.name == name
        }

        fun isProxyProviderOrbot(): Boolean {
            return ORBOT.name == name
        }

        fun isProxyProviderWireguard(): Boolean {
            return WIREGUARD.name == name
        }

        fun isProxyProviderTcp(): Boolean {
            return TCP.name == name
        }

        companion object {
            fun getProxyProvider(name: String): ProxyProvider {
                return when (name) {
                    WIREGUARD.name -> WIREGUARD
                    CUSTOM.name -> CUSTOM
                    ORBOT.name -> ORBOT
                    TCP.name -> TCP
                    else -> NONE
                }
            }
        }
    }

    // Supported Proxy types
    enum class ProxyType {
        NONE,
        HTTP,
        SOCKS5,
        TCP,
        HTTP_SOCKS5,
        WIREGUARD;

        fun isProxyTypeHttp(): Boolean {
            return HTTP.name == name
        }

        fun isProxyTypeSocks5(): Boolean {
            return SOCKS5.name == name
        }

        fun isProxyTypeHttpSocks5(): Boolean {
            return HTTP_SOCKS5.name == name
        }

        fun isProxyTypeTcp(): Boolean {
            return TCP.name == name
        }

        fun isProxyTypeNone(): Boolean {
            return NONE.name == name
        }

        fun isProxyTypeWireguard(): Boolean {
            return WIREGUARD.name == name
        }

        fun isProxyTypeHasHttp(): Boolean {
            return isProxyTypeHttp() || isProxyTypeHttpSocks5()
        }

        fun isSocks5Enabled(): Boolean {
            return isProxyTypeSocks5() || isProxyTypeHttpSocks5()
        }

        fun isAnyProxyEnabled(): Boolean {
            return isProxyTypeHttp() ||
                isProxyTypeSocks5() ||
                isProxyTypeHttpSocks5() ||
                isProxyTypeTcp() ||
                isProxyTypeWireguard()
        }

        companion object {
            fun of(name: String): ProxyType {
                return when (name) {
                    HTTP.name -> HTTP
                    SOCKS5.name -> SOCKS5
                    HTTP_SOCKS5.name -> HTTP_SOCKS5
                    WIREGUARD.name -> WIREGUARD
                    TCP.name -> TCP
                    else -> NONE
                }
            }
        }
    }

    enum class ProtoTranslationMode(val id: Int) {
        PTMODEAUTO(Settings.PtModeAuto),
        PTMODEFORCE64(Settings.PtModeForce64),
        PTMODEFORCE46(Settings.PtModeForce46),
        PTMODEFORCE(Settings.PtModeForce),
        PTMODENONE(Settings.PtModeNone)
    }

    fun getInternetProtocol(): InternetProtocol {
        return getInternetProtocol(persistentState.internetProtocolType)
    }

    fun getProtocolTranslationMode(): ProtoTranslationMode {
        // PT mode is now computed in BraveVPNService.calculatePtMode(),
        // which uses actual underlyingNetworks. This is a fallback, and used only during
        // vpn startup before the first network change event arrives.
        if (!persistentState.protocolTranslationType) {
            return ProtoTranslationMode.PTMODEAUTO
        }
        // default until BraveVPNService receives network info and calls setTunMode()
        return ProtoTranslationMode.PTMODEFORCE
    }

    fun setPcap(mode: Int, path: String = PcapMode.DISABLE_PCAP) {
        pcapFilePath =
            when (PcapMode.getPcapType(mode)) {
                PcapMode.NONE -> {
                    ""
                }
                PcapMode.LOGCAT -> {
                    "0"
                }
                PcapMode.EXTERNAL_FILE -> {
                    path
                }
            }
        persistentState.pcapMode = mode
        persistentState.pcapFilePath = pcapFilePath
        // track when file capture began so long-running pcap can be stopped by the purge worker
        persistentState.pcapStartTime =
            if (PcapMode.getPcapType(mode) == PcapMode.EXTERNAL_FILE) System.currentTimeMillis() else 0L
    }

    fun getPcapFilePath(): String {
        return pcapFilePath
    }

    fun getDnsType(): DnsType {
        return when (persistentState.dnsType) {
            DnsType.DOH.type -> DnsType.DOH
            DnsType.DNSCRYPT.type -> DnsType.DNSCRYPT
            DnsType.DNS_PROXY.type -> DnsType.DNS_PROXY
            DnsType.RETHINK_REMOTE.type -> DnsType.RETHINK_REMOTE
            DnsType.SYSTEM_DNS.type -> DnsType.SYSTEM_DNS
            DnsType.DOT.type -> DnsType.DOT
            DnsType.ODOH.type -> DnsType.ODOH
            DnsType.SMART_DNS.type -> DnsType.SMART_DNS
            else -> {
                Logger.w(LOG_TAG_VPN, "Invalid dns type mode: ${persistentState.dnsType}")
                DnsType.DOH
            }
        }
    }

    private fun getDnsMode(): TunDnsMode {
        return when (persistentState.braveMode) {
            // Case: app mode - firewall, DNS mode should be none.
            BraveMode.FIREWALL.mode -> TunDnsMode.NONE
            BraveMode.DNS.mode,
            BraveMode.DNS_FIREWALL.mode -> determineTunDnsMode()
            else -> {
                Logger.crash(
                    LOG_TAG_VPN,
                    "invalid brave mode: ${persistentState.braveMode}",
                    Exception()
                )
                TunDnsMode.NONE
            }
        }
    }

    private fun determineTunDnsMode(): TunDnsMode {
        // app mode - DNS & DNS+Firewall mode
        return if (DnsType.getDnsType(persistentState.dnsType).isValidDnsType()) {
            if (persistentState.preventDnsLeaks) {
                TunDnsMode.DNS_PORT
            } else {
                TunDnsMode.DNS_IP
            }
        } else {
            TunDnsMode.NONE
        }
    }

    fun preventDnsLeaks(): Boolean {
        return persistentState.preventDnsLeaks
    }

    fun isDnsProxyActive(): Boolean {
        return DnsType.DNS_PROXY == getDnsType()
    }

    fun getConnectedDnsObservable(): MutableLiveData<String> {
        return connectedDns
    }

    fun getBraveModeObservable(): MutableLiveData<Int> {
        return braveModeObserver
    }

    suspend fun getDOHDetails(): DoHEndpoint? {
        return doHEndpointRepository.getConnectedDoH()
    }

    suspend fun getAllDefaultDoHEndpoints(): List<DoHEndpoint> {
        return doHEndpointRepository.getAllDefaultDoHEndpoints()
    }

    suspend fun getAllDefaultDoTEndpoints(): List<DoTEndpoint> {
        return doTEndpointRepository.getAllDefaultDoTEndpoints()
    }

    suspend fun getDOTDetails(): DoTEndpoint? {
        return doTEndpointRepository.getConnectedDoT()
    }

    suspend fun getODoHDetails(): ODoHEndpoint? {
        return oDoHEndpointRepository.getConnectedODoH()
    }

    suspend fun getSocks5ProxyDetails(): ProxyEndpoint? {
        if (customSocks5Endpoint == null) {
            customSocks5Endpoint = proxyEndpointRepository.getCustomSocks5Endpoint()
        }
        return customSocks5Endpoint
    }

    suspend fun getHttpProxyDetails(): ProxyEndpoint? {
        if (customHttpEndpoint == null) {
            customHttpEndpoint = proxyEndpointRepository.getHttpProxyDetails()
        }
        return customHttpEndpoint
    }

    suspend fun getConnectedOrbotProxy(): ProxyEndpoint? {
        if (orbotEndpoint == null) {
            orbotEndpoint = proxyEndpointRepository.getConnectedOrbotProxy()
        }
        return orbotEndpoint
    }

    suspend fun getOrbotSocks5Endpoint(): ProxyEndpoint? {
        return proxyEndpointRepository.getOrbotSocks5Endpoint()
    }

    suspend fun getOrbotHttpEndpoint(): ProxyEndpoint? {
        return proxyEndpointRepository.getOrbotHttpEndpoint()
    }

    fun isTcpProxyEnabled(): Boolean {
        return TcpProxyHelper.getActiveTcpProxy() != null
    }

    fun isWireGuardEnabled(): Boolean {
        return persistentState.wireguardEnabled ||
            WireguardManager.isAnyWgActive() ||
            ProxyType.of(persistentState.proxyType).isProxyTypeWireguard()
    }

    private suspend fun getDNSProxyServerDetails(): DnsProxyEndpoint? {
        return dnsProxyEndpointRepository.getSelectedProxy()
    }

    private suspend fun onDnsChange(dt: DnsType) {
        if (!isValidDnsType(dt)) return

        persistentState.dnsType = dt.type
        when (dt) {
            DnsType.DOH -> {
                val endpoint = getDOHDetails() ?: return

                postConnectedDnsName(endpoint.dohName, endpoint.dohURL)
            }
            DnsType.DOT -> {
                val endpoint = getDOTDetails() ?: return

                postConnectedDnsName(endpoint.name, endpoint.url)
            }
            DnsType.ODOH -> {
                val endpoint = getODoHDetails() ?: return

                postConnectedDnsName(endpoint.name, endpoint.resolver)
            }
            DnsType.DNSCRYPT -> {
                val endpoint = getConnectedDnscryptServer() ?: return
                postConnectedDnsName(endpoint.dnsCryptName, endpoint.dnsCryptURL)
            }
            DnsType.DNS_PROXY -> {
                val endpoint = getDNSProxyServerDetails() ?: return

                val ip = endpoint.proxyIP?.split(",")?.firstOrNull() ?: ""
                val url = ip + ":" + endpoint.proxyPort
                postConnectedDnsName(endpoint.proxyName, url)
            }
            DnsType.RETHINK_REMOTE -> {
                val endpoint = getRemoteRethinkEndpoint() ?: return

                persistentState.setRemoteBlocklistCount(endpoint.blocklistCount)
                postConnectedDnsName(endpoint.name, endpoint.url)
            }
            DnsType.SYSTEM_DNS -> {
                postConnectedDnsName(context.getString(R.string.network_dns))
            }
            DnsType.SMART_DNS -> {
                val endpointName = getSelectedSmartDnsEndpoint()?.dnsName
                    ?: ""
                val name = context.getString(R.string.two_argument_space, context.getString(R.string.smart_dns), endpointName)
                postConnectedDnsName(name)
            }
        }
    }

    private fun postConnectedDnsName(name: String, url: String = "") {
        connectedDns.postValue(name)
        val nextValue = if (url.isEmpty()) name else "$name,$url"
        val unchanged = persistentState.connectedDnsName == nextValue
        persistentState.connectedDnsName = nextValue
        if (unchanged) {
            VpnController.notifyDnsConfigChanged()
        }
    }

    private fun isValidDnsType(dt: DnsType): Boolean {
        return (dt == DnsType.DOH ||
            dt == DnsType.DNSCRYPT ||
            dt == DnsType.DNS_PROXY ||
            dt == DnsType.RETHINK_REMOTE ||
            dt == DnsType.SYSTEM_DNS ||
            dt == DnsType.DOT ||
            dt == DnsType.ODOH ||
            dt == DnsType.SMART_DNS)
    }

    suspend fun switchRethinkDnsToMax() {
        rethinkDnsEndpointRepository.switchToMax()
        if (isRethinkDnsConnected()) {
            onDnsChange(DnsType.RETHINK_REMOTE)
        }
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "RethinkDNS switched to MAX",
            "RethinkDNS endpoint switched to MAX, prev: ${persistentState.connectedDnsName}"
        )
    }

    suspend fun switchRethinkDnsToSky() {
        rethinkDnsEndpointRepository.switchToSky()
        if (isRethinkDnsConnected()) {
            onDnsChange(DnsType.RETHINK_REMOTE)
        }
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "RethinkDNS switched to SKY",
            "RethinkDNS endpoint switched to SKY, prev: ${persistentState.connectedDnsName}"
        )
    }

    fun changeBraveMode(braveMode: Int) {
        persistentState.braveMode = braveMode
        braveModeObserver.postValue(braveMode)
    }

    fun getBraveMode(): BraveMode {
        return when (persistentState.braveMode) {
            BraveMode.DNS.mode -> BraveMode.DNS
            BraveMode.FIREWALL.mode -> BraveMode.FIREWALL
            BraveMode.DNS_FIREWALL.mode -> BraveMode.DNS_FIREWALL
            else -> BraveMode.DNS_FIREWALL
        }
    }

    fun determineFirewallMode(): TunFirewallMode {
        // app mode - DNS, set the firewall mode as NONE.
        if (persistentState.braveMode == BraveMode.DNS.mode) {
            return TunFirewallMode.NONE
        }

        // app mode - Firewall & DNS+Firewall
        return if (isAtleastQ()) {
            TunFirewallMode.FILTER_ANDROID9_ABOVE
        } else {
            TunFirewallMode.FILTER_ANDROID8_BELOW
        }
    }

    fun newTunnelOptions(
        bridge: Bridge,
        fakeDns: String,
        ptMode: ProtoTranslationMode
    ): TunnelOptions {
        return TunnelOptions(
            getDnsMode(),
            determineFirewallMode(),
            getTunProxyMode(),
            ptMode,
            bridge,
            getDefaultDns(),
            fakeDns
        )
    }

    // -- DNS Manager --
    suspend fun getSelectedDnsProxyDetails(): DnsProxyEndpoint? {
        return dnsProxyEndpointRepository.getSelectedProxy()
    }

    suspend fun getConnectedDnscryptServer(): DnsCryptEndpoint? {
        return dnsCryptEndpointRepository.getConnectedDNSCrypt()
    }

    suspend fun getDnscryptRelayServers(): String {
        return dnsCryptRelayEndpointRepository.getServersToAdd()
    }

    suspend fun getDohCount(): Int {
        return doHEndpointRepository.getCount()
    }

    suspend fun getDoTCount(): Int {
        return doTEndpointRepository.getCount()
    }

    suspend fun getODoHCount(): Int {
        return oDoHEndpointRepository.getCount()
    }

    suspend fun getDnsProxyCount(): Int {
        return dnsProxyEndpointRepository.getCount()
    }

    suspend fun getDnscryptCount(): Int {
        return dnsCryptEndpointRepository.getCount()
    }

    suspend fun getDnscryptRelayCount(): Int {
        return dnsCryptRelayEndpointRepository.getCount()
    }

    suspend fun getDoHEndpointById(id: Int): DoHEndpoint? {
        return doHEndpointRepository.getById(id)
    }

    suspend fun getDoTEndpointById(id: Int): DoTEndpoint? {
        return doTEndpointRepository.getById(id)
    }

    suspend fun getODoHEndpointById(id: Int): ODoHEndpoint? {
        return oDoHEndpointRepository.getById(id)
    }

    suspend fun getDnsCryptEndpointById(id: Int): DnsCryptEndpoint? {
        return dnsCryptEndpointRepository.getById(id)
    }

    suspend fun getDnsProxyEndpointById(id: Int): DnsProxyEndpoint? {
        return dnsProxyEndpointRepository.getById(id)
    }

    suspend fun getSmartDnsEndpointById(id: Int): SmartDnsEndpoint? {
        return smartDnsEndpointRepository.getById(id)
    }

    suspend fun getGlobalRethinkEndpoints(): List<RethinkDnsEndpoint> {
        return rethinkDnsEndpointRepository.getGlobalRethinkEndpoints()
    }

    suspend fun handleDoHChanges(
        doHEndpoint: DoHEndpoint,
        source: EventSource = EventSource.UI,
        callerDetails: String? = null
    ) {
        // if the prev connection was not doh, then remove the connection status from database
        if (getDnsType() != DnsType.DOH) {
            removeConnectionStatus()
        }

        val prev = persistentState.connectedDnsName
        doHEndpointRepository.update(doHEndpoint)
        onDnsChange(DnsType.DOH)
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "DoH endpoint changed",
            buildDnsChangeDetails("DoH endpoint changed to ${doHEndpoint.dohName}, prev: $prev", callerDetails),
            source
        )
    }

    private fun buildDnsChangeDetails(base: String, callerDetails: String?): String {
        return if (callerDetails.isNullOrBlank()) base else "$base ($callerDetails)"
    }

    private suspend fun logEvent(
        type: EventType,
        msg: String,
        details: String,
        source: EventSource = EventSource.UI
    ) {
        eventLogger.log(type, Severity.LOW, msg, source, source == EventSource.UI, details)
    }

    suspend fun handleDoTChanges(
        doTEndpoint: DoTEndpoint,
        source: EventSource = EventSource.UI,
        callerDetails: String? = null
    ) {
        // if the prev connection was not doh, then remove the connection status from database
        if (getDnsType() != DnsType.DOT) {
            removeConnectionStatus()
        }

        val prev = persistentState.connectedDnsName
        doTEndpointRepository.update(doTEndpoint)
        onDnsChange(DnsType.DOT)
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "DoT endpoint changed",
            buildDnsChangeDetails("DoT endpoint changed to ${doTEndpoint.name}, prev: $prev", callerDetails),
            source
        )
    }

    suspend fun handleODoHChanges(
        oDoHEndpoint: ODoHEndpoint,
        source: EventSource = EventSource.UI,
        callerDetails: String? = null
    ) {
        // if the prev connection was not doh, then remove the connection status from database
        if (getDnsType() != DnsType.ODOH) {
            removeConnectionStatus()
        }

        val prev = persistentState.connectedDnsName
        oDoHEndpointRepository.update(oDoHEndpoint)
        onDnsChange(DnsType.ODOH)
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "ODoH endpoint changed",
            buildDnsChangeDetails("ODoH endpoint changed to ${oDoHEndpoint.name}, prev: $prev", callerDetails),
            source
        )
    }

    suspend fun handleRethinkChanges(
        rethinkDnsEndpoint: RethinkDnsEndpoint,
        source: EventSource = EventSource.UI,
        callerDetails: String? = null
    ) {
        // if previous connection was rethink, then remove the connection from database
        if (getDnsType() != DnsType.RETHINK_REMOTE) {
            removeConnectionStatus()
        }

        val prev = persistentState.connectedDnsName
        rethinkDnsEndpointRepository.update(rethinkDnsEndpoint)
        onDnsChange(DnsType.RETHINK_REMOTE)
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "RethinkDNS endpoint changed",
            buildDnsChangeDetails("RethinkDNS endpoint changed to ${rethinkDnsEndpoint.name}, prev: $prev", callerDetails),
            source
        )
    }

    suspend fun handleDnsProxyChanges(
        dnsProxyEndpoint: DnsProxyEndpoint,
        source: EventSource = EventSource.UI,
        callerDetails: String? = null
    ) {
        // if the prev connection was not dns proxy, then remove the connection status from database
        if (getDnsType() != DnsType.DNS_PROXY) {
            removeConnectionStatus()
        }

        val prev = persistentState.connectedDnsName
        dnsProxyEndpointRepository.update(dnsProxyEndpoint)
        onDnsChange(DnsType.DNS_PROXY)
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "DNS Proxy endpoint changed",
            buildDnsChangeDetails("DNS Proxy endpoint changed to ${dnsProxyEndpoint.proxyName}, prev: $prev", callerDetails),
            source
        )
    }

    suspend fun isOrbotDns(): Boolean {
        if (!getDnsType().isDnsProxy()) return false

        return dnsProxyEndpointRepository.getSelectedProxy()?.proxyName == ORBOT_DNS
    }

    suspend fun handleDnscryptChanges(
        dnsCryptEndpoint: DnsCryptEndpoint,
        source: EventSource = EventSource.UI,
        callerDetails: String? = null
    ) {
        // if the prev connection was not dnscrypt, then remove the connection status from database
        if (getDnsType() != DnsType.DNSCRYPT) {
            removeConnectionStatus()
        }

        val prev = persistentState.connectedDnsName
        dnsCryptEndpointRepository.update(dnsCryptEndpoint)
        onDnsChange(DnsType.DNSCRYPT)
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "DNSCrypt endpoint changed",
            buildDnsChangeDetails("DNSCrypt endpoint changed to ${dnsCryptEndpoint.dnsCryptName}, prev: $prev", callerDetails),
            source
        )
    }

    suspend fun getOrbotDnsProxyEndpoint(): DnsProxyEndpoint? {
        return dnsProxyEndpointRepository.getOrbotDnsEndpoint()
    }

    suspend fun handleDnsrelayChanges(endpoint: DnsCryptRelayEndpoint) {
        dnsCryptRelayEndpointRepository.update(endpoint)
        persistentState.dnsCryptRelays.postValue(
            PersistentState.DnsCryptRelayDetails(endpoint, endpoint.isSelected)
        )

        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "DNSCrypt Relay endpoint changed",
            "DNSCrypt Relay endpoint changed to ${endpoint.dnsCryptRelayURL}, isSelected: ${endpoint.isSelected}"
        )
    }

    suspend fun removeDnscryptRelay(stamp: String) {
        dnsCryptRelayEndpointRepository.unselectRelay(stamp)
    }

    fun getDefaultDns(): String {
        return persistentState.defaultDnsUrl
    }

    suspend fun getRemoteRethinkEndpoint(): RethinkDnsEndpoint? {
        return rethinkDnsEndpointRepository.getConnectedEndpoint()
    }

    suspend fun getRethinkDefaultEndpoint(): RethinkDnsEndpoint? {
        return rethinkDnsEndpointRepository.getDefaultRethinkEndpoint()
    }

    suspend fun getBlockFreeRethinkEndpoint(): String {
        // decide which blockfree endpoint to use
        return if (getRemoteRethinkEndpoint()?.url?.contains(MAX_ENDPOINT) == true) {
            Constants.BLOCK_FREE_DNS_MAX
        } else {
            Constants.BLOCK_FREE_DNS_SKY
        }
    }

    suspend fun getRethinkPlusEndpoint(): RethinkDnsEndpoint? {
        return rethinkDnsEndpointRepository.getRethinkPlusEndpoint()
    }

    suspend fun enableRethinkDnsPlus() {
        if (getDnsType() != DnsType.RETHINK_REMOTE) {
            removeConnectionStatus()
        }

        val prev = persistentState.connectedDnsName
        rethinkDnsEndpointRepository.setRethinkPlus()
        onDnsChange(DnsType.RETHINK_REMOTE)
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "RethinkDNS Plus enabled",
            "RethinkDNS Plus enabled, prev: $prev"
        )
    }

    fun isRethinkDnsConnected(): Boolean {
        return getDnsType() == DnsType.RETHINK_REMOTE
    }

    suspend fun isRethinkDnsPlusConnected(): Boolean {
        return isRethinkDnsConnected() && getRethinkPlusEndpoint()?.isActive == true
    }

    suspend fun enableSystemDns(
        source: EventSource = EventSource.UI,
        callerDetails: String? = null
    ) {
        if (getDnsType() != DnsType.SYSTEM_DNS) {
            removeConnectionStatus()
        }

        val prev = persistentState.connectedDnsName
        onDnsChange(DnsType.SYSTEM_DNS)
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "System DNS enabled",
            buildDnsChangeDetails("System DNS enabled, prev: $prev", callerDetails),
            source
        )
    }

    suspend fun enableSmartDns(
        id: Int,
        source: EventSource = EventSource.UI,
        callerDetails: String? = null
    ) {
        if (getDnsType() != DnsType.SMART_DNS) {
            removeConnectionStatus()
        }

        val prev = persistentState.connectedDnsName
        // persist the user's smart dns selection before triggering the dns change
        smartDnsEndpointRepository.select(id)
        onDnsChange(DnsType.SMART_DNS)
        logEvent(
            EventType.DNS_SERVER_CHANGE,
            "Smart DNS enabled",
            buildDnsChangeDetails("Smart DNS enabled, id: $id, prev: $prev", callerDetails),
            source
        )
    }

    suspend fun getSelectedSmartDnsEndpoint(): SmartDnsEndpoint? {
        return smartDnsEndpointRepository.getSelectedEndpoint()
    }

    fun isSystemDns(): Boolean {
        return getDnsType().isSystemDns()
    }

    fun isSmartDnsEnabled(): Boolean {
        return getDnsType().isSmartDns()
    }

    suspend fun isDnscryptRelaySelectable(): Boolean {
        return dnsCryptEndpointRepository.getConnectedCount() >= 1
    }

    suspend fun isAppWiseDnsEnabled(uid: Int): Boolean {
        return rethinkDnsEndpointRepository.isAppWiseDnsEnabled(uid)
    }

    private suspend fun removeConnectionStatus() {
        when (getDnsType()) {
            DnsType.DOH -> {
                doHEndpointRepository.removeConnectionStatus()
            }
            DnsType.DOT -> {
                doTEndpointRepository.removeConnectionStatus()
            }
            DnsType.ODOH -> {
                oDoHEndpointRepository.removeConnectionStatus()
            }
            DnsType.DNSCRYPT -> {
                dnsCryptEndpointRepository.removeConnectionStatus()
                dnsCryptRelayEndpointRepository.removeConnectionStatus()
            }
            DnsType.DNS_PROXY -> {
                dnsProxyEndpointRepository.removeConnectionStatus()
            }
            DnsType.RETHINK_REMOTE -> {
                rethinkDnsEndpointRepository.removeConnectionStatus()
            }
            DnsType.SYSTEM_DNS -> {
                // no-op, no need to remove connection status
            }
            DnsType.SMART_DNS -> {
                smartDnsEndpointRepository.removeConnectionStatus()
            }
        }
    }

    suspend fun removeAppWiseDns(uid: Int) {
        rethinkDnsEndpointRepository.removeAppWiseDns(uid)
    }

    suspend fun insertDnscryptRelayEndpoint(endpoint: DnsCryptRelayEndpoint) {
        dnsCryptRelayEndpointRepository.insertAsync(endpoint)
    }

    suspend fun insertDnscryptEndpoint(endpoint: DnsCryptEndpoint): Long {
        return dnsCryptEndpointRepository.insertAsync(endpoint)
    }

    suspend fun insertDohEndpoint(endpoint: DoHEndpoint): Long {
        return doHEndpointRepository.insertAsync(endpoint)
    }

    suspend fun insertDoTEndpoint(endpoint: DoTEndpoint): Long {
        return doTEndpointRepository.insertAsync(endpoint)
    }

    suspend fun insertODoHEndpoint(endpoint: ODoHEndpoint) {
        oDoHEndpointRepository.insertAsync(endpoint)
    }

    suspend fun insertReplaceEndpoint(endpoint: RethinkDnsEndpoint) {
        rethinkDnsEndpointRepository.insertWithReplace(endpoint)
    }

    suspend fun updateRethinkEndpoint(name: String, url: String, count: Int) {
        rethinkDnsEndpointRepository.updateEndpoint(name, url, count)
    }

    suspend fun deleteRethinkEndpoint(endpoint: RethinkDnsEndpoint) {
        rethinkDnsEndpointRepository.delete(endpoint)
    }

    /**
     * Edits a custom RDNS endpoint and re-activates it when it is the
     * connected one, so the tunnel picks up the new URL through the
     * same handleRethinkChanges path the picker uses.
     */
    suspend fun editRethinkEndpoint(name: String, url: String, count: Int) {
        rethinkDnsEndpointRepository.updateEndpoint(name, url, count)
        val updated = rethinkDnsEndpointRepository.getGlobalRethinkEndpoints()
            .firstOrNull { it.name == name && it.url == url }
        if (updated != null && updated.isActive) {
            handleRethinkChanges(updated)
        }
    }

    suspend fun insertDnsproxyEndpoint(endpoint: DnsProxyEndpoint): Long {
        return dnsProxyEndpointRepository.insertAsync(endpoint)
    }

    suspend fun deleteDohEndpoint(id: Int) {
        doHEndpointRepository.deleteDoHEndpoint(id)
    }

    suspend fun deleteDoTEndpoint(id: Int) {
        doTEndpointRepository.deleteDoTEndpoint(id)
    }

    suspend fun deleteODoHEndpoint(id: Int) {
        oDoHEndpointRepository.deleteODoHEndpoint(id)
    }

    suspend fun deleteDnsProxyEndpoint(id: Int) {
        dnsProxyEndpointRepository.deleteDnsProxyEndpoint(id)
    }

    suspend fun deleteDnscryptEndpoint(id: Int) {
        dnsCryptEndpointRepository.deleteDNSCryptEndpoint(id)
    }

    suspend fun deleteDnscryptRelayEndpoint(id: Int) {
        dnsCryptRelayEndpointRepository.deleteDnsCryptRelayEndpoint(id)
    }

    // -- Proxy Manager --

    fun addProxy(proxyType: ProxyType, provider: ProxyProvider) {
        // When there is a request of add with proxy type or provider as none
        // then remove all the proxies.
        if (proxyType == ProxyType.NONE || provider == ProxyProvider.NONE) {
            removeAllProxies()
            return
        }

        if (provider == ProxyProvider.WIREGUARD) {
            setWireGuard(true)
            return
        }

        if (provider == ProxyProvider.ORBOT) {
            setOrbot(true, proxyType)
            return
        }

        if (provider == ProxyProvider.TCP) {
            setProxy(proxyType, provider)
            return
        }

        // custom socks5 and custom http each have independent state so all proxies can run together
        if (proxyType.isSocks5Enabled()) {
            setCustomSocks5(true)
        }

        if (proxyType.isProxyTypeHasHttp()) {
            setCustomHttp(true)
        }
    }

    private fun setWireGuard(enabled: Boolean) {
        val changed = persistentState.wireguardEnabled != enabled
        persistentState.wireguardEnabled = enabled
        if (!enabled && ProxyProvider.WIREGUARD.name == persistentState.proxyProvider) {
            persistentState.proxyProvider = ProxyProvider.NONE.name
            persistentState.proxyType = ProxyType.NONE.name
        }
        if (changed) persistentState.updateProxyStatus()
    }

    private fun setCustomSocks5(enabled: Boolean) {
        val wasLegacy =
            ProxyProvider.getProxyProvider(persistentState.proxyProvider).isProxyProviderCustom() &&
                ProxyType.of(persistentState.proxyType).isSocks5Enabled()
        if (!enabled && wasLegacy) {
            persistentState.proxyProvider = ProxyProvider.NONE.name
            persistentState.proxyType = ProxyType.NONE.name
        }
        if (persistentState.customSocks5Enabled == enabled && !wasLegacy) return
        persistentState.customSocks5Enabled = enabled
        persistentState.updateProxyStatus()
    }

    private fun setCustomHttp(enabled: Boolean) {
        val wasLegacy =
            ProxyProvider.getProxyProvider(persistentState.proxyProvider).isProxyProviderCustom() &&
                ProxyType.of(persistentState.proxyType).isProxyTypeHasHttp()
        if (!enabled && wasLegacy) {
            persistentState.proxyProvider = ProxyProvider.NONE.name
            persistentState.proxyType = ProxyType.NONE.name
        }
        if (persistentState.customHttpEnabled == enabled && !wasLegacy) return
        persistentState.customHttpEnabled = enabled
        persistentState.updateProxyStatus()
    }

    private fun setOrbot(enabled: Boolean, type: ProxyType) {
        val targetType = if (enabled) type.name else ProxyType.NONE.name
        OrbotHelper.selectedProxyType = targetType
        if (!enabled && ProxyProvider.ORBOT.name == persistentState.proxyProvider) {
            persistentState.proxyProvider = ProxyProvider.NONE.name
            persistentState.proxyType = ProxyType.NONE.name
        }
        val changed =
            persistentState.orbotEnabled != enabled ||
                persistentState.orbotProxyType != targetType
        persistentState.orbotProxyType = targetType
        persistentState.orbotEnabled = enabled
        if (changed) persistentState.updateProxyStatus()
    }

    // migrates legacy provider/type slot entries (WIREGUARD, ORBOT, CUSTOM/SOCKS5, CUSTOM/HTTP)
    // to their dedicated independent preferences while preserving pre-upgrade all-apps routing.
    suspend fun migrateCustomSocks5IfNeeded() {
        migrateMultiProxyIfNeeded()
    }

    suspend fun migrateMultiProxyIfNeeded() {
        val provider = ProxyProvider.getProxyProvider(persistentState.proxyProvider)
        val type = ProxyType.of(persistentState.proxyType)

        if (!persistentState.customSocks5Migrated) {
            if (provider.isProxyProviderCustom() && type.isSocks5Enabled()) {
                persistentState.customSocks5AllApps = true
                persistentState.customSocks5Enabled = true
                Logger.i(LOG_TAG_VPN, "migrated custom socks5 from provider slot, type: $type")
            }
            persistentState.customSocks5Migrated = true
        }

        // Also handle un-migrated state from either upgrade or backup restore
        val needsSlotMigration =
            !persistentState.multiProxyMigrated ||
                provider.isProxyProviderWireguard() ||
                provider.isProxyProviderCustom() ||
                provider.isProxyProviderOrbot()

        if (!needsSlotMigration) {
            migrateCustomProxyAllAppsIfNeeded()
            return
        }

        if (!WireguardManager.isAnyWgActive()) {
            runCatching { WireguardManager.load(forceRefresh = false) }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Logger.w(LOG_TAG_VPN, "migrateMultiProxyIfNeeded: wg load skipped: ${it.message}")
                }
        }
        when (provider) {
            ProxyProvider.WIREGUARD -> {
                persistentState.wireguardEnabled = WireguardManager.isAnyWgActive()
                persistentState.proxyProvider = ProxyProvider.NONE.name
                persistentState.proxyType = ProxyType.NONE.name
                Logger.i(LOG_TAG_VPN, "migrated wireguard from provider slot")
            }
            ProxyProvider.CUSTOM -> {
                if (type.isSocks5Enabled()) {
                    persistentState.customSocks5AllApps = true
                    persistentState.customSocks5Enabled = true
                    persistentState.customProxyAllAppsMigrated = false
                }
                if (type.isProxyTypeHasHttp()) {
                    persistentState.customHttpAllApps = true
                    persistentState.customHttpEnabled = true
                    persistentState.customProxyAllAppsMigrated = false
                }
                persistentState.proxyProvider = ProxyProvider.NONE.name
                persistentState.proxyType = ProxyType.NONE.name
                Logger.i(LOG_TAG_VPN, "migrated custom proxy ($type) from provider slot")
            }
            ProxyProvider.ORBOT -> {
                if (type.isAnyProxyEnabled()) {
                    persistentState.orbotProxyType = type.name
                    persistentState.orbotEnabled = true
                    OrbotHelper.selectedProxyType = type.name
                }
                persistentState.proxyProvider = ProxyProvider.NONE.name
                persistentState.proxyType = ProxyType.NONE.name
                Logger.i(LOG_TAG_VPN, "migrated orbot ($type) from provider slot")
            }
            ProxyProvider.TCP, ProxyProvider.NONE -> {
                // keep legacy TCP in provider/type slot; NONE is already clear
            }
        }
        if (WireguardManager.isAnyWgActive() && !persistentState.wireguardEnabled) {
            persistentState.wireguardEnabled = true
        }
        migrateCustomProxyAllAppsIfNeeded()
        persistentState.multiProxyMigrated = true
        persistentState.updateProxyStatus()
    }

    // resets non-WireGuard/non-SOCKS5 provider slots (orbot, tcp, custom http); WireGuard and
    // custom socks5 are managed via removeProxy(WIREGUARD, WIREGUARD) / removeProxy(SOCKS5, CUSTOM)
    fun removeAllProxies() {
        removeOrbot()
        persistentState.orbotEnabled = false
        persistentState.orbotProxyType = ProxyType.NONE.name
        persistentState.customHttpEnabled = false
        persistentState.proxyProvider = ProxyProvider.NONE.name
        persistentState.proxyType = ProxyType.NONE.name
        persistentState.updateProxyStatus()
    }

    private fun removeOrbot() {
        OrbotHelper.selectedProxyType = ProxyType.NONE.name
    }

    fun removeProxy(removeType: ProxyType, removeProvider: ProxyProvider) {
        if (removeProvider.isProxyProviderCustom()) {
            if (removeType.isProxyTypeSocks5()) {
                setCustomSocks5(false)
                return
            }
            if (removeType.isProxyTypeHttp()) {
                setCustomHttp(false)
                return
            }
            if (removeType.isProxyTypeHttpSocks5()) {
                setCustomSocks5(false)
                setCustomHttp(false)
                return
            }
        }

        if (removeProvider.isProxyProviderOrbot()) {
            setOrbot(false, ProxyType.NONE)
            return
        }

        if (removeProvider.isProxyProviderWireguard()) {
            setWireGuard(false)
            return
        }

        if (removeProvider.isProxyProviderTcp()) {
            persistentState.proxyProvider = ProxyProvider.NONE.name
            persistentState.proxyType = ProxyType.NONE.name
            persistentState.updateProxyStatus()
            return
        }

        removeAllProxies()
    }

    fun getProxyType(): String {
        return persistentState.proxyType
    }

    fun getProxyProvider(): String {
        return persistentState.proxyProvider
    }

    fun getOrbotProxyType(): String {
        if (persistentState.orbotEnabled) {
            return persistentState.orbotProxyType
        }
        if (ProxyProvider.getProxyProvider(persistentState.proxyProvider).isProxyProviderOrbot()) {
            return persistentState.proxyType
        }
        return ProxyType.NONE.name
    }

    private fun setProxy(type: ProxyType, provider: ProxyProvider) {
        persistentState.proxyProvider = provider.name
        persistentState.proxyType = type.name
        persistentState.updateProxyStatus()
    }

    // Returns the primary TunProxyMode (legacy diagnostic/TCP compatibility; GoVpnAdapter
    // registers each enabled proxy independently).
    fun getTunProxyMode(): TunProxyMode {
        if (isWireGuardEnabled()) {
            return TunProxyMode.WIREGUARD
        }

        if (isOrbotProxyEnabled()) {
            return TunProxyMode.ORBOT
        }

        if (isCustomHttpProxyEnabled()) {
            return TunProxyMode.HTTPS
        }

        if (isCustomSocks5Enabled()) {
            return TunProxyMode.SOCKS5
        }

        val type = persistentState.proxyType
        val provider = persistentState.proxyProvider
        Logger.d(LOG_TAG_VPN, "selected proxy type: $type, with provider as $provider")

        if (ProxyProvider.TCP.name == provider || ProxyType.TCP.name == type) {
            return TunProxyMode.TCP
        }
        return TunProxyMode.NONE
    }

    fun isCustomHttpProxyEnabled(): Boolean {
        if (persistentState.customHttpEnabled) return true

        val proxyProvider = ProxyProvider.getProxyProvider(persistentState.proxyProvider)
        if (!proxyProvider.isProxyProviderCustom()) return false

        val proxyType = ProxyType.of(persistentState.proxyType)
        return proxyType.isProxyTypeHttp() || proxyType.isProxyTypeHttpSocks5()
    }

    fun isCustomHttpAllApps(): Boolean {
        return isCustomHttpProxyEnabled() && persistentState.customHttpAllApps
    }

    fun isCustomSocks5Enabled(): Boolean {
        if (persistentState.customSocks5Enabled) return true

        val proxyProvider = ProxyProvider.getProxyProvider(persistentState.proxyProvider)
        if (!proxyProvider.isProxyProviderCustom()) return false

        val proxyType = ProxyType.of(persistentState.proxyType)
        return proxyType.isSocks5Enabled()
    }

    // custom socks5 is on in all-apps mode, see PersistentState#customSocks5AllApps
    fun isCustomSocks5AllApps(): Boolean {
        return isCustomSocks5Enabled() && persistentState.customSocks5AllApps
    }

    fun isOrbotProxyEnabled(): Boolean {
        if (persistentState.orbotEnabled) return true
        val proxyProvider = ProxyProvider.getProxyProvider(persistentState.proxyProvider)
        return proxyProvider.isProxyProviderOrbot()
    }

    fun isWgEnabled(): Boolean {
        return isWireGuardEnabled()
    }

    fun isProxyEnabled(): Boolean {
        if (isWireGuardEnabled()) return true
        if (isCustomSocks5Enabled()) return true
        if (isCustomHttpProxyEnabled()) return true
        if (isOrbotProxyEnabled()) return true

        val proxyProvider = ProxyProvider.getProxyProvider(persistentState.proxyProvider)
        if (proxyProvider.isProxyProviderNone()) return false

        val proxyType = ProxyType.of(persistentState.proxyType)
        return proxyType.isAnyProxyEnabled()
    }

    fun canEnableProxy(): Boolean {
        return !getBraveMode().isDnsMode()
    }

    // all proxies can run simultaneously as long as the app is not in DNS-only mode
    fun canEnableSocks5Proxy(): Boolean {
        return !getBraveMode().isDnsMode()
    }

    fun canEnableWireguardProxy(): Boolean {
        return !getBraveMode().isDnsMode()
    }

    fun canEnableHttpProxy(): Boolean {
        return !getBraveMode().isDnsMode()
    }

    fun canEnableTcpProxy(): Boolean {
        val proxyProvider = ProxyProvider.getProxyProvider(persistentState.proxyProvider)
        return !getBraveMode().isDnsMode() &&
            (proxyProvider.isProxyProviderNone() || proxyProvider.isProxyProviderTcp())
    }

    fun canEnableOrbotProxy(): Boolean {
        return canEnableProxy()
    }

    suspend fun getConnectedSocks5Proxy(): ProxyEndpoint? {
        return proxyEndpointRepository.getConnectedSocks5Proxy()
    }

    suspend fun getConnectedHttpProxy(): ProxyEndpoint? {
        return proxyEndpointRepository.getConnectedHttpProxy()
    }

    fun getCustomSocks5EndpointsLiveData(): LiveData<List<ProxyEndpoint>> {
        return proxyEndpointRepository.getEndpointsByModeLiveData(ProxyManager.ProxyMode.SOCKS5.value)
    }

    fun getCustomHttpEndpointsLiveData(): LiveData<List<ProxyEndpoint>> {
        return proxyEndpointRepository.getEndpointsByModeLiveData(ProxyManager.ProxyMode.HTTP.value)
    }

    suspend fun getCustomProxyEndpoints(mode: Int): List<ProxyEndpoint> {
        return proxyEndpointRepository.getEndpointsByMode(mode)
    }

    suspend fun getProxyEndpointById(id: Int): ProxyEndpoint? {
        return proxyEndpointRepository.getById(id)
    }

    private fun parseAllAppsProfileIds(raw: String): Set<String> {
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun isAllAppsForProxyProfile(proxyId: String): Boolean {
        if (proxyId.isBlank()) return false
        return proxyId in parseAllAppsProfileIds(persistentState.customProxyAllAppsIds)
    }

    suspend fun migrateCustomProxyAllAppsIfNeeded() {
        if (persistentState.customProxyAllAppsMigrated) return
        val ids = parseAllAppsProfileIds(persistentState.customProxyAllAppsIds).toMutableSet()
        var dbReadOk = true
        if (persistentState.customSocks5AllApps) {
            val s5Id = try {
                getSocks5ProxyDetails()?.id
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "failed reading custom socks5 proxy during allApps migration: ${e.message}")
                dbReadOk = false
                null
            }
            s5Id?.takeIf { it > 0 }?.let { ids.add(ProxyManager.s5ProxyId(it)) }
        }
        if (persistentState.customHttpAllApps) {
            val httpId = try {
                getHttpProxyDetails()?.id
            } catch (e: Exception) {
                Logger.w(LOG_TAG_VPN, "failed reading custom http proxy during allApps migration: ${e.message}")
                dbReadOk = false
                null
            }
            httpId?.takeIf { it > 0 }?.let { ids.add(ProxyManager.httpProxyId(it)) }
        }
        persistentState.customProxyAllAppsIds = ids.joinToString(",")
        if (dbReadOk) {
            persistentState.customProxyAllAppsMigrated = true
        }
    }

    suspend fun setAllAppsForProxyProfile(mode: Int, endpointId: Int, allApps: Boolean) {
        migrateCustomProxyAllAppsIfNeeded()
        if (endpointId <= 0) return
        val profilePid = ProxyManager.customProxyId(mode, endpointId)
        val ids = parseAllAppsProfileIds(persistentState.customProxyAllAppsIds).toMutableSet()
        if (allApps) ids.add(profilePid) else ids.remove(profilePid)
        persistentState.customProxyAllAppsIds = ids.joinToString(",")

        val isHttp = mode == ProxyManager.ProxyMode.HTTP.value
        val activeId = if (isHttp) getHttpProxyDetails()?.id else getSocks5ProxyDetails()?.id
        if (activeId == endpointId) {
            if (isHttp) {
                persistentState.customHttpAllApps = allApps
            } else {
                persistentState.customSocks5AllApps = allApps
            }
        }
    }

    suspend fun saveCustomProxyEndpoint(
        proxyEndpoint: ProxyEndpoint,
        activate: Boolean = false
    ): ProxyEndpoint {
        val isHttp = proxyEndpoint.proxyMode == ProxyManager.ProxyMode.HTTP.value
        val prevActive = if (isHttp) getHttpProxyDetails() else getSocks5ProxyDetails()
        val prevFwdr = prevActive?.proxyAppName.orEmpty()
        val isEnabledForMode = if (isHttp) isCustomHttpProxyEnabled() else isCustomSocks5Enabled()

        if (proxyEndpoint.id == 0 && !activate) {
            proxyEndpoint.isSelected = false
        }

        val saved =
            if (proxyEndpoint.id == 0) {
                val newId = proxyEndpointRepository.insertAndReturnId(proxyEndpoint).toInt()
                proxyEndpointRepository.getById(newId)
                    ?: ProxyEndpoint(
                        newId,
                        proxyEndpoint.proxyName,
                        proxyEndpoint.proxyMode,
                        proxyEndpoint.proxyType,
                        proxyEndpoint.proxyAppName,
                        proxyEndpoint.proxyIP,
                        proxyEndpoint.proxyPort,
                        proxyEndpoint.userName,
                        proxyEndpoint.password,
                        proxyEndpoint.isSelected,
                        proxyEndpoint.isCustom,
                        proxyEndpoint.isUDP,
                        proxyEndpoint.modifiedDataTime,
                        proxyEndpoint.latency
                    )
            } else {
                proxyEndpointRepository.update(proxyEndpoint)
                proxyEndpointRepository.getById(proxyEndpoint.id) ?: proxyEndpoint
            }

        if (activate) {
            return activateCustomProxyEndpoint(saved)
        }

        val isUpdatingActive =
            isEnabledForMode && (saved.isSelected || prevActive?.id == saved.id)
        if (isUpdatingActive) {
            if (isHttp) {
                customHttpEndpoint = saved
            } else {
                customSocks5Endpoint = saved
            }
            notifyCustomProxyUpdated(isHttp, prevFwdr != saved.proxyAppName.orEmpty())
        } else {
            if (isHttp && customHttpEndpoint?.id == saved.id) {
                customHttpEndpoint = saved
            } else if (!isHttp && customSocks5Endpoint?.id == saved.id) {
                customSocks5Endpoint = saved
            }
        }
        return saved
    }

    suspend fun activateCustomProxyEndpoint(endpoint: ProxyEndpoint): ProxyEndpoint {
        migrateMultiProxyIfNeeded()
        val isHttp = endpoint.proxyMode == ProxyManager.ProxyMode.HTTP.value
        val prevActive = if (isHttp) getHttpProxyDetails() else getSocks5ProxyDetails()
        val prevFwdr = prevActive?.proxyAppName.orEmpty()
        val wasEnabled = if (isHttp) isCustomHttpProxyEnabled() else isCustomSocks5Enabled()

        val ensured =
            if (endpoint.id == 0) {
                val newId = proxyEndpointRepository.insertAndReturnId(endpoint).toInt()
                proxyEndpointRepository.getById(newId)
                    ?: ProxyEndpoint(
                        newId,
                        endpoint.proxyName,
                        endpoint.proxyMode,
                        endpoint.proxyType,
                        endpoint.proxyAppName,
                        endpoint.proxyIP,
                        endpoint.proxyPort,
                        endpoint.userName,
                        endpoint.password,
                        isSelected = true,
                        endpoint.isCustom,
                        endpoint.isUDP,
                        endpoint.modifiedDataTime,
                        endpoint.latency
                    )
            } else {
                endpoint
            }

        proxyEndpointRepository.selectEndpoint(ensured.id, ensured.proxyMode)
        val active =
            (proxyEndpointRepository.getById(ensured.id) ?: ensured).also {
                it.isSelected = true
            }

        val profilePid = ProxyManager.customProxyId(active.proxyMode, active.id)
        val profileAllApps = isAllAppsForProxyProfile(profilePid)
        if (isHttp) {
            customHttpEndpoint = active
            persistentState.customHttpAllApps = profileAllApps
        } else {
            customSocks5Endpoint = active
            persistentState.customSocks5AllApps = profileAllApps
        }

        if (!wasEnabled) {
            addProxy(
                if (isHttp) ProxyType.HTTP else ProxyType.SOCKS5,
                ProxyProvider.CUSTOM
            )
        } else {
            notifyCustomProxyUpdated(isHttp, prevFwdr != active.proxyAppName.orEmpty())
        }
        return active
    }

    suspend fun deactivateCustomProxy(mode: Int) {
        migrateMultiProxyIfNeeded()
        val isHttp = mode == ProxyManager.ProxyMode.HTTP.value
        proxyEndpointRepository.clearSelectionForMode(mode)
        if (isHttp) {
            customHttpEndpoint = null
            removeProxy(ProxyType.HTTP, ProxyProvider.CUSTOM)
        } else {
            customSocks5Endpoint = null
            removeProxy(ProxyType.SOCKS5, ProxyProvider.CUSTOM)
        }
    }

    suspend fun deleteCustomProxyEndpoint(endpoint: ProxyEndpoint) {
        val isHttp = endpoint.proxyMode == ProxyManager.ProxyMode.HTTP.value
        val isEnabledForMode = if (isHttp) isCustomHttpProxyEnabled() else isCustomSocks5Enabled()
        val activeId = (if (isHttp) getHttpProxyDetails() else getSocks5ProxyDetails())?.id
        if (isEnabledForMode && (endpoint.isSelected || activeId == endpoint.id)) {
            deactivateCustomProxy(endpoint.proxyMode)
        }
        if (endpoint.id > 0) {
            proxyEndpointRepository.deleteById(endpoint.id)
            val profilePid = ProxyManager.customProxyId(endpoint.proxyMode, endpoint.id)
            ProxyManager.removeProxyId(profilePid)
            val ids = parseAllAppsProfileIds(persistentState.customProxyAllAppsIds).toMutableSet()
            if (ids.remove(profilePid)) {
                persistentState.customProxyAllAppsIds = ids.joinToString(",")
            }
            if (proxyEndpointRepository.getEndpointsByMode(endpoint.proxyMode).isEmpty()) {
                if (isHttp) {
                    persistentState.customHttpAllApps = false
                } else {
                    persistentState.customSocks5AllApps = false
                }
            }
        }
        if (isHttp) {
            if (customHttpEndpoint?.id == endpoint.id) customHttpEndpoint = null
        } else {
            if (customSocks5Endpoint?.id == endpoint.id) customSocks5Endpoint = null
        }
    }

    private suspend fun notifyCustomProxyUpdated(isHttp: Boolean, forwarderChanged: Boolean) {
        if (isHttp) {
            if (forwarderChanged) {
                VpnController.onCustomHttpForwarderChanged()
            } else {
                VpnController.readdHttpProxy()
            }
        } else {
            if (forwarderChanged) {
                VpnController.onCustomSocks5ForwarderChanged()
            } else {
                VpnController.readdSocks5Proxy()
            }
        }
    }

    // saves the endpoint and turns custom socks5 on
    suspend fun updateCustomSocks5Proxy(proxyEndpoint: ProxyEndpoint) {
        saveCustomProxyEndpoint(proxyEndpoint, activate = true)
    }

    // saves the endpoint without changing the on/off state; a running socks5 picks it up now
    suspend fun saveCustomSocks5Endpoint(proxyEndpoint: ProxyEndpoint) {
        saveCustomProxyEndpoint(proxyEndpoint, activate = false)
    }

    suspend fun updateOrbotProxy(proxyEndpoint: ProxyEndpoint) {
        proxyEndpointRepository.update(proxyEndpoint)
        orbotEndpoint = proxyEndpoint
    }

    // saves the endpoint and turns custom http on
    suspend fun updateCustomHttpProxy(proxyEndpoint: ProxyEndpoint) {
        saveCustomProxyEndpoint(proxyEndpoint, activate = true)
    }

    // saves the endpoint without changing the on/off state; a running http proxy picks it up now
    suspend fun saveCustomHttpEndpoint(proxyEndpoint: ProxyEndpoint) {
        saveCustomProxyEndpoint(proxyEndpoint, activate = false)
    }

    suspend fun updateOrbotHttpProxy(proxyEndpoint: ProxyEndpoint) {
        proxyEndpointRepository.update(proxyEndpoint)
    }

    fun stats(): String {
        val sb = StringBuilder()
        sb.append("   App version: ${persistentState.appVersion}\n")
        sb.append("   Brave mode: ${getBraveMode()}\n")

        sb.append("DNS \n")
        sb.append("   dns type: ${getDnsType()}\n")
        sb.append("   preferred: ${persistentState.connectedDnsName}\n")
        sb.append("   alg: ${persistentState.enableDnsAlg}\n")
        sb.append("   split: ${persistentState.splitDns}\n")
        sb.append("   local blocklist enabled: ${persistentState.blocklistEnabled}\n")
        sb.append("   local blocklist stamp: ${persistentState.localBlocklistStamp}\n")
        sb.append("   show icons: ${persistentState.fetchFavIcon}\n")
        sb.append("   dns booster: ${persistentState.enableDnsCache}\n")
        sb.append("   never proxy dns: ${!persistentState.proxyDns}\n")
        sb.append("   prevent dns leaks: ${persistentState.preventDnsLeaks}\n")
        sb.append("   block dns from unknown src: ${persistentState.blockDnsForUnknownApp}\n")
        sb.append("   use sys dns for undelegated domains: ${persistentState.useSystemDnsForUndelegatedDomains}\n")
        sb.append("   bypass-dns-mode: ${BlockFreeDnsModeBottomSheet.BlockFreeDnsMode.fromMode(persistentState.blockFreeDnsMode).name}\n")

        sb.append("Proxy \n")
        sb.append("   wg enabled: ${isWireGuardEnabled()}\n")
        sb.append("   socks5 enabled: ${isCustomSocks5Enabled()} (allApps=${isCustomSocks5AllApps()})\n")
        sb.append("   http enabled: ${isCustomHttpProxyEnabled()} (allApps=${isCustomHttpAllApps()})\n")
        sb.append("   orbot enabled: ${isOrbotProxyEnabled()} (type=${getOrbotProxyType()})\n")
        sb.append("   legacy type/provider: ${ProxyType.of(getProxyType()).name}/${getProxyProvider()}\n")

        sb.append("VPN \n")
        sb.append("   stall on nw loss: ${persistentState.stallOnNoNetwork}\n")
        sb.append("   do not route private ips: ${!persistentState.privateIps}\n")
        sb.append("   do not route carrier ips: ${persistentState.excludeCarrierIps}\n")
        sb.append("   use all available nws: ${persistentState.useMultipleNetworks}\n")
        sb.append("   vpn tun metered? ${persistentState.setVpnBuilderToMetered}\n")
        sb.append("   meter mobile nw: ${persistentState.treatOnlyMobileNetworkAsMetered}\n")
        sb.append("   loopback? ${persistentState.routeRethinkInRethink}\n")
        sb.append("   bootstrap dns: ${persistentState.defaultDnsUrl}\n")
        sb.append("   conn policy: ${persistentState.vpnBuilderPolicy}\n")
        sb.append("   loopback proxy fwdr apps: ${!persistentState.excludeAppsInProxy}\n")
        sb.append("   randomize wg port: ${persistentState.randomizeListenPort}\n")
        sb.append("   global proxy lockdown: ${persistentState.wgGlobalLockdown}\n")
        sb.append("   flood wg: ${persistentState.floodWireGuard}\n")
        sb.append("   persistent keepalive: ${persistentState.smartPersistentKeepalive}\n")
        sb.append("   shorter TCP keepalive: ${persistentState.tcpKeepAlive}\n")
        sb.append("   endpoint independent mapping: ${persistentState.endpointIndependence}\n")
        sb.append("   idle timeout: ${persistentState.dialTimeoutSec}\n")
        sb.append("   bandwidth booster: ${persistentState.useMaxMtu}\n")
        sb.append("   socket buffer sz: ${persistentState.socketBufferSizeBytes}\n")
        sb.append("   internet protocol: ${getInternetProtocol()}\n")
        sb.append("   protocol translation mode: ${getProtocolTranslationMode()}\n")
        sb.append("   remember uninstalled apps: ${persistentState.tombstoneApps}\n")
        sb.append("   pcap mode: ${getPcapFilePath()}\n")

        return sb.toString()
    }

    suspend fun getLeastLoggedNetworkLogs(): Long {
        val a =
            if (getBraveMode().isDnsMode()) {
                dnsLogs.getLeastLoggedTime()
            } else {
                networkLogs.getLeastLoggedTime()
            }
        return a
    }

    // total connections available in the database. Network logs are split
    // across two tables with disjoint uid ranges (RethinkLog holds Rethink's
    // own traffic), so the true count is the sum of both; each source emits
    // on its table's invalidation and the sum re-publishes on either change.
    val networkLogsCount: LiveData<Long> = MediatorLiveData<Long>().apply {
        var connCount = 0L
        var rethinkCount = 0L
        fun recompute() {
            value = connCount + rethinkCount
        }
        addSource(networkLogs.logsCount()) {
            connCount = it
            recompute()
        }
        addSource(rethinkLogs.logsCount()) {
            rethinkCount = it
            recompute()
        }
    }

    val dnsLogsCount: LiveData<Long> = dnsLogs.logsCount()

    val connectedProxy: LiveData<ProxyEndpoint?> =
        proxyEndpointRepository.getConnectedProxyLiveData()
}
