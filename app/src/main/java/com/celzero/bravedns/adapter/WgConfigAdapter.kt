/*
 * Copyright 2023 RethinkDNS and its authors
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
package com.celzero.bravedns.adapter

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_PROXY
import com.celzero.bravedns.util.Logger.LOG_TAG_UI
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.R
import com.celzero.bravedns.adapter.OneWgConfigAdapter.DnsStatusListener
import com.celzero.bravedns.customdownloader.IpInfoDownloader
import com.celzero.bravedns.database.EventSource
import com.celzero.bravedns.database.EventType
import com.celzero.bravedns.database.Severity
import com.celzero.bravedns.database.WgConfigFiles
import com.celzero.bravedns.database.WgConfigFilesImmutable
import com.celzero.bravedns.databinding.ListItemWgGeneralInterfaceBinding
import com.celzero.bravedns.net.doh.Transaction
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.ProxyManager.ID_WG_BASE
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.service.WireguardManager.WG_UPTIME_THRESHOLD
import com.celzero.bravedns.ui.activity.WgConfigDetailActivity
import com.celzero.bravedns.ui.activity.WgConfigEditorActivity.Companion.INTENT_EXTRA_WG_ID
import com.celzero.bravedns.util.StatusTicker
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.fetchColor
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.wireguard.WgHopManager
import inet.ipaddr.HostName
import com.celzero.bravedns.wireguard.WgInterface
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.RouterStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds
import androidx.core.view.isVisible
import com.celzero.bravedns.service.IpRulesManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class WgConfigAdapter(private val context: Context, private val listener: DnsStatusListener, private val splitDns: Boolean, private val eventLogger: EventLogger) :
    PagingDataAdapter<WgConfigFiles, WgConfigAdapter.WgInterfaceViewHolder>(DIFF_CALLBACK) {

    private var lifecycleOwner: LifecycleOwner? = null

    companion object {
        private const val DELAY_MS = 1500L
        private const val TAG = "WgCfgAdapter"
        private val DIFF_CALLBACK =
            object : DiffUtil.ItemCallback<WgConfigFiles>() {

                override fun areItemsTheSame(
                    oldConnection: WgConfigFiles,
                    newConnection: WgConfigFiles
                ): Boolean {
                    return oldConnection == newConnection
                }

                override fun areContentsTheSame(
                    oldConnection: WgConfigFiles,
                    newConnection: WgConfigFiles
                ): Boolean {
                    return oldConnection == newConnection
                }
            }
    }

    override fun onBindViewHolder(holder: WgInterfaceViewHolder, position: Int) {
        if (lifecycleOwner == null) {
            lifecycleOwner = holder.itemView.findViewTreeLifecycleOwner()
        }
        val item = getItem(position)
        val wgConfigFiles: WgConfigFiles = item ?: return
        holder.update(wgConfigFiles)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        statusTicker.cancel()
        statusHolders.clear()
        lifecycleOwner = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WgInterfaceViewHolder {
        val itemBinding =
            ListItemWgGeneralInterfaceBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
        if (lifecycleOwner == null) {
            lifecycleOwner = parent.findViewTreeLifecycleOwner()
        }
        return WgInterfaceViewHolder(itemBinding)
    }

    private val statusHolders = mutableListOf<WgInterfaceViewHolder>()
    private val statusTicker = StatusTicker()

    private fun registerForStatusUpdates(holder: WgInterfaceViewHolder) {
        if (statusHolders.contains(holder)) return
        statusHolders.add(holder)
        if (!ensureStatusTicker()) refreshStatuses()
    }

    private fun unregisterFromStatusUpdates(holder: WgInterfaceViewHolder) {
        statusHolders.remove(holder)
        if (statusHolders.isEmpty()) {
            statusTicker.cancel()
        }
    }

    private fun ensureStatusTicker(): Boolean {
        val owner = lifecycleOwner ?: return false
        return statusTicker.start(owner.lifecycleScope, DELAY_MS) { refreshStatuses() }
    }

    private fun refreshStatuses(): Boolean {
        val iterator = statusHolders.iterator()
        val active = ArrayList<WgInterfaceViewHolder>()
        while (iterator.hasNext()) {
            val holder = iterator.next()
            val lifecycleActive =
                lifecycleOwner?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true
            if (!lifecycleActive || holder.bindingAdapterPosition == RecyclerView.NO_POSITION) {
                iterator.remove()
                continue
            }
            active.add(holder)
        }
        if (active.isEmpty()) {
            statusTicker.cancel()
            return false
        }
        io {
            active.forEach { it.pollStatus() }
        }
        return true
    }

    override fun onViewDetachedFromWindow(holder: WgInterfaceViewHolder) {
        super.onViewDetachedFromWindow(holder)
        holder.cancelJobIfAny()
    }

    inner class WgInterfaceViewHolder(private val b: ListItemWgGeneralInterfaceBinding) :
        RecyclerView.ViewHolder(b.root) {

        private var boundConfig: WgConfigFiles? = null

        fun update(config: WgConfigFiles) {
            boundConfig = config
            b.interfaceNameText.text = config.name
            b.interfaceNameText.isSelected = true
            b.interfaceIdText.text = context.getString(R.string.single_argument_parenthesis, config.id.toString())
            b.interfaceSwitch.isChecked = config.isActive && VpnController.hasTunnel()
            setupClickListeners(config)
            val appsCount = ProxyManager.getAppCountForProxy(ID_WG_BASE + config.id)
            updateUi(config, appsCount)
            updateStatusJob(config)
            updateHopSrcChip(config.id)
            updateAmneziaChip(config)
            updateHoppingChip(config.id)
            io {
                ProxyManager.ensureLoaded()
                val loadedAppsCount = ProxyManager.getAppCountForProxy(ID_WG_BASE + config.id)
                if (loadedAppsCount != appsCount) {
                    uiCtx {
                        if (boundConfig?.id == config.id) {
                            updateUi(config, loadedAppsCount)
                        }
                    }
                }
                updateFlag(null, config.id)
            }
        }

        private fun updateStatusJob(config: WgConfigFiles) {
            if (config.isActive && VpnController.hasTunnel()) {
                registerForStatusUpdates(this)
            } else {
                cancelJobIfAny()
                disableInactiveConfig(config)
            }
        }

        private fun disableInactiveConfig(config: WgConfigFiles) {
            if (config.isLockdown) {
                b.protocolInfoChipGroup.visibility = View.GONE
                b.interfaceActiveLayout.visibility = View.GONE
                b.interfaceStatus.visibility = View.GONE
            } else {
                b.interfaceAppsCount.visibility = View.GONE
                b.interfaceActiveLayout.visibility = View.GONE
                b.interfaceDetailCard.strokeColor = fetchColor(context, R.attr.background)
                b.interfaceDetailCard.strokeWidth = 0
                b.interfaceSwitch.isChecked = false
                b.protocolInfoChipGroup.visibility = View.GONE
                b.interfaceStatus.visibility = View.VISIBLE
                b.interfaceStatus.text =
                    context.getString(R.string.lbl_disabled).replaceFirstChar(Char::titlecase)
                updateProtocolChip(Pair(false, false))
                updateSplitTunnelChip(false)
                updateHopSrcChip(config.id)
                updateAmneziaChip(config)
                updateHoppingChip(config.id)
            }
        }

        fun cancelJobIfAny() {
            unregisterFromStatusUpdates(this)
        }

        suspend fun pollStatus() {
            val config = boundConfig ?: return
            updateStatus(config)
        }

        private fun updateProtocolChip(pair: Pair<Boolean, Boolean>?) {
            if (pair == null) return

            if (!pair.first && !pair.second) {
                b.protocolInfoChipIpv4.visibility = View.GONE
                b.protocolInfoChipIpv6.visibility = View.GONE
                return
            }
            b.protocolInfoChipGroup.visibility = View.VISIBLE
            b.protocolInfoChipIpv4.visibility = View.GONE
            b.protocolInfoChipIpv6.visibility = View.GONE
            if (pair.first) {
                b.protocolInfoChipIpv4.visibility = View.VISIBLE
                b.protocolInfoChipIpv4.text = context.getString(R.string.settings_ip_text_ipv4)
            } else {
                b.protocolInfoChipIpv4.visibility = View.GONE
            }
            if (pair.second) {
                b.protocolInfoChipIpv6.visibility = View.VISIBLE
                b.protocolInfoChipIpv6.text = context.getString(R.string.settings_ip_text_ipv6)
            } else {
                b.protocolInfoChipIpv6.visibility = View.GONE
            }
        }

        private fun updateSplitTunnelChip(isSplitTunnel: Boolean) {
            if (isSplitTunnel) {
                b.chipSplitTunnel.visibility = View.VISIBLE
            } else {
                b.chipSplitTunnel.visibility = View.GONE
            }
        }

        private fun updateHopSrcChip(id: Int) {
            val sid = ID_WG_BASE + id
            val hop = WgHopManager.getMapBySrc(sid)
            if (hop.isNotEmpty()) {
                b.protocolInfoChipGroup.visibility = View.VISIBLE
                b.chipHopSrc.visibility = View.VISIBLE
                b.chipHopSrc.text = context.getString(
                    R.string.two_argument_space,
                    context.getString(R.string.symbol_bunny),
                    context.getString(R.string.lbl_hopping)
                )
            } else {
                b.chipHopSrc.visibility = View.GONE
            }
        }

        private fun updateHoppingChip(id: Int) {
            val sid = ID_WG_BASE + id
            val hops = WgHopManager.getMapByHop(sid)
            if (hops.isNotEmpty()) {
                b.protocolInfoChipGroup.visibility = View.VISIBLE
                b.chipHopping.visibility = View.VISIBLE
                val hopContentTxt = context.getString(
                    R.string.two_argument_colon, context.getString(R.string.lbl_hop),
                    hops.joinToString { it.src })
                b.chipHopping.text = context.getString(
                    R.string.two_argument_space,
                    context.getString(R.string.symbol_satellite),
                    hopContentTxt
                )
            } else {
                b.chipHopping.visibility = View.GONE
            }
        }

        private fun stripPort(addr: String): String {
            return IpRulesManager.splitHostPort(addr).first
        }

        private suspend fun updateFlag(addr: String?, configId: Int) {
            var ip: String? = addr?.split(",")?.firstOrNull()?.trim()?.let { stripPort(it) }

            if (ip.isNullOrBlank()) {
                val c = WireguardManager.getConfigById(configId)
                val host =
                    c?.getPeers()
                        ?.getOrNull(0)
                        ?.getEndpoint()
                        ?.orElse(null)
                        ?.let { stripPort(it) }
                if (!host.isNullOrBlank() && HostName(host).asAddress() != null) {
                    ip = host
                }
            }

            Logger.d(LOG_TAG_UI, "$TAG ip: $ip, stats-addr: ${addr}, configId: $configId")

            if (ip.isNullOrBlank()) {
                uiCtx { b.interfaceFlagText.visibility = View.GONE }
                return
            }

            val ipInfo = IpInfoDownloader.getIpInfo(ip)
            uiCtx {
                if (ipInfo != null && ipInfo.countryCode.isNotEmpty()) {
                    b.interfaceFlagText.text = Utilities.getFlag(ipInfo.countryCode)
                    b.interfaceFlagText.visibility = View.VISIBLE
                } else {
                    b.interfaceFlagText.visibility = View.GONE
                }
            }
            Logger.d(LOG_TAG_UI, "$TAG cc: ${ipInfo?.countryCode}, flag? ${b.interfaceFlagText.isVisible}, ipInfo: $ipInfo")
        }

        private suspend fun updateStatus(config: WgConfigFiles) {
            val id = ID_WG_BASE + config.id
            val statusId = VpnController.getProxyStatusById(id)
            val pair = VpnController.getSupportedIpVersion(id)
            val c = WireguardManager.getConfigById(config.id)
            val stats = VpnController.getProxyStats(id)
            val addr = VpnController.getProxyAddrById(id)
            val dnsStatusId = if (splitDns) {
                VpnController.getDnsStatus(id)
            } else {
                null
            }
            val isSplitTunnel =
                if (c?.getPeers()?.isNotEmpty() == true) {
                    VpnController.isSplitTunnelProxy(id, pair)
                } else {
                    false
                }

            uiCtx {
                updateStatusUi(config, statusId, dnsStatusId, stats)
                updateProtocolChip(pair)
                updateSplitTunnelChip(isSplitTunnel)
                if (!b.interfaceFlagText.isVisible) io { updateFlag(addr, config.id) }
            }
        }

        private fun updateAmneziaChip(config: WgConfigFiles) {
            val c = WireguardManager.getConfigById(config.id) ?: return

            c.getInterface()?.let {
                if (isAmneziaConfig(it)) {
                    b.protocolInfoChipGroup.visibility = View.VISIBLE
                    b.chipAmnezia.visibility = View.VISIBLE
                } else {
                    b.chipAmnezia.visibility = View.GONE
                }
            }
        }

        private fun isAmneziaConfig(c: WgInterface): Boolean {
            // TODO: should we add more checks here?
            // consider the config values jc, jmin, jmax, h1, h2, h3, h4, s1, s2
            return c.getJc().isPresent || c.getJmin().isPresent || c.getJmax().isPresent ||
                    c.getH1().isPresent || c.getH2().isPresent || c.getH3().isPresent ||
                    c.getH4().isPresent || c.getS1().isPresent || c.getS2().isPresent
        }

        private fun updateUi(mapping: WgConfigFiles, appsCount: Int) {
            b.interfaceAppsCount.visibility = View.VISIBLE
            b.chipProperties.text = ""
            if (mapping.isCatchAll) {
                b.chipProperties.visibility = View.VISIBLE
                b.chipProperties.text = context.getString(R.string.symbol_lightening)
            }
            if (mapping.isLockdown) {
                if (!mapping.isActive) {
                    b.interfaceDetailCard.strokeWidth = 2
                    b.interfaceDetailCard.strokeColor = fetchColor(context, R.attr.accentBad)
                }
                b.chipProperties.visibility = View.VISIBLE
                b.chipProperties.text = context.getString(R.string.two_argument_space, b.chipProperties.text.toString(), context.getString(R.string.symbol_lockdown))
            }
            if (mapping.useOnlyOnMetered) {
                b.chipProperties.visibility = View.VISIBLE
                b.chipProperties.text = context.getString(R.string.two_argument_space,b.chipProperties.text.toString(), context.getString(R.string.symbol_mobile))
            }
            if (mapping.ssidEnabled) {
                b.chipProperties.visibility = View.VISIBLE
                b.chipProperties.text = context.getString(
                    R.string.two_argument_space,
                    b.chipProperties.text.toString(),
                    context.getString(R.string.symbol_id)
                )
            }

            val visible = if (b.chipProperties.text.isNotEmpty()) View.VISIBLE else View.GONE
            b.chipProperties.visibility = visible

            if (!mapping.isActive) {
                // no need to update the apps count if the config is disabled
                b.interfaceAppsCount.visibility = View.GONE
                b.interfaceActiveLayout.visibility = View.GONE
            } else if (mapping.isCatchAll) {
                b.interfaceAppsCount.text = context.getString(R.string.routing_remaining_apps)
                b.interfaceAppsCount.setTextColor(fetchColor(context, R.attr.primaryLightColorText))
            } else {
                b.interfaceAppsCount.text = context.getString(R.string.firewall_card_status_active, appsCount.toString())
                if (appsCount == 0) {
                    b.interfaceAppsCount.setTextColor(fetchColor(context, R.attr.accentBad))
                } else {
                    b.interfaceAppsCount.setTextColor(fetchColor(context, R.attr.primaryLightColorText))
                }
            }
        }

        private fun updateStatusUi(config: WgConfigFiles, statusPair: Pair<Int?, String>, dnsStatusId: Int?, stats: RouterStats?) {
            if (config.isActive) {
                b.interfaceSwitch.isChecked = true
                b.interfaceDetailCard.strokeWidth = 2
                b.interfaceStatus.visibility = View.VISIBLE
                b.interfaceActiveLayout.visibility = View.VISIBLE
                val time = getUpTime(stats)
                val rxtx = getRxTx(stats)
                if (time.isNotEmpty()) {
                    val t = context.getString(R.string.logs_card_duration, time)
                    b.interfaceActiveUptime.text =
                        context.getString(
                            R.string.two_argument_space,
                            context.getString(R.string.lbl_active),
                            t
                        )
                } else {
                    b.interfaceActiveUptime.text = context.getString(R.string.lbl_active)
                }
                b.interfaceActiveRxTx.text = rxtx

                if (dnsStatusId != null) {
                    // check for dns failure cases and update the UI
                    if (isDnsError(dnsStatusId) && statusPair.first != Backend.TPU) {
                        b.interfaceDetailCard.strokeColor =
                            fetchColor(context, R.attr.chipTextNegative)
                        val humanReadableLastOk = getHumanReadableLastOk(stats).toString()
                        // show last ok time if available
                        if (humanReadableLastOk.isEmpty()) {
                            b.interfaceStatus.text = context.getString(
                                R.string.status_failing
                            ).replaceFirstChar(Char::titlecase)
                        } else {
                            b.interfaceStatus.text = context.getString(
                                R.string.about_version_install_source,
                                context.getString(R.string.status_failing)
                                    .replaceFirstChar(Char::titlecase), humanReadableLastOk
                            )
                        }
                        Logger.d(
                            LOG_TAG_UI,
                            "$TAG DNS failing, status updated to failing with stroke color chipTextNegative, lastok:${stats?.lastOK}, since:${stats?.since}, humanReadableLastOk:$humanReadableLastOk"
                        )
                    } else {
                        // if dns status is not failing, then update the proxy status
                        updateProxyStatusUi(statusPair, stats)
                    }
                } else {
                    // in one wg mode, if dns status should be available, this is a fallback case
                    updateProxyStatusUi(statusPair, stats)
                }
            } else {
                b.interfaceActiveLayout.visibility = View.GONE
                b.interfaceDetailCard.strokeColor = fetchColor(context, R.attr.background)
                b.interfaceDetailCard.strokeWidth = 0
                b.interfaceSwitch.isChecked = false
                b.interfaceAppsCount.visibility = View.GONE
                b.interfaceStatus.visibility = View.VISIBLE
                b.interfaceStatus.text =
                    context.getString(R.string.lbl_disabled).replaceFirstChar(Char::titlecase)
            }
        }

        private fun getStrokeColorForStatus(status: UIUtils.ProxyStatus?, stats: RouterStats?): Int {
            val now = System.currentTimeMillis()
            val lastOk = stats?.lastOK ?: 0L
            val since = stats?.since ?: 0L
            val isFailing = now - since > WG_UPTIME_THRESHOLD && lastOk == 0L
            return when (status) {
                UIUtils.ProxyStatus.TOK -> if (isFailing) R.attr.chipTextNeutral else R.attr.accentGood
                UIUtils.ProxyStatus.TUP, UIUtils.ProxyStatus.TZZ -> R.attr.chipTextNeutral
                else -> R.attr.chipTextNegative // TKO, TEND, TNT
            }
        }

        private fun getStatusText(
            status: UIUtils.ProxyStatus?,
            humanReadableLastOk: String? = null,
            stats: RouterStats?,
            errMsg: String? = null
        ): String {
            if (status == null) {
                val txt = if (!errMsg.isNullOrEmpty()) {
                    context.getString(R.string.status_waiting) + " ($errMsg)"
                } else {
                    context.getString(R.string.status_waiting)
                }
                return txt.replaceFirstChar(Char::titlecase)
            }

            // no need to check for lastOk/since for paused wg
            if (status == UIUtils.ProxyStatus.TPU) {
                return context.getString(UIUtils.getProxyStatusStringRes(status.id))
                            .replaceFirstChar(Char::titlecase)
            }

            val now = System.currentTimeMillis()
            val lastOk = stats?.lastOK ?: 0L
            val since = stats?.since ?: 0L
            if (now - since > WG_UPTIME_THRESHOLD && lastOk == 0L) {
                return context.getString(R.string.status_failing).replaceFirstChar(Char::titlecase)
            }

            val baseText = context.getString(UIUtils.getProxyStatusStringRes(status.id))
                .replaceFirstChar(Char::titlecase)

            return if (stats?.lastOK != 0L && humanReadableLastOk != null) {
                context.getString(R.string.about_version_install_source, baseText, humanReadableLastOk)
            } else {
                baseText
            }
        }

        private fun updateProxyStatusUi(statusPair: Pair<Int?, String>, stats: RouterStats?) {
            val status = UIUtils.ProxyStatus.entries.find { it.id == statusPair.first } // Convert to enum

            val humanReadableLastOk = getHumanReadableLastOk(stats).toString()

            val strokeColor = getStrokeColorForStatus(status, stats)
            b.interfaceDetailCard.strokeColor = fetchColor(context, strokeColor)
            val statusText = getStatusText(status, humanReadableLastOk, stats, statusPair.second)

            b.interfaceStatus.text = statusText
            Logger.d(LOG_TAG_UI, "$TAG status updated to $statusText (${status?.id} - ${status?.name}) with stroke color $strokeColor, lastok:${stats?.lastOK}, since:${stats?.since}, humanReadableLastOk:$humanReadableLastOk")
        }

        private fun isDnsError(statusId: Int?): Boolean {
            if (statusId == null) return true

            val s = Transaction.Status.fromId(statusId)
            return s == Transaction.Status.BAD_QUERY || s == Transaction.Status.BAD_RESPONSE || s == Transaction.Status.NO_RESPONSE || s == Transaction.Status.SEND_FAIL || s == Transaction.Status.CLIENT_ERROR || s == Transaction.Status.INTERNAL_ERROR || s == Transaction.Status.TRANSPORT_ERROR
        }

        private fun getRxTx(stats: RouterStats?): String {
            if (stats == null) return ""
            val rx =
                context.getString(
                    R.string.symbol_download,
                    Utilities.humanReadableByteCount(stats.rx, true)
                )
            val tx =
                context.getString(
                    R.string.symbol_upload,
                    Utilities.humanReadableByteCount(stats.tx, true)
                )
            return context.getString(R.string.two_argument_space, tx, rx)
        }

        private fun getUpTime(stats: RouterStats?): CharSequence {
            if (stats == null) {
                return ""
            }
            if (stats.since <= 0L) {
                return ""
            }
            val now = System.currentTimeMillis()
            // returns a string describing 'time' as a time relative to 'now'
            return DateUtils.getRelativeTimeSpanString(
                stats.since,
                now,
                DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE
            )
        }

        private fun getHumanReadableLastOk(stats: RouterStats?): CharSequence {
            if (stats == null) {
                return ""
            }
            if (stats.lastOK <= 0L) {
                return ""
            }
            val now = System.currentTimeMillis()
            // returns a string describing 'time' as a time relative to 'now'
            return DateUtils.getRelativeTimeSpanString(
                stats.lastOK,
                now,
                DateUtils.SECOND_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE
            )
        }

        fun setupClickListeners(config: WgConfigFiles) {
            b.interfaceDetailCard.setOnClickListener { launchConfigDetail(config.id) }

            b.interfaceSwitch.setOnCheckedChangeListener(null)
            b.interfaceSwitch.setOnClickListener {
                val cfg = config.toImmutable()
                io {
                    if (b.interfaceSwitch.isChecked) {
                        enableWgIfPossible(cfg)
                    } else {
                        disableWgIfPossible(cfg)
                    }
                }
            }
        }

        private suspend fun disableWgIfPossible(cfg: WgConfigFilesImmutable) {
            if (!VpnController.hasTunnel()) {
                Logger.i(LOG_TAG_PROXY, "$TAG VPN not active, cannot enable WireGuard")
                uiCtx {
                    Utilities.showToastUiCentered(
                        context,
                            context.getString(R.string.settings_socks5_vpn_disabled_error),
                        Toast.LENGTH_LONG
                    )
                    // reset the check box
                    b.interfaceSwitch.isChecked = true
                }
                return
            }

            if (WireguardManager.canDisableConfig(cfg)) {
                WireguardManager.disableConfig(cfg)
                logEvent("Wireguard disable", "Disabled WireGuard config: ${cfg.name} (id: ${cfg.id})")
            } else {
                if (cfg.isCatchAll) {
                    uiCtx {
                        Utilities.showToastUiCentered(
                            context,
                            context.getString(R.string.wireguard_disable_failure),
                            Toast.LENGTH_LONG
                        )
                        b.interfaceSwitch.isChecked = true
                    }
                } else {
                    uiCtx {
                        Utilities.showToastUiCentered(
                            context,
                            context.getString(R.string.wireguard_disable_failure_relay),
                            Toast.LENGTH_LONG
                        )
                        b.interfaceSwitch.isChecked = true
                    }
                }
            }

            uiCtx { listener.onDnsStatusChanged() }
        }

        private suspend fun enableWgIfPossible(cfg: WgConfigFilesImmutable) {

            if (!VpnController.hasTunnel()) {
                Logger.i(LOG_TAG_PROXY, "$TAG VPN not active, cannot enable WireGuard")
                uiCtx {
                    Utilities.showToastUiCentered(
                        context,
                            context.getString(R.string.settings_socks5_vpn_disabled_error),
                        Toast.LENGTH_LONG
                    )
                    // reset the check box
                    b.interfaceSwitch.isChecked = false
                }
                return
            }

            // checks only for app mode, so show appropriate error message if not enabled
            if (!WireguardManager.canEnableProxy()) {
                Logger.i(LOG_TAG_PROXY, "$TAG not in DNS+Firewall mode, cannot enable WireGuard")
                uiCtx {
                    // reset the check box
                    b.interfaceSwitch.isChecked = false
                    Utilities.showToastUiCentered(
                        context,
                        context.getString(R.string.wireguard_dns_mode_conflict),
                        Toast.LENGTH_LONG
                    )
                }
                return
            }

            if (WireguardManager.oneWireGuardEnabled()) {
                // this should not happen, ui is disabled if one wireGuard is enabled
                Logger.w(LOG_TAG_PROXY, "$TAG one wireGuard is already enabled")
                uiCtx {
                    // reset the check box
                    b.interfaceSwitch.isChecked = false
                    Utilities.showToastUiCentered(
                        context,
                        context.getString(R.string.wireguard_one_wg_active_conflict),
                        Toast.LENGTH_LONG
                    )
                }
                return
            }

            if (!WireguardManager.isValidConfig(cfg.id)) {
                Logger.i(LOG_TAG_PROXY, "$TAG invalid WireGuard config")
                uiCtx {
                    // reset the check box
                    b.interfaceSwitch.isChecked = false
                    showInvalidConfigDialog()
                }
                return
            }

            // key overlap is a warning now: the user can proceed or keep the config disabled
            if (!WireguardManager.canEnableProxy(cfg.id)) {
                Logger.i(LOG_TAG_PROXY, "$TAG wg keys overlap with an active config: ${cfg.id}")
                uiCtx { showDuplicateKeysWarningDialog { io { enableWg(cfg) } } }
                return
            }

            enableWg(cfg)
        }

        private suspend fun enableWg(cfg: WgConfigFilesImmutable) {
            WireguardManager.enableConfig(cfg)
            logEvent("Wireguard enable", "Enabled WireGuard config: ${cfg.name} (id: ${cfg.id})")
            uiCtx { listener.onDnsStatusChanged() }
        }

        // Warns that the config's keys are already in use by another active config.
        // Proceed enables the config anyway; OK keeps it disabled.
        private fun showDuplicateKeysWarningDialog(onProceed: () -> Unit) {
            val ctx = context
            if (ctx is android.app.Activity && !ctx.isFinishing) {
                val dialog = MaterialAlertDialogBuilder(ctx, R.style.App_Dialog_NoDim)
                    .setTitle(R.string.wireguard_duplicate_keys_warning_title)
                    .setMessage(R.string.wireguard_duplicate_keys_warning)
                    .setCancelable(true)
                    .setPositiveButton(R.string.dns_info_positive) { d, _ ->
                        b.interfaceSwitch.isChecked = false
                        d.dismiss()
                    }
                    .setNeutralButton(R.string.lbl_proceed) { _, _ -> onProceed() }
                    .create()
                dialog.setOnCancelListener { b.interfaceSwitch.isChecked = false }
                dialog.show()
            } else {
                // no activity context: fall back to keeping the config disabled
                b.interfaceSwitch.isChecked = false
                Utilities.showToastUiCentered(
                    context,
                    context.getString(R.string.wireguard_duplicate_keys_warning),
                    Toast.LENGTH_LONG
                )
            }
        }

        // Shows an "invalid config" AlertDialog when an Activity context is
        // available; otherwise falls back to a toast so the error is never silently dropped.
        private fun showInvalidConfigDialog() {
            val ctx = context
            if (ctx is android.app.Activity && !ctx.isFinishing) {
                MaterialAlertDialogBuilder(ctx, R.style.App_Dialog_NoDim)
                    .setTitle(R.string.wireguard_invalid_config_title)
                    .setMessage(R.string.wireguard_invalid_config_message)
                    .setCancelable(true)
                    .setPositiveButton(R.string.lbl_dismiss) { d, _ -> d.dismiss() }
                    .show()
            } else {
                Utilities.showToastUiCentered(
                    context,
                    context.getString(R.string.wireguard_invalid_config_message),
                    Toast.LENGTH_LONG
                )
            }
        }

        private fun launchConfigDetail(id: Int) {
            if (!VpnController.hasTunnel()) {
                Utilities.showToastUiCentered(
                    context,
                    context.getString(R.string.ssv_toast_start_rethink),
                    Toast.LENGTH_SHORT
                )
                return
            }

            val intent = Intent(context, WgConfigDetailActivity::class.java)
            intent.putExtra(INTENT_EXTRA_WG_ID, id)
            intent.putExtra(
                WgConfigDetailActivity.INTENT_EXTRA_WG_TYPE,
                WgConfigDetailActivity.WgType.DEFAULT.value
            )
            context.startActivity(intent)
        }
    }

    private fun logEvent(msg: String, details: String) {
        eventLogger.log(EventType.PROXY_SWITCH, Severity.LOW, msg, EventSource.UI, false, details)
    }

    private suspend fun uiCtx(f: suspend () -> Unit) {
        val owner = lifecycleOwner ?: (context as? LifecycleOwner) ?: return

        withContext(Dispatchers.Main.immediate) {
            if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                return@withContext
            }

            f()
        }
    }

    private fun io(f: suspend () -> Unit): Job? {
        if (lifecycleOwner == null) {
            return null
        }
        return lifecycleOwner?.lifecycleScope?.launch(Dispatchers.IO) { f() }
    }
}
