/*
Copyright 2020 RethinkDNS and its authors

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
*/

package com.celzero.bravedns.adapter

import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.R
import com.celzero.bravedns.util.SelectionIndicator
import com.celzero.bravedns.util.StatusTicker
import com.celzero.bravedns.customdownloader.IpInfoDownloader
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.DnsCryptEndpoint
import com.celzero.bravedns.databinding.DnsCryptEndpointListItemBinding
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.UIUtils.clipboardCopy
import com.celzero.bravedns.util.Utilities
import com.celzero.firestack.backend.Backend
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DnsCryptEndpointAdapter(private val context: Context, private val appConfig: AppConfig) :
    PagingDataAdapter<DnsCryptEndpoint, DnsCryptEndpointAdapter.DnsCryptEndpointViewHolder>(
        DIFF_CALLBACK
    ) {
    var lifecycleOwner: LifecycleOwner? = null

    // RecyclerView callbacks run on the main thread, so no synchronization is needed.
    private val activeHolders = mutableSetOf<DnsCryptEndpointViewHolder>()

    private val statusHolders = mutableListOf<DnsCryptEndpointViewHolder>()
    private val statusTicker = StatusTicker()

    companion object {
        private const val ONE_SEC = 1000L
        private val DIFF_CALLBACK =
            object : DiffUtil.ItemCallback<DnsCryptEndpoint>() {

                override fun areItemsTheSame(
                    oldConnection: DnsCryptEndpoint,
                    newConnection: DnsCryptEndpoint
                ): Boolean {
                    return (oldConnection.id == newConnection.id &&
                        oldConnection.isSelected == newConnection.isSelected)
                }

                override fun areContentsTheSame(
                    oldConnection: DnsCryptEndpoint,
                    newConnection: DnsCryptEndpoint
                ): Boolean {
                    return (oldConnection.id == newConnection.id &&
                        oldConnection.isSelected != newConnection.isSelected)
                }
            }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DnsCryptEndpointViewHolder {
        val itemBinding =
            DnsCryptEndpointListItemBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
        lifecycleOwner = parent.findViewTreeLifecycleOwner()
        return DnsCryptEndpointViewHolder(itemBinding).also { activeHolders.add(it) }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        statusTicker.cancel()
        statusHolders.clear()
        activeHolders.clear()
        lifecycleOwner = null
    }

    private fun registerForStatusUpdates(holder: DnsCryptEndpointViewHolder) {
        if (statusHolders.contains(holder)) return
        statusHolders.add(holder)
        if (!ensureStatusTicker()) refreshSelectedStatuses()
    }

    private fun ensureStatusTicker(): Boolean {
        val owner = lifecycleOwner ?: return false
        return statusTicker.start(owner.lifecycleScope, ONE_SEC) { refreshSelectedStatuses() }
    }

    private fun refreshSelectedStatuses(): Boolean {
        val iterator = statusHolders.iterator()
        val active = ArrayList<DnsCryptEndpointViewHolder>()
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
            val state = VpnController.getDnsStatus(Backend.Preferred)
            val status = UIUtils.getDnsStatusStringRes(state)
            uiCtx {
                active.forEach { it.showStatus(status) }
            }
        }
        return true
    }

    private fun io(f: suspend () -> Unit) {
        lifecycleOwner?.lifecycleScope?.launch(Dispatchers.IO) { f() }
    }

    private suspend fun uiCtx(f: suspend () -> Unit) {
        val owner = lifecycleOwner ?: return

        withContext(Dispatchers.Main.immediate) {
            if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                return@withContext
            }

            f()
        }
    }

    override fun onBindViewHolder(holder: DnsCryptEndpointViewHolder, position: Int) {
        if (lifecycleOwner == null) {
            lifecycleOwner = holder.itemView.findViewTreeLifecycleOwner()
        }
        val dnsCryptEndpoint: DnsCryptEndpoint = getItem(position) ?: return
        holder.update(dnsCryptEndpoint)
    }

    inner class DnsCryptEndpointViewHolder(private val b: DnsCryptEndpointListItemBinding) :
        RecyclerView.ViewHolder(b.root) {
        private val selectionIndicator =
            SelectionIndicator(
                b.dnsCryptEndpointListSelectionOrbital,
                b.dnsCryptEndpointListSelectionPill
            )

        fun update(endpoint: DnsCryptEndpoint) {
            displayDetails(endpoint)
            setupClickListeners(endpoint)
        }

        fun showStatus(statusRes: Int) {
            b.dnsCryptEndpointListUrlExplanation.text =
                context.getString(statusRes).replaceFirstChar(Char::titlecase)
            b.dnsCryptEndpointListUrlExplanation.visibility = View.VISIBLE
        }

        private fun setupClickListeners(endpoint: DnsCryptEndpoint) {
            b.root.setOnClickListener { updateDnsCryptDetails(endpoint) }

            b.dnsCryptEndpointListInfoImage.setOnClickListener {
                showExplanationOnImageClick(endpoint)
            }
        }

        private fun displayDetails(endpoint: DnsCryptEndpoint) {
            b.dnsCryptEndpointListUrlName.text = endpoint.dnsCryptName
            b.dnsCryptEndpointListIdText.text =
                context.getString(R.string.single_argument_parenthesis, endpoint.id.toString())
            b.dnsCryptEndpointListIdText.visibility = View.VISIBLE
            b.root.contentDescription =
                context.getString(
                    if (endpoint.isSelected) R.string.dns_list_item_selected_cd
                    else R.string.dns_list_item_select_cd,
                    endpoint.dnsCryptName
                )
            selectionIndicator.update(endpoint.isSelected)


            if (endpoint.isSelected && VpnController.hasTunnel() && !appConfig.isSmartDnsEnabled()) {
                registerForStatusUpdates(this)
            } else if (endpoint.isSelected) {
                statusHolders.remove(this)
                b.dnsCryptEndpointListUrlExplanation.text =
                    context.getString(R.string.rt_filter_parent_selected)
                b.dnsCryptEndpointListUrlExplanation.visibility = View.VISIBLE
            } else {
                statusHolders.remove(this)
                b.dnsCryptEndpointListUrlExplanation.text = ""
                b.dnsCryptEndpointListUrlExplanation.visibility = View.GONE
            }

            if (endpoint.isDeletable()) {
                b.dnsCryptEndpointListInfoImage.setImageDrawable(
                    ContextCompat.getDrawable(context, R.drawable.ic_fab_uninstall)
                )
            } else {
                b.dnsCryptEndpointListInfoImage.setImageDrawable(
                    ContextCompat.getDrawable(context, R.drawable.ic_info)
                )
            }

            io { updateFlag(endpoint) }
        }

        private fun showExplanationOnImageClick(dnsCryptEndpoint: DnsCryptEndpoint) {
            if (dnsCryptEndpoint.isDeletable()) showDeleteDialog(dnsCryptEndpoint.id)
            else {
                showDialogExplanation(
                    dnsCryptEndpoint.id,
                    dnsCryptEndpoint.dnsCryptName,
                    dnsCryptEndpoint.dnsCryptURL,
                    dnsCryptEndpoint.dnsCryptExplanation
                )
            }
        }

        private fun showDeleteDialog(id: Int) {
            val builder = MaterialAlertDialogBuilder(context, R.style.App_Dialog_NoDim)
            builder.setTitle(R.string.dns_crypt_custom_url_remove_dialog_title)
            builder.setMessage(R.string.dns_crypt_url_remove_dialog_message)
            builder.setCancelable(true)
            builder.setPositiveButton(context.getString(R.string.lbl_delete)) { _, _ ->
                deleteEndpoint(id)
            }

            builder.setNegativeButton(context.getString(R.string.lbl_cancel)) { _, _ -> }
            val alertDialog: AlertDialog = builder.create()
            alertDialog.setCancelable(true)
            alertDialog.show()
        }

        private fun showDialogExplanation(id: Int, title: String, url: String, message: String?) {
            val builder = MaterialAlertDialogBuilder(context, R.style.App_Dialog_NoDim)
            builder.setTitle(title)
            val msg = buildString {
                append(url)
                val desc = cryptDesc(message)
                if (desc.isNotEmpty()) append("\n\n").append(desc)
                append("\n\n").append(context.getString(R.string.dns_automation_endpoint_info, "dnscrypt", id))
            }
            builder.setMessage(msg)
            builder.setCancelable(true)
            builder.setPositiveButton(context.getString(R.string.dns_info_positive)) {
                dialogInterface,
                _ ->
                dialogInterface.dismiss()
            }

            builder.setNeutralButton(context.getString(R.string.dns_info_neutral)) {
                _: DialogInterface,
                _: Int ->
                val copied = clipboardCopy(context, url, context.getString(R.string.copy_clipboard_label))
                Utilities.showToastUiCentered(
                    context,
                    context.getString(if (copied) R.string.info_dialog_url_copy_toast_msg else R.string.copy_failed_toast),
                    Toast.LENGTH_SHORT
                )
            }
            val alertDialog: AlertDialog = builder.create()
            alertDialog.setCancelable(true)
            alertDialog.show()
        }

        private fun cryptDesc(message: String?): String {
            if (message.isNullOrEmpty()) return ""

            return try {
                // fixme: find a better way to handle this
                if (message.contains("R.string.")) {
                    val m = message.substringAfter("R.string.")
                    val resId: Int =
                        context.resources.getIdentifier(m, "string", context.packageName)
                    context.getString(resId)
                } else {
                    message
                }
            } catch (_: Exception) {
                ""
            }
        }

        private fun updateDnsCryptDetails(endpoint: DnsCryptEndpoint) {
            io {
                endpoint.isSelected = true
                appConfig.handleDnscryptChanges(endpoint)
            }
        }

        private fun deleteEndpoint(id: Int) {
            io {
                appConfig.deleteDnscryptEndpoint(id)
                uiCtx {
                    Utilities.showToastUiCentered(
                        context,
                        context.getString(R.string.dns_crypt_url_remove_success),
                        Toast.LENGTH_SHORT
                    )
                }
            }
        }

        private suspend fun updateFlag(endpoint: DnsCryptEndpoint) {
            var ip: String? = null

            if (endpoint.isSelected) {
                val ips = VpnController.getDnsIps(Backend.Preferred)
                ip = ips?.split(",")?.firstOrNull()?.trim()?.let { stripPort(it) }
            }

            if (ip.isNullOrBlank()) {
                ip = Utilities.getIpForUrl(context, endpoint.dnsCryptURL)
            }

            if (ip.isNullOrBlank()) {
                uiCtx { b.dnsCryptEndpointListUrlFlagText.visibility = View.GONE }
                return
            }

            val ipInfo = IpInfoDownloader.getIpInfo(ip)
            uiCtx {
                if (ipInfo != null && ipInfo.countryCode.isNotEmpty()) {
                    b.dnsCryptEndpointListUrlFlagText.text = Utilities.getFlag(ipInfo.countryCode)
                    b.dnsCryptEndpointListUrlFlagText.visibility = View.VISIBLE
                } else {
                    b.dnsCryptEndpointListUrlFlagText.visibility = View.GONE
                }
            }
        }

        private fun stripPort(addr: String): String {
            return IpRulesManager.splitHostPort(addr).first
        }

        private suspend fun uiCtx(f: suspend () -> Unit) {
            val owner = lifecycleOwner ?: return

            withContext(Dispatchers.Main.immediate) {
                if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    return@withContext
                }

                f()
            }
        }
    }
}
