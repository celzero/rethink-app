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

import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.iab.InAppBillingHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
