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
package com.celzero.bravedns.util

import android.content.Context
import com.celzero.bravedns.database.SubscriptionStateHistory
import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.iab.InAppBillingHandler
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class SupportDiagnosticsTest {

    @Test
    fun redactDidReturnsFirstFourCharactersAndMasksTheRest() {
        assertEquals("did-***", SupportDiagnostics.redactDid("did-1234567890"))
    }

    @Test
    fun redactDidDoesNotExposeSentinelOrBlankValues() {
        assertEquals("N/A", SupportDiagnostics.redactDid(SubscriptionStatus.DEVICE_ID_INDICATOR))
        assertEquals("N/A", SupportDiagnostics.redactDid(""))
    }

    @Test
    fun purchaseTypeTagsDistinguishSubscriptionsAndOneTimePurchases() {
        val subscription = SubscriptionStatus().apply {
            productId = InAppBillingHandler.STD_PRODUCT_ID
        }
        val oneTime = SubscriptionStatus().apply {
            productId = InAppBillingHandler.ONE_TIME_PRODUCT_ID
        }

        assertEquals("1", SupportDiagnostics.purchaseTypeTag(subscription))
        assertEquals("2", SupportDiagnostics.purchaseTypeTag(oneTime))
        assertNull(SupportDiagnostics.purchaseTypeTag(null))
    }

    @Test
    fun subjectOmitsPurchaseTagWhenThereIsNoCurrentPurchase() {
        assertEquals(
            "RPN Support Request: [Payment]",
            SupportDiagnostics.buildSubject("Payment"),
        )
    }

    @Test
    fun subjectUsesInternalNumericPurchaseTag() {
        val subscription = SubscriptionStatus().apply {
            productId = InAppBillingHandler.STD_PRODUCT_ID
        }

        assertEquals(
            "RPN Support Request: [1] [Payment]",
            SupportDiagnostics.buildSubject("Payment", subscription),
        )
    }

    @Test
    fun accountInfoIncludesCidAndOrderIdWithoutDeviceId() {
        val status = SubscriptionStatus().apply {
            accountId = "account-cid"
            orderId = "GPA.1234-5678"
        }

        val body = SupportDiagnostics.formatAccountInfo(status)

        assertTrue(body.contains("Account (CID): account-cid"))
        assertTrue(body.contains("Order ID     : GPA.1234-5678"))
        assertFalse(body.contains("Device ID"))
    }

    @Test
    fun formatTsAlwaysFormatsInUtcRegardlessOfDefaultTimezone() {
        // 2026-04-12 12:34:56 UTC
        val epochMs = 1_775_997_296_000L
        val originalTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
            assertEquals("2026-04-12 12:34:56 UTC", SupportDiagnostics.formatTs(epochMs))

            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertEquals("2026-04-12 12:34:56 UTC", SupportDiagnostics.formatTs(epochMs))
        } finally {
            TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun formatTsReturnsNaForNonPositiveAndSentinelValues() {
        assertEquals("N/A", SupportDiagnostics.formatTs(0L))
        assertEquals("N/A", SupportDiagnostics.formatTs(-1000L))
        assertEquals("N/A", SupportDiagnostics.formatTs(Long.MAX_VALUE))
    }

    @Test
    fun buildDiagnosticTextFormatsAllTimestampsInUtc() {
        val originalTz = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
            val ctx = mockk<Context>(relaxed = true) {
                every { packageName } returns "com.celzero.bravedns"
            }
            val status = SubscriptionStatus().apply {
                id = 1
                status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
                productId = InAppBillingHandler.STD_PRODUCT_ID
                planId = InAppBillingHandler.SUBS_PRODUCT_MONTHLY
                purchaseTime = 1_775_997_296_000L   // 2026-04-12 12:34:56 UTC
                billingExpiry = 1_778_589_296_000L  // 2026-05-12 12:34:56 UTC
                accountExpiry = 1_778_675_696_000L  // 2026-05-13 12:34:56 UTC
                lastUpdatedTs = 1_776_000_000_000L  // 2026-04-12 13:20:00 UTC
                replacedAt = 1_775_900_000_000L     // 2026-04-11 09:33:20 UTC
            }
            val history = listOf(
                SubscriptionStateHistory(
                    id = 1,
                    subscriptionId = 1,
                    fromState = SubscriptionStatus.SubscriptionState.STATE_ACK_PENDING.id,
                    toState = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id,
                    timestamp = 1_775_997_296_000L, // 2026-04-12 12:34:56 UTC
                    reason = "test",
                )
            )

            val report = SupportDiagnostics.buildDiagnosticText(
                ctx = ctx,
                description = "Need help",
                category = "Payment",
                statuses = listOf(status),
                history = history,
            )

            assertTrue(report.lines().any { it.startsWith("Generated   : ") && it.endsWith(" UTC") })
            assertTrue(report.contains("purchaseTime     : 2026-04-12 12:34:56 UTC"))
            assertTrue(report.contains("billingExpiry    : 2026-05-12 12:34:56 UTC"))
            assertTrue(report.contains("accountExpiry    : 2026-05-13 12:34:56 UTC"))
            assertTrue(report.contains("lastUpdatedTs    : 2026-04-12 13:20:00 UTC"))
            assertTrue(report.contains("replacedAt       : 2026-04-11 09:33:20 UTC"))
            assertTrue(report.contains("  2026-04-12 12:34:56 UTC  ACK_PENDING -> ACTIVE  [test]"))
        } finally {
            TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun accountInfoAndReportPreserveFullCidWhileRedactingPurchaseTokensToEightChars() {
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.packageName } returns "com.celzero.bravedns"
        val fullCid = "cid-full-0123456789abcdef"
        val fullToken = "tok_12345678_secret_suffix_alpha"
        val fullPrevToken = "prev_9876543_secret_suffix_beta"
        val fullSessionToken = "sess_abcdefg_secret_suffix_gamma"

        val status = SubscriptionStatus().apply {
            accountId = fullCid
            orderId = "GPA.9999-8888-7777"
            productId = InAppBillingHandler.STD_PRODUCT_ID
            purchaseToken = fullToken
            previousPurchaseToken = fullPrevToken
            sessionToken = fullSessionToken
        }

        val accountInfo = SupportDiagnostics.formatAccountInfo(status)
        assertTrue(accountInfo.contains("Account (CID): $fullCid"))

        val report = SupportDiagnostics.buildDiagnosticText(
            ctx = ctx,
            description = "Missing entitlement",
            category = "RPN",
            statuses = listOf(status),
            history = emptyList(),
            entitlementJson = """{"cid":"$fullCid","status":"ok"}"""
        )

        assertTrue(report.contains("accountId        : $fullCid"))
        assertTrue(report.contains(""""cid":"$fullCid""""))
        assertTrue(report.contains("purchaseToken    : tok_1234..."))
        assertTrue(report.contains("previousToken    : prev_987..."))
        assertTrue(report.contains("sessionToken     : sess_abc..."))
        assertFalse(report.contains("secret_suffix_alpha"))
        assertFalse(report.contains("secret_suffix_beta"))
        assertFalse(report.contains("secret_suffix_gamma"))
    }
}
