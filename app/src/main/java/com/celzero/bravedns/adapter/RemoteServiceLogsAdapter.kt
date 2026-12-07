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
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.celzero.bravedns.R
import com.celzero.bravedns.RethinkDnsApplication.Companion.DEBUG
import com.celzero.bravedns.database.RemoteServiceLog
import com.celzero.bravedns.database.RemoteServiceLogFormatter
import com.celzero.bravedns.databinding.ListItemRemoteServiceLogBinding
import com.celzero.bravedns.util.Constants.Companion.TIME_FORMAT_1
import com.celzero.bravedns.util.Constants.Companion.TIME_FORMAT_5
import com.celzero.bravedns.util.UIUtils
import com.celzero.bravedns.util.Utilities

class RemoteServiceLogsAdapter(
    private val context: Context,
    private val onItemClick: (RemoteServiceLog) -> Unit,
) : PagingDataAdapter<RemoteServiceLog, RemoteServiceLogsAdapter.RemoteServiceLogViewHolder>(
    DIFF_CALLBACK,
) {

    companion object {
        private val DIFF_CALLBACK =
            object : DiffUtil.ItemCallback<RemoteServiceLog>() {
                override fun areItemsTheSame(
                    oldItem: RemoteServiceLog,
                    newItem: RemoteServiceLog,
                ): Boolean = oldItem.id == newItem.id

                override fun areContentsTheSame(
                    oldItem: RemoteServiceLog,
                    newItem: RemoteServiceLog,
                ): Boolean = oldItem == newItem
            }
    }

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int,
    ): RemoteServiceLogViewHolder {
        val binding = ListItemRemoteServiceLogBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return RemoteServiceLogViewHolder(binding)
    }

    override fun onBindViewHolder(holder: RemoteServiceLogViewHolder, position: Int) {
        val item = getItem(position)
        if (item == null) {
            holder.clear()
            return
        }
        holder.bind(item)
    }

    inner class RemoteServiceLogViewHolder(private val b: ListItemRemoteServiceLogBinding) :
        RecyclerView.ViewHolder(b.root) {

        fun clear() {
            b.rmtLogServiceBadge.text = ""
            b.rmtLogProtocol.text = ""
            b.rmtLogProxy.text = ""
            b.rmtLogTime.text = ""
            b.rmtLogTarget.text = ""
            b.rmtLogClient.text = ""
            b.rmtLogStateText.text = ""
            b.rmtLogSummary.text = ""
            b.rmtLogMessage.visibility = View.GONE
        }

        fun bind(log: RemoteServiceLog) {
            b.rmtLogServiceBadge.text = RemoteServiceLogFormatter.serviceLabel(context, log)
            b.rmtLogProtocol.text = RemoteServiceLogFormatter.protocolLabel(log)
            b.rmtLogProxy.text = log.proxyId
            b.rmtLogProxy.visibility = if (log.proxyId.isNotEmpty()) View.VISIBLE else View.GONE

            val timeFormat = if (DEBUG) TIME_FORMAT_5 else TIME_FORMAT_1
            b.rmtLogTime.text = Utilities.convertLongToTime(log.timeStamp, timeFormat)

            val target = RemoteServiceLogFormatter.endpoint(log.targetHost, log.targetPort)
            b.rmtLogTarget.text = target.ifEmpty {
                context.getString(R.string.rpn_remote_service_logs_unknown_target)
            }

            val client = RemoteServiceLogFormatter.endpoint(log.clientIp, log.clientPort).ifEmpty {
                context.getString(R.string.rpn_remote_service_logs_unknown_client)
            }
            b.rmtLogClient.text = context.getString(R.string.rpn_remote_service_logs_client_fmt, client)

            val isActive = !log.isCompleted
            val statusColor = when {
                log.isBlocked -> UIUtils.fetchColor(context, R.attr.accentBad)
                isActive -> UIUtils.fetchColor(context, R.attr.accentGood)
                else -> UIUtils.fetchColor(context, R.attr.primaryLightColorText)
            }
            b.rmtLogStatusBar.setBackgroundColor(statusColor)
            b.rmtLogStateText.setTextColor(statusColor)
            b.rmtLogStateText.text = RemoteServiceLogFormatter.statusLabel(context, log)
            b.rmtLogStateDot.setBackgroundResource(
                when {
                    log.isBlocked -> R.drawable.dot_red
                    isActive -> R.drawable.dot_green
                    else -> R.drawable.dot_yellow
                },
            )

            val summary = RemoteServiceLogFormatter.summary(context, log)
            b.rmtLogSummary.text = summary
            b.rmtLogSummary.visibility = if (summary.isNotEmpty()) View.VISIBLE else View.GONE

            if (log.message.isNotEmpty()) {
                b.rmtLogMessage.text = log.message
                b.rmtLogMessage.visibility = View.VISIBLE
            } else {
                b.rmtLogMessage.visibility = View.GONE
            }

            b.rmtLogParent.setOnClickListener { onItemClick(log) }
        }
    }
}
