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

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.celzero.bravedns.R
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastO
import com.celzero.bravedns.util.notifySafely

/**
 * Surfaces DNS automation commands that could not be carried out (see [DnsCommands])
 * as a single, always-replaced notification on its own channel.
 */
object DnsAutomationNotifier {

    private const val TAG = "DnsAutoNotif"
    private const val CHANNEL_ID = "dns_automation_alerts"

    internal const val NOTIF_TAG = "dns_automation"
    internal const val NOTIF_ID = 4243
    private const val MAX_SHOWN_FAILURES = 4

    fun onCommandResult(
        context: Context,
        action: String?,
        failures: List<DnsCommands.Failure>
    ) {
        if (failures.isEmpty()) {
            clear(context)
            return
        }

        val nm = notificationManager(context) ?: run {
            Logger.w(LOG_TAG_VPN, "$TAG: no notification service, skipping failure alert")
            return
        }
        if (!canPost(context, nm)) {
            Logger.i(
                LOG_TAG_VPN,
                "$TAG: notifications or the $CHANNEL_ID channel are blocked, skipping failure alert"
            )
            return
        }

        if (!isSupportedAction(action)) {
            Logger.w(LOG_TAG_VPN, "$TAG: unknown dns action: $action, skipping alert")
            return
        }

        val summary = context.resources.getQuantityString(
            R.plurals.dns_automation_notif_summary,
            failures.size,
            failures.size
        )

        val contentIntent = launchAppIntent(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(context.getString(R.string.tasker_dns_automation_title))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(buildDetails(context, summary, failures)))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
        if (contentIntent != null) {
            builder.setContentIntent(contentIntent)
        }

        nm.notifySafely(NOTIF_TAG, NOTIF_ID, builder.build())
        Logger.i(
            LOG_TAG_VPN,
            "$TAG: posted dns automation failure alert, action: $action, failures: $failures"
        )
    }

    fun clear(context: Context) {
        val nm = notificationManager(context) ?: return
        nm.cancel(NOTIF_TAG, NOTIF_ID)
    }

    private fun canPost(context: Context, nm: NotificationManager): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (!isAtleastO()) return true

        var channel = nm.getNotificationChannel(CHANNEL_ID)
        if (channel == null) {
            val name: CharSequence = context.getString(R.string.tasker_dns_automation_title)
            val description: String = context.getString(R.string.notif_channel_desc_dns_automation)
            val created = NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_DEFAULT)
            created.description = description
            nm.createNotificationChannel(created)
            channel = nm.getNotificationChannel(CHANNEL_ID)
        }
        return channel?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun notificationManager(context: Context): NotificationManager? {
        return context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    }

    private fun isSupportedAction(action: String?): Boolean =
        action == VpnControlReceiver.ACTION_DNS_SET ||
            action == VpnControlReceiver.ACTION_DNS_SETTINGS

    private fun buildDetails(
        context: Context,
        summary: String,
        failures: List<DnsCommands.Failure>
    ): String {
        val sb = StringBuilder(summary)
        val shown = failures.take(MAX_SHOWN_FAILURES)
        shown.forEach { f ->
            sb.append("\n")
            sb.append(
                context.getString(
                    R.string.two_argument_colon,
                    f.target,
                    context.getString(f.error.msgRes)
                )
            )
        }
        val remaining = failures.size - shown.size
        if (remaining > 0) {
            sb.append("\n")
            sb.append(context.getString(R.string.wg_automation_notif_more, remaining))
        }
        return sb.toString()
    }

    private fun launchAppIntent(context: Context): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        return Utilities.getActivityPendingIntent(
            context,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            mutable = false
        )
    }
}
