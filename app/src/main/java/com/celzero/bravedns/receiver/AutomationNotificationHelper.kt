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
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.celzero.bravedns.R
import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_VPN
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.util.Utilities.isAtleastO
import com.celzero.bravedns.util.notifySafely

internal object AutomationNotificationHelper {

    const val MAX_SHOWN_FAILURES = 4

    data class AlertContent(
        @StringRes val titleRes: Int,
        val summary: String,
        val formattedFailureLines: List<String>,
        val totalFailureCount: Int,
        val logDescription: String
    )

    fun clear(context: Context, notifTag: String, notifId: Int) {
        val nm = notificationManager(context) ?: return
        nm.cancel(notifTag, notifId)
    }

    fun postFailureAlert(
        context: Context,
        logTag: String,
        channelId: String,
        @StringRes channelNameRes: Int,
        @StringRes channelDescRes: Int,
        notifTag: String,
        notifId: Int,
        buildContent: () -> AlertContent?
    ) {
        val nm = notificationManager(context) ?: run {
            Logger.w(LOG_TAG_VPN, "$logTag: no notification service, skipping failure alert")
            return
        }
        if (!canPost(context, nm, channelId, channelNameRes, channelDescRes)) {
            Logger.i(
                LOG_TAG_VPN,
                "$logTag: notifications or the $channelId channel are blocked, skipping failure alert"
            )
            return
        }

        val content = buildContent() ?: return
        val details =
            buildDetails(
                context,
                content.summary,
                content.formattedFailureLines,
                content.totalFailureCount
            )
        val contentIntent = launchAppIntent(context)
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification_icon)
            .setContentTitle(context.getString(content.titleRes))
            .setContentText(content.summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(details))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
        if (contentIntent != null) {
            builder.setContentIntent(contentIntent)
        }

        nm.notifySafely(notifTag, notifId, builder.build())
        Logger.i(LOG_TAG_VPN, "$logTag: ${content.logDescription}")
    }

    private fun canPost(
        context: Context,
        nm: NotificationManager,
        channelId: String,
        @StringRes channelNameRes: Int,
        @StringRes channelDescRes: Int
    ): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (!isAtleastO()) return true

        var channel = nm.getNotificationChannel(channelId)
        if (channel == null) {
            val name: CharSequence = context.getString(channelNameRes)
            val description: String = context.getString(channelDescRes)
            val created = NotificationChannel(channelId, name, NotificationManager.IMPORTANCE_DEFAULT)
            created.description = description
            nm.createNotificationChannel(created)
            channel = nm.getNotificationChannel(channelId)
        }
        return channel?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun notificationManager(context: Context): NotificationManager? {
        return context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    }

    private fun buildDetails(
        context: Context,
        summary: String,
        formattedFailureLines: List<String>,
        totalFailureCount: Int
    ): String {
        val sb = StringBuilder(summary)
        val shown = formattedFailureLines.take(MAX_SHOWN_FAILURES)
        shown.forEach { line ->
            sb.append("\n").append(line)
        }
        val remaining = totalFailureCount - shown.size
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

