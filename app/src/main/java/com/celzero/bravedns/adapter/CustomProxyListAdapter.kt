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
package com.celzero.bravedns.adapter

import android.content.Context
import android.content.res.ColorStateList
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.R
import com.celzero.bravedns.customdownloader.IpInfoDownloader
import com.celzero.bravedns.database.ProxyEndpoint
import com.celzero.bravedns.databinding.ListItemCustomProxyBinding
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.service.WireguardManager.WG_UPTIME_THRESHOLD
import com.celzero.bravedns.util.CustomProxyHelper
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_PROXY
import com.celzero.bravedns.util.StatusTicker
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.fetchColor
import com.celzero.bravedns.util.Utilities
import com.celzero.firestack.backend.RouterStats
import inet.ipaddr.HostName
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class CustomProxyUiItem(
    val endpoint: ProxyEndpoint,
    val isActive: Boolean,
    val allApps: Boolean,
    val appCount: Int,
    val forwarderAppName: String?,
)

class CustomProxyListAdapter(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val firestackProxyId: String,
    private val onItemClick: (CustomProxyUiItem) -> Unit,
    private val onToggleActive: (CustomProxyUiItem, Boolean) -> Unit,
) : ListAdapter<CustomProxyUiItem, CustomProxyListAdapter.ProxyViewHolder>(DIFF_CALLBACK) {

    private val statusTicker = StatusTicker()
    private val activeHolders = mutableListOf<ProxyViewHolder>()
    private val flagCache = ConcurrentHashMap<String, String>()

    companion object {
        private const val POLL_INTERVAL_MS = 2_000L

        private val DIFF_CALLBACK =
            object : DiffUtil.ItemCallback<CustomProxyUiItem>() {
                override fun areItemsTheSame(
                    oldItem: CustomProxyUiItem,
                    newItem: CustomProxyUiItem,
                ): Boolean = oldItem.endpoint.id == newItem.endpoint.id

                // Compare every rendered field because ProxyEndpoint.equals() checks only id
                override fun areContentsTheSame(
                    oldItem: CustomProxyUiItem,
                    newItem: CustomProxyUiItem,
                ): Boolean {
                    val o = oldItem.endpoint
                    val n = newItem.endpoint
                    return oldItem.isActive == newItem.isActive &&
                        oldItem.allApps == newItem.allApps &&
                        oldItem.appCount == newItem.appCount &&
                        oldItem.forwarderAppName == newItem.forwarderAppName &&
                        o.proxyName == n.proxyName &&
                        o.proxyMode == n.proxyMode &&
                        o.proxyAppName == n.proxyAppName &&
                        o.proxyIP == n.proxyIP &&
                        o.proxyPort == n.proxyPort &&
                        o.userName == n.userName &&
                        o.password == n.password &&
                        o.isSelected == n.isSelected &&
                        o.modifiedDataTime == n.modifiedDataTime
                }
            }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProxyViewHolder {
        val binding =
            ListItemCustomProxyBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ProxyViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ProxyViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onViewAttachedToWindow(holder: ProxyViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder.isBoundActive()) {
            registerStatusHolder(holder)
        }
    }

    override fun onViewDetachedFromWindow(holder: ProxyViewHolder) {
        super.onViewDetachedFromWindow(holder)
        unregisterStatusHolder(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        statusTicker.cancel()
        activeHolders.clear()
    }

    fun pausePolling() {
        statusTicker.cancel()
    }

    fun resumePolling(recyclerView: RecyclerView) {
        activeHolders.clear()
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i)
            val holder = recyclerView.getChildViewHolder(child) as? ProxyViewHolder ?: continue
            if (holder.isBoundActive()) {
                registerStatusHolder(holder)
            }
        }
    }

    fun stopPolling() {
        statusTicker.cancel()
        activeHolders.clear()
    }

    private fun registerStatusHolder(holder: ProxyViewHolder) {
        if (!activeHolders.contains(holder)) {
            activeHolders.add(holder)
        }
        if (!statusTicker.isActive()) {
            statusTicker.start(lifecycleOwner.lifecycleScope, POLL_INTERVAL_MS) {
                refreshActiveStatuses()
            }
        } else {
            lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) { holder.pollStatus() }
        }
    }

    private fun unregisterStatusHolder(holder: ProxyViewHolder) {
        activeHolders.remove(holder)
        if (activeHolders.isEmpty()) {
            statusTicker.cancel()
        }
    }

    private suspend fun refreshActiveStatuses(): Boolean {
        val iterator = activeHolders.iterator()
        val live = ArrayList<ProxyViewHolder>()
        while (iterator.hasNext()) {
            val holder = iterator.next()
            val started = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (!started || holder.bindingAdapterPosition == RecyclerView.NO_POSITION) {
                iterator.remove()
                continue
            }
            live.add(holder)
        }
        if (live.isEmpty()) {
            statusTicker.cancel()
            return false
        }
        withContext(Dispatchers.IO) {
            live.forEach { it.pollStatus() }
        }
        return true
    }

    inner class ProxyViewHolder(private val b: ListItemCustomProxyBinding) :
        RecyclerView.ViewHolder(b.root) {

        @Volatile
        private var boundItem: CustomProxyUiItem? = null

        fun isBoundActive(): Boolean = boundItem?.isActive == true
        private val activeStrokePx: Int =
            TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    1.5f,
                    context.resources.displayMetrics,
                )
                .toInt()
                .coerceAtLeast(1)
        private val idleStrokePx: Int =
            TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    1f,
                    context.resources.displayMetrics,
                )
                .toInt()
                .coerceAtLeast(1)

        fun bind(item: CustomProxyUiItem) {
            boundItem = item
            val ep = item.endpoint
            val title = CustomProxyHelper.displayTitle(ep)
            val endpointLine = CustomProxyHelper.displayEndpoint(ep)

            b.proxyItemName.text = title
            if (endpointLine.isNotEmpty() && endpointLine != title) {
                b.proxyItemEndpoint.text = endpointLine
                b.proxyItemEndpoint.visibility = View.VISIBLE
            } else {
                b.proxyItemEndpoint.visibility = View.GONE
            }

            b.proxyItemSwitch.setOnCheckedChangeListener(null)
            b.proxyItemSwitch.isChecked = item.isActive
            b.proxyItemSwitch.contentDescription = title
            b.proxyItemSwitch.setOnCheckedChangeListener { _, isChecked ->
                onToggleActive(item, isChecked)
            }

            b.proxyItemCard.setOnClickListener { onItemClick(item) }

            bindMetadataBadges(item)
            bindFlag(ep)

            if (item.isActive) {
                registerStatusHolder(this)
                applyInitialActiveUi()
            } else {
                unregisterStatusHolder(this)
                applyInactiveUi()
            }
        }

        private fun bindMetadataBadges(item: CustomProxyUiItem) {
            val ep = item.endpoint
            b.proxyItemRoutingBadge.text =
                if (item.allApps) {
                    context.getString(R.string.socks5_all_apps_label)
                } else {
                    context.getString(R.string.settings_socks5_apps_btn, item.appCount.toString())
                }

            b.proxyItemAuthBadge.isVisible = CustomProxyHelper.hasCredentials(ep)

            val fwdr = item.forwarderAppName
            if (!fwdr.isNullOrBlank()) {
                b.proxyItemForwarderBadge.text =
                    context.getString(R.string.proxy_list_chip_forwarder, fwdr)
                b.proxyItemForwarderBadge.visibility = View.VISIBLE
            } else {
                b.proxyItemForwarderBadge.visibility = View.GONE
            }

            val showNoAppsWarning = item.isActive && !item.allApps && item.appCount == 0
            b.proxyItemNoAppsWarning.isVisible = showNoAppsWarning
        }

        private fun bindFlag(ep: ProxyEndpoint) {
            val host = CustomProxyHelper.extractHost(ep)
            if (host.isBlank()) {
                b.proxyItemFlag.visibility = View.GONE
                return
            }
            val cachedFlag = flagCache[host]
            if (cachedFlag != null) {
                b.proxyItemFlag.text = cachedFlag
                b.proxyItemFlag.visibility = View.VISIBLE
                return
            }
            b.proxyItemFlag.visibility = View.GONE
            lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val isIp = runCatching { HostName(host).asAddress() != null }.getOrDefault(false)
                if (!isIp) return@launch
                val ipInfo = runCatching { IpInfoDownloader.getIpInfo(host) }.getOrNull()
                val cc = ipInfo?.countryCode.orEmpty()
                if (cc.isEmpty()) return@launch
                val flag = Utilities.getFlag(cc)
                if (flag.isNotEmpty()) {
                    flagCache[host] = flag
                }
                withContext(Dispatchers.Main) {
                    if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        return@withContext
                    }
                    if (boundItem?.endpoint?.id == ep.id && flag.isNotEmpty()) {
                        b.proxyItemFlag.text = flag
                        b.proxyItemFlag.visibility = View.VISIBLE
                    }
                }
            }
        }

        private fun applyInitialActiveUi() {
            val neutral = fetchColor(context, R.attr.chipTextNeutral)
            b.proxyItemCard.strokeWidth = activeStrokePx
            b.proxyItemCard.strokeColor = neutral
            b.proxyItemStatusDot.backgroundTintList = ColorStateList.valueOf(neutral)
            b.proxyItemStatusText.text =
                if (VpnController.hasTunnel()) {
                    context.getString(R.string.status_waiting).replaceFirstChar(Char::titlecase)
                } else {
                    context.getString(R.string.settings_socks5_vpn_disabled_error)
                }
            b.proxyItemStatsRow.visibility = View.GONE
        }

        private fun applyInactiveUi() {
            val borderColor = fetchColor(context, R.attr.border)
            val mutedDot = fetchColor(context, R.attr.primaryLightColorText)
            b.proxyItemCard.strokeWidth = idleStrokePx
            b.proxyItemCard.strokeColor = borderColor
            b.proxyItemStatusDot.backgroundTintList = ColorStateList.valueOf(mutedDot)
            b.proxyItemStatusText.text =
                context.getString(R.string.lbl_disabled).replaceFirstChar(Char::titlecase)
            b.proxyItemStatsRow.visibility = View.GONE
        }

        suspend fun pollStatus() {
            val item = boundItem ?: return
            if (!item.isActive) return
            if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return

            if (!VpnController.hasTunnel()) {
                withContext(Dispatchers.Main) {
                    if (boundItem?.endpoint?.id != item.endpoint.id) return@withContext
                    val neutral = fetchColor(context, R.attr.chipTextNeutral)
                    b.proxyItemCard.strokeWidth = activeStrokePx
                    b.proxyItemCard.strokeColor = neutral
                    b.proxyItemStatusDot.backgroundTintList = ColorStateList.valueOf(neutral)
                    b.proxyItemStatusText.text =
                        context.getString(R.string.settings_socks5_vpn_disabled_error)
                    b.proxyItemStatsRow.visibility = View.GONE
                }
                return
            }

            try {
                val statusPair = VpnController.getProxyStatusById(firestackProxyId)
                val stats = VpnController.getProxyStats(firestackProxyId)
                val ps = UIUtils.ProxyStatus.entries.find { it.id == statusPair.first }
                val statusText = formatStatusText(ps, stats, statusPair.second)
                val statusAttr = getStrokeColorAttr(ps, stats)
                val uptimeText = formatUptimeText(stats)
                val rxTxText = formatRxTx(stats)

                withContext(Dispatchers.Main) {
                    if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        return@withContext
                    }
                    if (boundItem?.endpoint?.id != item.endpoint.id) return@withContext

                    val color = fetchColor(context, statusAttr)
                    b.proxyItemCard.strokeWidth = activeStrokePx
                    b.proxyItemCard.strokeColor = color
                    b.proxyItemStatusDot.backgroundTintList = ColorStateList.valueOf(color)
                    b.proxyItemStatusText.text = statusText

                    if (uptimeText.isNotEmpty() || rxTxText.isNotEmpty()) {
                        b.proxyItemStatsRow.visibility = View.VISIBLE
                        b.proxyItemUptime.text = uptimeText
                        b.proxyItemRxTx.text = rxTxText
                    } else {
                        b.proxyItemStatsRow.visibility = View.GONE
                    }
                }
            } catch (e: Exception) {
                Logger.w(LOG_TAG_PROXY, "proxy status poll err ($firestackProxyId): ${e.message}")
            }
        }

        private fun formatStatusText(
            status: UIUtils.ProxyStatus?,
            stats: RouterStats?,
            errMsg: String?,
        ): String {
            if (status == null) {
                val txt =
                    if (!errMsg.isNullOrEmpty()) {
                        context.getString(R.string.status_waiting) + " ($errMsg)"
                    } else {
                        context.getString(R.string.status_waiting)
                    }
                return txt.replaceFirstChar(Char::titlecase)
            }
            val baseText =
                context
                    .getString(UIUtils.getProxyStatusStringRes(status.id))
                    .replaceFirstChar(Char::titlecase)
            val since = stats?.since ?: 0L
            val upMs = System.currentTimeMillis() - since
            if (since <= 0L || upMs < 0L) return baseText
            val uptime = DateUtils.formatElapsedTime(upMs / DateUtils.SECOND_IN_MILLIS)
            return context.getString(R.string.socks5_uptime, baseText, uptime)
        }

        private fun getStrokeColorAttr(
            status: UIUtils.ProxyStatus?,
            stats: RouterStats?,
        ): Int {
            val now = System.currentTimeMillis()
            val lastOk = stats?.lastOK ?: 0L
            val since = stats?.since ?: 0L
            val isFailing = now - since > WG_UPTIME_THRESHOLD && lastOk == 0L
            return when (status) {
                UIUtils.ProxyStatus.TOK -> if (isFailing) R.attr.chipTextNeutral else R.attr.accentGood
                UIUtils.ProxyStatus.TUP,
                UIUtils.ProxyStatus.TZZ,
                UIUtils.ProxyStatus.TPU,
                null -> R.attr.chipTextNeutral
                else -> R.attr.accentBad
            }
        }

        private fun formatUptimeText(stats: RouterStats?): String {
            val since = stats?.since ?: 0L
            if (since <= 0L) return ""
            val rel =
                DateUtils.getRelativeTimeSpanString(
                        since,
                        System.currentTimeMillis(),
                        DateUtils.MINUTE_IN_MILLIS,
                        DateUtils.FORMAT_ABBREV_RELATIVE,
                    )
                    .toString()
            return context.getString(
                R.string.two_argument_space,
                context.getString(R.string.lbl_active),
                context.getString(R.string.logs_card_duration, rel),
            )
        }

        private fun formatRxTx(stats: RouterStats?): String {
            if (stats == null) return ""
            val rx =
                context.getString(
                    R.string.symbol_download,
                    Utilities.humanReadableByteCount(stats.rx, true),
                )
            val tx =
                context.getString(
                    R.string.symbol_upload,
                    Utilities.humanReadableByteCount(stats.tx, true),
                )
            return context.getString(R.string.two_argument_space, tx, rx)
        }
    }
}
