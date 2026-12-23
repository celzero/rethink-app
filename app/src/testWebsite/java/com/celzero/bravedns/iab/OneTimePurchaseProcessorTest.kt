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

import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.coEvery
import io.mockk.slot
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OneTimePurchaseProcessorTest {

    @Test
    fun `exact token option overrides cached first option and rescues five year purchase`() = runBlocking {
        val now = System.currentTimeMillis()
        val purchaseTime = now - 3 * 365 * 24 * 60 * 60 * 1000L
        val token = "token-five-year"
        val accountId = "cid-purchase"
        val request = mutableListOf<Pair<String, String>>()
        val processor = processor(
            cachedPlanId = "proxy-yearly-2",
            fetchOrder = { cid, purchaseToken ->
                request += cid to purchaseToken
                serverOrder(token, accountId, "proxy-yearly-5")
            }
        )

        val detail = processor.buildPurchaseDetail(mockPurchase(token, accountId, purchaseTime))

        assertNotNull(detail)
        assertEquals("proxy-yearly-5", detail?.planId)
        assertTrue(detail?.isPlanIdServerConfirmed == true)
        assertTrue((detail?.expiryTime ?: 0L) > now)
        assertEquals(listOf(accountId to token), request)
    }

    @Test
    fun `missing server option remains unresolved and uses target token lookup`() = runBlocking {
        val now = System.currentTimeMillis()
        val token = "token-option-missing"
        val accountId = "cid-purchase"
        val processor = processor(
            cachedPlanId = "proxy-yearly-5",
            fetchOrder = { _, _ -> serverOrder(token, accountId, "") }
        )

        val detail = processor.buildPurchaseDetail(mockPurchase(token, accountId, now - 86_400_000L))

        assertNotNull(detail)
        assertEquals("onetime.tier", detail?.planId)
        assertFalse(detail?.isPlanIdServerConfirmed == true)
    }

    @Test
    fun `existing stored one-time window survives unavailable order history`() = runBlocking {
        val now = System.currentTimeMillis()
        val purchaseTime = now - 3 * 365 * 24 * 60 * 60 * 1000L
        val token = "token-existing-five-year"
        val accountId = "cid-purchase"
        val storedExpiry = now + 2 * 365 * 24 * 60 * 60 * 1000L
        val stored = PurchaseDetail(
            productId = "onetime.tier",
            planId = "proxy-yearly-5",
            productTitle = "5 years",
            state = Purchase.PurchaseState.PURCHASED,
            planTitle = "5 years",
            purchaseToken = token,
            productType = BillingClient.ProductType.INAPP,
            purchaseTime = "",
            purchaseTimeMillis = purchaseTime,
            isAutoRenewing = false,
            accountId = accountId,
            payload = "",
            expiryTime = storedExpiry,
            status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id,
            windowDays = InAppBillingHandler.REVOKE_WINDOW_ONE_TIME_5YRS_DAYS,
            isPlanIdServerConfirmed = false
        )
        val processor = processor(
            cachedPlanId = "proxy-yearly-2",
            storedDetail = stored,
            fetchOrder = { _, _ -> null }
        )

        val detail = processor.buildPurchaseDetail(mockPurchase(token, accountId, purchaseTime))

        assertNotNull(detail)
        assertEquals("proxy-yearly-5", detail?.planId)
        assertEquals(storedExpiry, detail?.expiryTime)
    }

    @Test
    fun `server acknowledgement uses stored cid when Play cid differs`() = runBlocking {
        val now = System.currentTimeMillis()
        val token = "token-stored-cid"
        val playAccountId = "cid-play"
        val storedAccountId = "cid-stored"
        val storedDetail = PurchaseDetail(
            productId = "onetime.tier",
            planId = "onetime.tier",
            productTitle = "One-time",
            state = Purchase.PurchaseState.PURCHASED,
            planTitle = "One-time",
            purchaseToken = token,
            productType = BillingClient.ProductType.INAPP,
            purchaseTime = "",
            purchaseTimeMillis = now,
            isAutoRenewing = false,
            accountId = storedAccountId,
            payload = "",
            expiryTime = now + 86_400_000L,
            status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id,
            windowDays = 0
        )
        val machine = mockk<SubscriptionStateMachineV2>(relaxed = true)
        coEvery { machine.paymentSuccessful(any()) } returns true
        val mintedFor = mutableListOf<String>()
        val acknowledgements = mutableListOf<Triple<String, String, String>>()
        val processor = processor(
            cachedPlanId = "onetime.tier",
            storedDetail = storedDetail,
            fetchOrder = { _, _ -> null },
            machine = machine,
            acknowledgePurchase = { accountId, deviceId, purchaseToken, _ ->
                acknowledgements += Triple(accountId, deviceId, purchaseToken)
                true to "server-payload"
            },
            mintDeviceId = { accountId ->
                mintedFor += accountId
                "did-stored"
            }
        )

        processor.process(mockPurchase(token, playAccountId, now), shouldEscalateToServer = true)

        assertEquals(listOf(storedAccountId), mintedFor)
        assertEquals(listOf(Triple(storedAccountId, "did-stored", token)), acknowledgements)
        val savedDetail = slot<PurchaseDetail>()
        coVerify(exactly = 1) { machine.paymentSuccessful(capture(savedDetail)) }
        assertEquals(storedAccountId, savedDetail.captured.accountId)
    }

    @Test
    fun `server acknowledgement uses refreshed token detail and keeps resolved cid`() = runBlocking {
        val now = System.currentTimeMillis()
        val token = "token-refreshed-detail"
        val storedAccountId = "cid-stored"
        val updatedStoredAccountId = "cid-updated"
        val oldDetail = storedDetail(
            token = token,
            accountId = storedAccountId,
            planId = "proxy-yearly-2",
            expiryTime = now - 1_000L,
            purchaseTime = now
        )
        val currentDetail = storedDetail(
            token = token,
            accountId = updatedStoredAccountId,
            planId = "proxy-yearly-5",
            expiryTime = now + 5 * 365 * 24 * 60 * 60 * 1000L,
            purchaseTime = now
        )
        val machine = mockk<SubscriptionStateMachineV2>(relaxed = true)
        coEvery { machine.paymentSuccessful(any()) } returns true
        val orderHistoryCids = mutableListOf<String>()
        val processor = processor(
            cachedPlanId = "proxy-yearly-2",
            storedDetails = listOf(oldDetail, currentDetail),
            fetchOrder = { cid, _ ->
                orderHistoryCids += cid
                null
            },
            machine = machine,
            acknowledgePurchase = { _, _, _, _ -> true to "" }
        )

        processor.process(mockPurchase(token, "cid-play", now), shouldEscalateToServer = true)

        val savedDetail = slot<PurchaseDetail>()
        coVerify(exactly = 1) { machine.paymentSuccessful(capture(savedDetail)) }
        assertEquals("proxy-yearly-5", savedDetail.captured.planId)
        assertEquals(currentDetail.expiryTime, savedDetail.captured.expiryTime)
        assertEquals(storedAccountId, savedDetail.captured.accountId)
        assertEquals(listOf(storedAccountId), orderHistoryCids)
    }

    @Test
    fun `server confirmed expired entitlement expires token instead of preserving local plan expiry`() = runBlocking {
        val now = System.currentTimeMillis()
        val token = "token-server-expired-inapp"
        val machine = mockk<SubscriptionStateMachineV2>(relaxed = true)
        val processor = processor(
            cachedPlanId = "proxy-yearly-2",
            storedDetail = storedDetail(
                token = token,
                accountId = "cid-1",
                planId = "proxy-yearly-2",
                expiryTime = now + 365L * 24 * 60 * 60 * 1000L,
                purchaseTime = now - 600_000L
            ),
            fetchOrder = { _, _ -> null },
            machine = machine,
            validatePayload = { it.copy(expiryTime = 0L, payload = "") }
        )
        val ackedPurchase = mockPurchase(token, "cid-1", now - 600_000L).also {
            every { it.isAcknowledged } returns true
        }

        processor.process(ackedPurchase, shouldEscalateToServer = false)

        coVerify(exactly = 1) { machine.subscriptionExpired(token) }
        coVerify(exactly = 0) { machine.paymentSuccessful(any()) }
    }

    @Test
    fun `unconfirmed five year purchase at year 2_5 is not expired while offline`() = runBlocking {
        val now = System.currentTimeMillis()
        val purchaseTime = now - (2L * 365L + 180L) * 24 * 60 * 60 * 1000L
        val token = "token-unconfirmed-5y-offline"
        val processor = processor(
            cachedPlanId = "proxy-yearly-2",
            fetchOrder = { _, _ -> null },
            validatePayload = { it }
        )

        val detail = processor.buildPurchaseDetail(mockPurchase(token, "cid-1", purchaseTime))

        assertNotNull("Expected unconfirmed 5Y purchase to survive year 2.5 when server is offline", detail)
        assertEquals(token, detail?.purchaseToken)
    }

    @Test
    fun `onPurchaseSucceeded fires after paymentSuccessful on acknowledged and server-acked paths`() = runBlocking {
        val now = System.currentTimeMillis()
        val machine = mockk<SubscriptionStateMachineV2>(relaxed = true)
        val calls = mutableListOf<String>()
        coEvery { machine.paymentSuccessful(any()) } answers {
            calls += "paymentSuccessful"
            true
        }

        val acked = mockPurchase("token-acked", "cid-1", now - 60_000L).also {
            every { it.isAcknowledged } returns true
        }
        val ackedProcessor = processor(
            cachedPlanId = "proxy-yearly-2",
            fetchOrder = { _, _ -> null },
            machine = machine,
            onPurchaseSucceeded = { calls += "callback:${it.purchaseToken}" }
        )
        ackedProcessor.process(acked, shouldEscalateToServer = false)

        val unacked = mockPurchase("token-server-ack", "cid-1", now - 60_000L)
        val serverAckProcessor = processor(
            cachedPlanId = "proxy-yearly-2",
            fetchOrder = { _, _ -> null },
            machine = machine,
            acknowledgePurchase = { _, _, _, _ -> true to "server-payload" },
            onPurchaseSucceeded = { calls += "callback:${it.purchaseToken}" }
        )
        serverAckProcessor.process(unacked, shouldEscalateToServer = true)

        assertEquals(
            listOf(
                "paymentSuccessful",
                "callback:token-acked",
                "paymentSuccessful",
                "callback:token-server-ack",
            ),
            calls
        )
        coVerifyOrder {
            machine.paymentSuccessful(any())
        }
    }

    @Test
    fun `onPurchaseSucceeded does not fire on transient server ack failure`() = runTest {
        val now = System.currentTimeMillis()
        val machine = mockk<SubscriptionStateMachineV2>(relaxed = true)
        var succeededCount = 0
        val processor = processor(
            cachedPlanId = "proxy-yearly-2",
            fetchOrder = { _, _ -> null },
            machine = machine,
            acknowledgePurchase = { _, _, _, _ -> false to "No response from server" },
            onPurchaseSucceeded = { succeededCount++ }
        )

        processor.process(
            mockPurchase("token-transient-fail", "cid-1", now - 60_000L),
            shouldEscalateToServer = true
        )

        assertEquals(0, succeededCount)
        coVerify(exactly = 1) { machine.completePurchase(any()) }
        coVerify(exactly = 0) { machine.paymentSuccessful(any()) }
    }

    @Test
    fun `onPurchasePending fires below escalation threshold without firing onPurchaseSucceeded`() = runTest {
        val now = System.currentTimeMillis()
        val machine = mockk<SubscriptionStateMachineV2>(relaxed = true)
        var pendingCount = 0
        var succeededCount = 0
        val processor = processor(
            cachedPlanId = "proxy-yearly-2",
            fetchOrder = { _, _ -> null },
            machine = machine,
            onPurchaseSucceeded = { succeededCount++ },
            onPurchasePending = { pendingCount++ }
        )

        processor.process(
            mockPurchase("token-pending-extend", "cid-1", now - 60_000L),
            shouldEscalateToServer = false
        )

        assertEquals(1, pendingCount)
        assertEquals(0, succeededCount)
        coVerify(exactly = 1) { machine.completePurchase(any()) }
        coVerify(exactly = 0) { machine.paymentSuccessful(any()) }
    }

    @Test
    fun `onPurchaseSucceeded does not fire on permanent server ack failure`() = runTest {
        val now = System.currentTimeMillis()
        val machine = mockk<SubscriptionStateMachineV2>(relaxed = true)
        var succeededCount = 0
        var pendingCount = 0
        val processor = processor(
            cachedPlanId = "proxy-yearly-2",
            fetchOrder = { _, _ -> null },
            machine = machine,
            acknowledgePurchase = { _, _, _, _ -> false to "Server error: PlayErr(http=400, msg=invalid)" },
            onPurchaseSucceeded = { succeededCount++ },
            onPurchasePending = { pendingCount++ }
        )

        processor.process(
            mockPurchase("token-perm-fail", "cid-1", now - 60_000L),
            shouldEscalateToServer = true
        )

        assertEquals(0, succeededCount)
        assertEquals(0, pendingCount)
        coVerify(exactly = 1) { machine.serverAckFailed(any()) }
        coVerify(exactly = 0) { machine.paymentSuccessful(any()) }
    }

    @Test
    fun `PENDING purchase state invokes onPurchasePending and suppresses onPurchaseSucceeded when paymentSuccessful returns false`() = runTest {
        val now = System.currentTimeMillis()
        val machine = mockk<SubscriptionStateMachineV2>(relaxed = true)
        coEvery { machine.paymentSuccessful(any()) } returns false
        var pendingCount = 0
        var succeededCount = 0
        val validatedPayloads = mutableListOf<String>()
        val proc = processor(
            cachedPlanId = "proxy-yearly-2",
            fetchOrder = { _, _ -> null },
            machine = machine,
            acknowledgePurchase = { _, _, _, _ -> true to "server-ack-payload" },
            validatePayload = { detail ->
                validatedPayloads += detail.payload
                detail
            },
            onPurchaseSucceeded = { succeededCount++ },
            onPurchasePending = { pendingCount++ }
        )

        val pendingPurchase = mockPurchase("token-play-pending", "cid-1", now - 60_000L).also {
            every { it.purchaseState } returns Purchase.PurchaseState.PENDING
        }
        proc.process(pendingPurchase, shouldEscalateToServer = false)
        assertEquals(1, pendingCount)

        val ackPurchase = mockPurchase("token-ack-blocked", "cid-1", now - 60_000L)
        proc.process(ackPurchase, shouldEscalateToServer = true)
        assertEquals(listOf("", "server-ack-payload"), validatedPayloads)
        assertEquals(0, succeededCount)
    }

    private fun processor(
        cachedPlanId: String,
        storedDetail: PurchaseDetail? = null,
        storedDetails: List<PurchaseDetail?>? = null,
        fetchOrder: suspend (String, String) -> ServerOrderEntry?,
        machine: SubscriptionStateMachineV2 = mockk(relaxed = true),
        acknowledgePurchase: suspend (String, String, String, String) -> Pair<Boolean, String> =
            { _, _, _, _ -> false to "" },
        mintDeviceId: suspend (String) -> String = { "did-purchase" },
        validatePayload: suspend (PurchaseDetail) -> PurchaseDetail = { it },
        onPurchaseSucceeded: ((Purchase) -> Unit)? = null,
        onPurchasePending: ((Purchase) -> Unit)? = null
    ): OneTimePurchaseProcessor {
        if (storedDetails == null) {
            coEvery { machine.getPersistedInAppPurchaseDetail(any()) } returns storedDetail
        } else {
            coEvery { machine.getPersistedInAppPurchaseDetail(any()) } returnsMany storedDetails
        }
        val cachedProduct = ProductDetail(
            productId = "onetime.tier",
            planId = cachedPlanId,
            productTitle = "One-time",
            productType = BillingClient.ProductType.INAPP,
            pricingDetails = emptyList()
        )
        val cachedOffer = mockk<ProductDetails.OneTimePurchaseOfferDetails>(relaxed = true)
        val cachedEntry = QueryProductDetail(
            productDetail = cachedProduct,
            productDetails = mockk(relaxed = true),
            offerDetails = null,
            oneTimeOfferDetails = cachedOffer
        )
        return OneTimePurchaseProcessor(
            storeProductDetails = CopyOnWriteArrayList(listOf(cachedEntry)),
            subscriptionStateMachine = machine,
            acknowledgePurchase = acknowledgePurchase,
            activateRpn = {},
            getProductType = { BillingClient.ProductType.INAPP },
            getDeviceId = { "did-purchase" },
            mintDeviceId = mintDeviceId,
            fetchRecentOneTimeOrder = fetchOrder,
            reconcileCidDid = {},
            validatePayloadAndFetchIfRequired = validatePayload,
            onPurchaseSucceeded = onPurchaseSucceeded,
            onPurchasePending = onPurchasePending
        )
    }

    private fun storedDetail(
        token: String,
        accountId: String,
        planId: String,
        expiryTime: Long,
        purchaseTime: Long
    ) = PurchaseDetail(
        productId = "onetime.tier",
        planId = planId,
        productTitle = planId,
        state = Purchase.PurchaseState.PURCHASED,
        planTitle = planId,
        purchaseToken = token,
        productType = BillingClient.ProductType.INAPP,
        purchaseTime = "",
        purchaseTimeMillis = purchaseTime,
        isAutoRenewing = false,
        accountId = accountId,
        payload = "",
        expiryTime = expiryTime,
        status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id,
        windowDays = 0
    )

    private fun mockPurchase(token: String, accountId: String, purchaseTime: Long): Purchase =
        mockk<Purchase>().also { purchase ->
            every { purchase.products } returns listOf("onetime.tier")
            every { purchase.purchaseTime } returns purchaseTime
            every { purchase.accountIdentifiers?.obfuscatedAccountId } returns accountId
            every { purchase.purchaseState } returns Purchase.PurchaseState.PURCHASED
            every { purchase.isAcknowledged } returns false
            every { purchase.purchaseToken } returns token
            every { purchase.developerPayload } returns ""
            every { purchase.orderId } returns "order-test"
        }

    private fun serverOrder(token: String, accountId: String, planId: String) = ServerOrderEntry(
        purchaseToken = token,
        cid = accountId,
        sku = "onetime.tier",
        mtime = System.currentTimeMillis(),
        kind = ServerOrderEntry.KIND_OTP,
        isSubscription = false,
        orderId = "order-test",
        startTimeMs = 0L,
        expiryTimeMs = 0L,
        purchaseTimeMs = System.currentTimeMillis(),
        subscriptionState = null,
        purchaseState = ServerOrderEntry.PURCHASE_STATE_PURCHASED,
        autoRenewEnabled = false,
        isTestPurchase = false,
        productId = "onetime.tier",
        planId = planId
    )
}
