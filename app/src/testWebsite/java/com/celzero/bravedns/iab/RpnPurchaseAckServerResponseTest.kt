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
package com.celzero.bravedns.iab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RpnPurchaseAckServerResponseTest {

    @Test
    fun `one-time purchase cancelled body is classified as cancelled`() {
        val body = """
            {"error":"purchase cancelled","sku":"onetime.tier",
             "purchaseId":"8c97","state":"CANCELLED|ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
             "test":true,"allProducts":["onetime.tier"],"unconsumedProducts":["onetime.tier"],
             "ray":"a355c677"}
        """.trimIndent()

        val result = RpnPurchaseAckServerResponse.from(body, 400) as RpnPurchaseAckServerResponse.Err

        assertTrue(result.payload.isPurchaseCancelled)
        assertFalse(result.payload.isSubscriptionExpired)
        assertNull(result.payload.linkedPurchaseId)
    }

    @Test
    fun `subscription expired state is not purchase-cancelled`() {
        val body = """{"error":"subscription expired","state":"SUBSCRIPTION_STATE_EXPIRED"}"""

        val result = RpnPurchaseAckServerResponse.from(body, 400) as RpnPurchaseAckServerResponse.Err

        assertTrue(result.payload.isSubscriptionExpired)
        assertFalse(result.payload.isPurchaseCancelled)
    }

    @Test
    fun `cancelled with linkedPurchaseId is not definitive`() {
        val body = """
            {"error":"purchase cancelled","state":"CANCELLED|ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED",
             "linkedPurchaseId":"old-token"}
        """.trimIndent()

        val result = RpnPurchaseAckServerResponse.from(body, 400) as RpnPurchaseAckServerResponse.Err

        assertFalse(result.payload.isPurchaseCancelled)
    }

    @Test
    fun `error message alone marks cancelled`() {
        val err = RpnPurchaseAckServerResponse.from(
            """{"error":"purchase cancelled","sku":"onetime.tier"}""", 400
        ) as RpnPurchaseAckServerResponse.Err

        assertTrue(err.payload.isPurchaseCancelled)
    }

    @Test
    fun `generic business error is not cancelled`() {
        val body = """{"error":"invalid token","sku":"onetime.tier"}"""

        val result = RpnPurchaseAckServerResponse.from(body, 400) as RpnPurchaseAckServerResponse.Err

        assertFalse(result.payload.isPurchaseCancelled)
        assertFalse(result.payload.isSubscriptionExpired)
    }

    @Test
    fun `non-json 400 body from a proxy is not cancelled`() {
        val result = RpnPurchaseAckServerResponse.from("<html>Bad Request</html>", 400)
            as RpnPurchaseAckServerResponse.Err

        assertFalse(result.payload.isPurchaseCancelled)
        assertFalse(result.payload.isSubscriptionExpired)
    }

    @Test
    fun `non-json 5xx body from a proxy is not cancelled`() {
        val result = RpnPurchaseAckServerResponse.from("<html>Gateway Timeout</html>", 504)
            as RpnPurchaseAckServerResponse.Err

        assertFalse(result.payload.isPurchaseCancelled)
    }

    @Test
    fun `success response is not cancelled`() {
        val body = """{"success":true,"status":"valid","developerPayload":"ws#v1"}"""

        val result = RpnPurchaseAckServerResponse.from(body, 200)

        assertTrue(result is RpnPurchaseAckServerResponse.Ok)
        assertFalse((result as RpnPurchaseAckServerResponse.Ok).payload.isCancelled)
    }

    @Test
    fun `2xx without a body is not ok`() {
        val result = RpnPurchaseAckServerResponse.from(null, 200)

        assertTrue(result is RpnPurchaseAckServerResponse.Err)
        assertEquals(200, (result as RpnPurchaseAckServerResponse.Err).payload.httpCode)
    }

    @Test
    fun `non-json 2xx body from a proxy is not ok`() {
        val result = RpnPurchaseAckServerResponse.from("<html>Login required</html>", 200)

        assertTrue(result is RpnPurchaseAckServerResponse.Err)
        assertFalse((result as RpnPurchaseAckServerResponse.Err).payload.isPurchaseCancelled)
    }

    @Test
    fun `entitlement expired error marks isEntitlementExpired unless linkedPurchaseId present`() {
        val expiredErr = RpnPurchaseAckServerResponse.from(
            """{"error":"entitlement expired","status":"expired","sku":"onetime.tier"}""",
            400
        ) as RpnPurchaseAckServerResponse.Err
        assertTrue(expiredErr.payload.isEntitlementExpired)

        val linkedErr = RpnPurchaseAckServerResponse.from(
            """{"error":"entitlement expired","status":"expired","linkedPurchaseId":"tok-older"}""",
            400
        ) as RpnPurchaseAckServerResponse.Err
        assertFalse(linkedErr.payload.isEntitlementExpired)
    }

    @Test
    fun `json null fields become null strings and linkedPurchaseId clears isSubscriptionExpired`() {
        val body = """
            {"error":"subscription expired","state":"SUBSCRIPTION_STATE_EXPIRED",
             "linkedPurchaseId":"tok-older","sku":null,"ray":null}
        """.trimIndent()
        val result = RpnPurchaseAckServerResponse.from(body, 400) as RpnPurchaseAckServerResponse.Err

        assertNull(result.payload.sku)
        assertNull(result.payload.ray)
        assertFalse(result.payload.isSubscriptionExpired)

        val nullLinkedBody = """
            {"error":"subscription expired","state":"SUBSCRIPTION_STATE_EXPIRED","linkedPurchaseId":null}
        """.trimIndent()
        val nullLinked = RpnPurchaseAckServerResponse.from(nullLinkedBody, 400) as RpnPurchaseAckServerResponse.Err
        assertNull(nullLinked.payload.linkedPurchaseId)
        assertTrue(nullLinked.payload.isSubscriptionExpired)
    }

    @Test
    fun `toString logs all ResponseErr fields with PlayErr http prefix and redacts long ids`() {
        val body = """
            {"error":"entitlement expired","details":"expired yesterday",
             "cid":"6ff0abbd63d2430b13c76cc6a9c32fe67dc1c0973a0e701bcdc656c4533e6d7a",
             "sku":"standard.tier","purchaseId":"pid-4567890abcdef","orderId":"GPA.1234",
             "state":"SUBSCRIPTION_STATE_ACTIVE","status":"expired","test":false,
             "expiry":"2026-12-20T00:00:00Z","start":"2026-11-20T00:00:00Z","windowDays":30,
             "allProducts":["standard.tier","onetime.tier"],"unconsumedProducts":["onetime.tier"],
             "linkedPurchaseId":"old-tok-123456789","ray":"a6d2c1d94c5046cd"}
        """.trimIndent()

        val result = RpnPurchaseAckServerResponse.from(body, 400) as RpnPurchaseAckServerResponse.Err
        val text = result.payload.toString()

        assertTrue(text.startsWith("PlayErr(http=400,"))
        assertTrue(text.contains("error='entitlement expired'"))
        assertTrue(text.contains("details=expired yesterday"))
        assertTrue(text.contains("cid=6ff0abbd..."))
        assertFalse(text.contains("6ff0abbd63d2430b13c76cc6a9c32fe67dc1c0973a0e701bcdc656c4533e6d7a"))
        assertTrue(text.contains("sku=standard.tier"))
        assertTrue(text.contains("purchaseId=pid-4567..."))
        assertFalse(text.contains("pid-4567890abcdef"))
        assertTrue(text.contains("orderId=GPA.1234"))
        assertTrue(text.contains("state=SUBSCRIPTION_STATE_ACTIVE"))
        assertTrue(text.contains("status=expired"))
        assertTrue(text.contains("test=false"))
        assertTrue(text.contains("expiry=2026-12-20T00:00:00Z"))
        assertTrue(text.contains("start=2026-11-20T00:00:00Z"))
        assertTrue(text.contains("windowDays=30"))
        assertTrue(text.contains("allProducts=[standard.tier, onetime.tier]"))
        assertTrue(text.contains("unconsumedProducts=[onetime.tier]"))
        assertTrue(text.contains("linkedPurchaseId=old-tok-..."))
        assertFalse(text.contains("old-tok-123456789"))
        assertTrue(text.contains("ray=a6d2c1d94c5046cd"))
    }
}
