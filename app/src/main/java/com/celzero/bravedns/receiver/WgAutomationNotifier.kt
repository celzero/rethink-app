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

package com.celzero.bravedns.receiver

import android.content.Context
import com.celzero.bravedns.R
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN

/**
 * Surfaces wireguard automation commands that could not be carried out (see
 * [WgCommands]) as a single, always-replaced notification on its own channel.
 *
 * Design constraints:
 *  - At most one notification is ever visible for this module: every post uses
 *    the same [NOTIF_TAG] + [NOTIF_ID], so a new failure summary replaces the
 *    previous one instead of piling up.
 *  - A fully successful command clears the notification, so a stale error never
 *    outlives the problem it described.
 *  - Tapping the notification opens the app and dismisses it (autoCancel).
 *  - If notifications (or this channel) are blocked by the user, the post is
 *    silently skipped and only logged - never crashes, never retries.
 */
object WgAutomationNotifier {

    private const val TAG = "WgAutoNotif"
    private const val CHANNEL_ID = "wg_automation_alerts"

    // single fixed identity: NotificationManager replaces (and never stacks)
    // notifications posted with the same (tag, id) key
    internal const val NOTIF_TAG = "wg_automation"
    internal const val NOTIF_ID = 4242

    /**
     * Posts (or clears) the automation-failure notification for one received
     * broadcast. [action] is the raw intent action; [total] the number of ids in
     * the broadcast; [failures] the per-config failures reported by [WgCommands].
     */
    fun onCommandResult(context: Context, action: String?, total: Int, failures: List<WgCommands.Failure>) {
        if (failures.isEmpty()) {
            // everything went through; drop any stale failure notification
            clear(context)
            return
        }

        AutomationNotificationHelper.postFailureAlert(
            context = context,
            logTag = TAG,
            channelId = CHANNEL_ID,
            channelNameRes = R.string.notif_channel_wg_automation,
            channelDescRes = R.string.notif_channel_desc_wg_automation,
            notifTag = NOTIF_TAG,
            notifId = NOTIF_ID,
        ) {
            val actionLabel = actionLabel(context, action) ?: run {
                // unknown action - nothing to report
                Logger.w(LOG_TAG_VPN, "$TAG: unknown wg action: $action, skipping alert")
                return@postFailureAlert null
            }

            // plural selection keys on the total: "1 of 3 configs" is plural
            val summary = context.resources.getQuantityString(
                R.plurals.wg_automation_notif_summary, total, actionLabel, failures.size, total
            )
            val lines = failures.take(AutomationNotificationHelper.MAX_SHOWN_FAILURES).map { f ->
                context.getString(
                    R.string.wg_automation_notif_item, f.id, context.getString(f.error.msgRes)
                )
            }
            AutomationNotificationHelper.AlertContent(
                titleRes = R.string.wg_automation_notif_title,
                summary = summary,
                formattedFailureLines = lines,
                totalFailureCount = failures.size,
                logDescription = "posted wg automation failure alert, action: $action, failures: $failures"
            )
        }
    }

    /** Removes the failure notification, e.g. when a later command succeeds. */
    fun clear(context: Context) {
        AutomationNotificationHelper.clear(context, NOTIF_TAG, NOTIF_ID)
    }

    private fun actionLabel(context: Context, action: String?): String? {
        return when (action) {
            VpnControlReceiver.ACTION_WG_START -> context.getString(R.string.wg_automation_action_start)
            VpnControlReceiver.ACTION_WG_STOP -> context.getString(R.string.wg_automation_action_stop)
            VpnControlReceiver.ACTION_WG_PAUSE -> context.getString(R.string.wg_automation_action_pause)
            VpnControlReceiver.ACTION_WG_RESUME -> context.getString(R.string.wg_automation_action_resume)
            else -> null
        }
    }
}
