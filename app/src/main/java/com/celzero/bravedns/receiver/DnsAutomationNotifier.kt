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

package com.celzero.bravedns.receiver

import android.content.Context
import com.celzero.bravedns.R
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN

/**
 * Surfaces DNS automation commands that could not be carried out (see [DnsCommands])
 * as a single, always-replaced notification on its own channel.
 */
object DnsAutomationNotifier {

    private const val TAG = "DnsAutoNotif"
    private const val CHANNEL_ID = "dns_automation_alerts"

    internal const val NOTIF_TAG = "dns_automation"
    internal const val NOTIF_ID = 4243

    fun onCommandResult(
        context: Context,
        action: String?,
        failures: List<DnsCommands.Failure>
    ) {
        if (failures.isEmpty()) {
            clear(context)
            return
        }

        AutomationNotificationHelper.postFailureAlert(
            context = context,
            logTag = TAG,
            channelId = CHANNEL_ID,
            channelNameRes = R.string.tasker_dns_automation_title,
            channelDescRes = R.string.notif_channel_desc_dns_automation,
            notifTag = NOTIF_TAG,
            notifId = NOTIF_ID,
        ) {
            if (!isSupportedAction(action)) {
                Logger.w(LOG_TAG_VPN, "$TAG: unknown dns action: $action, skipping alert")
                return@postFailureAlert null
            }

            val summary = context.resources.getQuantityString(
                R.plurals.dns_automation_notif_summary,
                failures.size,
                failures.size
            )
            val lines = failures.take(AutomationNotificationHelper.MAX_SHOWN_FAILURES).map { f ->
                context.getString(
                    R.string.two_argument_colon,
                    f.target,
                    context.getString(f.error.msgRes)
                )
            }
            AutomationNotificationHelper.AlertContent(
                titleRes = R.string.tasker_dns_automation_title,
                summary = summary,
                formattedFailureLines = lines,
                totalFailureCount = failures.size,
                logDescription = "posted dns automation failure alert, action: $action, failures: $failures"
            )
        }
    }

    fun clear(context: Context) {
        AutomationNotificationHelper.clear(context, NOTIF_TAG, NOTIF_ID)
    }

    private fun isSupportedAction(action: String?): Boolean =
        action == VpnControlReceiver.ACTION_DNS_SET ||
            action == VpnControlReceiver.ACTION_DNS_SETTINGS
}
