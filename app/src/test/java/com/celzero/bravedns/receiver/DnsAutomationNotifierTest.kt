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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DnsAutomationNotifierTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val nm =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun failure() = DnsCommands.Failure("rdns #2", DnsCommandError.VPN_OFF)

    @Test
    fun `successful command clears a previous failure notification`() {
        nm.notify(DnsAutomationNotifier.NOTIF_TAG, DnsAutomationNotifier.NOTIF_ID, Notification())
        assertNotNull(
            shadowOf(nm).getNotification(DnsAutomationNotifier.NOTIF_TAG, DnsAutomationNotifier.NOTIF_ID)
        )

        DnsAutomationNotifier.onCommandResult(
            context,
            VpnControlReceiver.ACTION_DNS_SET,
            failures = emptyList()
        )

        assertNull(
            "failure notification must be cleared on success",
            shadowOf(nm).getNotification(DnsAutomationNotifier.NOTIF_TAG, DnsAutomationNotifier.NOTIF_ID)
        )
    }

    @Test
    fun `blocked channel never posts`() {
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "dns automation", NotificationManager.IMPORTANCE_NONE)
        )

        DnsAutomationNotifier.onCommandResult(
            context,
            VpnControlReceiver.ACTION_DNS_SET,
            failures = listOf(failure())
        )

        assertEquals(
            "no notification may be posted while the channel is blocked",
            0,
            shadowOf(nm).size()
        )
    }

    @Test
    fun `disabled notifications never post`() {
        shadowOf(nm).setNotificationsEnabled(false)

        DnsAutomationNotifier.onCommandResult(
            context,
            VpnControlReceiver.ACTION_DNS_SETTINGS,
            failures = listOf(failure())
        )

        assertEquals(
            "no notification may be posted while notifications are disabled",
            0,
            shadowOf(nm).size()
        )
    }

    @Test
    fun `failure notification identity is a single fixed tag and id`() {
        assertEquals("dns_automation", DnsAutomationNotifier.NOTIF_TAG)
        assertEquals(4243, DnsAutomationNotifier.NOTIF_ID)
    }

    companion object {
        private const val CHANNEL_ID = "dns_automation_alerts"
    }
}
