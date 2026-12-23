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
package com.celzero.bravedns.viewmodel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import androidx.test.core.app.ApplicationProvider
import com.android.billingclient.api.BillingClient
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.iab.PricingPhase
import com.celzero.bravedns.iab.ProductDetail
import com.celzero.bravedns.rpnproxy.PipKeyManager
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RethinkPlusViewModelTest {

    private lateinit var app: Application
    private lateinit var mockConnectivityManager: ConnectivityManager
    private lateinit var stateFlow: MutableStateFlow<SubscriptionStateMachineV2.SubscriptionState>
    private lateinit var completedFlow: MutableSharedFlow<Unit>
    private lateinit var pendingFlow: MutableSharedFlow<Unit>

    @Before
    fun setUp() {
        try { stopKoin() } catch (_: Exception) {}
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ArchTaskExecutor.getInstance().setDelegate(object : TaskExecutor() {
            override fun executeOnDiskIO(runnable: Runnable) = runnable.run()
            override fun postToMainThread(runnable: Runnable) = runnable.run()
            override fun isMainThread(): Boolean = true
        })

        app = spyk(ApplicationProvider.getApplicationContext<Application>())
        mockConnectivityManager = mockk(relaxed = true)
        every { app.getSystemService(Context.CONNECTIVITY_SERVICE) } returns mockConnectivityManager
        every { mockConnectivityManager.activeNetwork } returns null

        stateFlow = MutableStateFlow(SubscriptionStateMachineV2.SubscriptionState.Cancelled)
        completedFlow = MutableSharedFlow(replay = 0, extraBufferCapacity = 1)
        pendingFlow = MutableSharedFlow(replay = 0, extraBufferCapacity = 1)

        mockkObject(InAppBillingHandler, RpnProxyManager, PipKeyManager)
        every { InAppBillingHandler.getSubscriptionStateFlow() } returns stateFlow
        every { InAppBillingHandler.getSubscriptionState() } answers { stateFlow.value }
        every { InAppBillingHandler.hasValidSubscription() } returns true
        every { InAppBillingHandler.isBillingClientSetup() } returns true
        every { InAppBillingHandler.fetchPurchases(any()) } just Runs
        every { InAppBillingHandler.setAckFailureState(any()) } just Runs
        every { InAppBillingHandler.oneTimePurchaseCompletedFlow } returns completedFlow.asSharedFlow()
        every { InAppBillingHandler.oneTimePurchasePendingFlow } returns pendingFlow.asSharedFlow()
        coEvery { InAppBillingHandler.refreshPurchasesAwait(any(), any()) } returns true
        coEvery { InAppBillingHandler.queryProductDetailsWithTimeout() } just Runs
        every { RpnProxyManager.getRpnProductId() } returns InAppBillingHandler.ONE_TIME_PRODUCT_2YRS
        every { PipKeyManager.getAvailabilityData() } returns null
    }

    @After
    fun tearDown() {
        ArchTaskExecutor.getInstance().setDelegate(null)
        Dispatchers.resetMain()
        try { stopKoin() } catch (_: Exception) {}
        unmockkAll()
    }

    private fun setOnline(online: Boolean) {
        if (!online) {
            every { mockConnectivityManager.activeNetwork } returns null
            return
        }
        val net = mockk<Network>(relaxed = true)
        val caps = mockk<NetworkCapabilities>(relaxed = true)
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { mockConnectivityManager.activeNetwork } returns net
        every { mockConnectivityManager.getNetworkCapabilities(net) } returns caps
    }

    private fun subscriptionProduct() = ProductDetail(
        productId = "subs.tier",
        planId = "rpn-monthly",
        productTitle = "Monthly",
        productType = BillingClient.ProductType.SUBS,
        pricingDetails = listOf(
            PricingPhase(
                recurringMode = InAppBillingHandler.RecurringMode.ORIGINAL,
                price = "$1.99",
                currencyCode = "USD",
                planTitle = "Monthly",
                billingCycleCount = 0,
                billingPeriod = "P1M",
                priceAmountMicros = 1_990_000L,
                freeTrialPeriod = 0,
            )
        ),
    )

    private fun oneTimeProduct() = ProductDetail(
        productId = "onetime.tier",
        planId = "proxy-yearly-2",
        productTitle = "2 years",
        productType = BillingClient.ProductType.INAPP,
        pricingDetails = listOf(
            PricingPhase(
                recurringMode = InAppBillingHandler.RecurringMode.ORIGINAL,
                price = "$9.99",
                currencyCode = "USD",
                planTitle = "2 years",
                billingCycleCount = 0,
                billingPeriod = "",
                priceAmountMicros = 9_990_000L,
                freeTrialPeriod = 0,
            )
        ),
    )

    @Test
    fun `default product type is SUBSCRIPTION and extendMode switches to ONE_TIME`() {
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Uninitialized
        every { InAppBillingHandler.getSubscriptionState() } returns SubscriptionStateMachineV2.SubscriptionState.Uninitialized
        val vm = RethinkPlusViewModel(app)
        assertEquals(
            RethinkPlusViewModel.ProductTypeFilter.SUBSCRIPTION,
            vm.selectedProductType.value
        )

        val sub = subscriptionProduct()
        val oneTime = oneTimeProduct()
        vm.setProducts(listOf(sub, oneTime))
        val readySub = vm.uiState.value as SubscriptionUiState.Ready
        assertEquals(listOf(sub), readySub.products)

        val extendVm = RethinkPlusViewModel(app)
        extendVm.extendMode = true
        extendVm.setProducts(listOf(sub, oneTime))
        assertEquals(
            RethinkPlusViewModel.ProductTypeFilter.ONE_TIME,
            extendVm.selectedProductType.value
        )
        val readyExtend = extendVm.uiState.value as SubscriptionUiState.Ready
        assertEquals(listOf(oneTime), readyExtend.products)
    }

    @Test
    fun `resubscribeMode bypasses already subscribed guard in setProducts`() {
        val vm = RethinkPlusViewModel(app)
        vm.resubscribeMode = true
        val product = subscriptionProduct()

        vm.setProducts(listOf(product))

        val ui = vm.uiState.value
        assertTrue("Expected Ready state in resubscribeMode, was $ui", ui is SubscriptionUiState.Ready)
        assertTrue((ui as SubscriptionUiState.Ready).isResubscribe)
        assertEquals(listOf(product), ui.products)
    }

    @Test
    fun `resubscribeMode is preserved across onTransactionError and resetInFlightPurchase`() {
        val vm = RethinkPlusViewModel(app)
        vm.resubscribeMode = true
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Active
        vm.setProducts(listOf(subscriptionProduct()))
        vm.markPurchaseFlowActive()

        vm.onTransactionError(BillingClient.BillingResponseCode.USER_CANCELED)
        val afterError = vm.uiState.value
        assertTrue(afterError is SubscriptionUiState.Ready)
        assertTrue((afterError as SubscriptionUiState.Ready).isResubscribe)

        vm.resetInFlightPurchase()
        val afterReset = vm.uiState.value
        assertTrue(afterReset is SubscriptionUiState.Ready)
        assertTrue((afterReset as SubscriptionUiState.Ready).isResubscribe)
    }

    @Test
    fun `offline restorePurchases and reverifyAfterFailure set NoInternet without stalling`() {
        val vm = RethinkPlusViewModel(app)
        var completed = false
        var foundValid = true

        vm.restorePurchases { found ->
            completed = true
            foundValid = found
        }

        assertTrue(completed)
        assertFalse(foundValid)
        assertTrue(vm.uiState.value is SubscriptionUiState.NoInternet)

        vm.reverifyAfterFailure()
        assertTrue(vm.uiState.value is SubscriptionUiState.NoInternet)
    }

    @Test
    fun `restorePurchases preserves local-DB-master consumed INAPP when Play returns empty`() {
        setOnline(true)
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Active
        every { InAppBillingHandler.hasValidSubscription() } returns true
        coEvery { InAppBillingHandler.refreshPurchasesAwait(any(), any()) } returns true

        val vm = RethinkPlusViewModel(app)
        val latch = java.util.concurrent.CountDownLatch(1)
        var completed = false
        var foundValid = false

        vm.restorePurchases { found ->
            completed = true
            foundValid = found
            latch.countDown()
        }

        assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 2_000L
        while (vm.uiState.value !is SubscriptionUiState.AlreadySubscribed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertTrue(completed)
        assertTrue(foundValid)
        assertTrue(vm.uiState.value is SubscriptionUiState.AlreadySubscribed)
    }

    @Test
    fun `extendMode unacknowledged purchase triggers pending polling then completes on oneTimePurchaseCompletedFlow`() {
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Active
        val vm = RethinkPlusViewModel(app)
        vm.extendMode = true
        vm.markPurchaseFlowActive()
        assertTrue(vm.uiState.value is SubscriptionUiState.Processing)

        assertTrue(pendingFlow.tryEmit(Unit))
        assertTrue(vm.uiState.value is SubscriptionUiState.PendingPurchase)
        verify(timeout = 2_000L, atLeast = 1) { InAppBillingHandler.fetchPurchases(any()) }

        assertTrue(completedFlow.tryEmit(Unit))
        val success = vm.uiState.value
        assertTrue(success is SubscriptionUiState.Success)
        assertTrue((success as SubscriptionUiState.Success).isExtend)
    }

    @Test
    fun `extendMode stale completion does not auto-succeed subsequent markPurchaseFlowActive`() {
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Active
        val vm = RethinkPlusViewModel(app)
        vm.extendMode = true

        assertTrue(completedFlow.tryEmit(Unit))
        vm.markPurchaseFlowActive()
        assertTrue(vm.uiState.value is SubscriptionUiState.Processing)
    }

    @Test
    fun `selectProductType preserves resubscribe flag and restorePurchases timeout invokes onComplete false`() {
        setOnline(true)
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Cancelled
        val vm = RethinkPlusViewModel(app)
        vm.setProducts(listOf(subscriptionProduct(), oneTimeProduct()))

        vm.selectProductType(RethinkPlusViewModel.ProductTypeFilter.ONE_TIME)
        val readyOneTime = vm.uiState.value as SubscriptionUiState.Ready
        assertTrue(readyOneTime.isResubscribe)

        coEvery { InAppBillingHandler.refreshPurchasesAwait(any(), any()) } returns false
        val latch = java.util.concurrent.CountDownLatch(1)
        var completed = false
        var foundValid = true
        vm.restorePurchases { found ->
            completed = true
            foundValid = found
            latch.countDown()
        }
        assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 2_000L
        while (vm.uiState.value !is SubscriptionUiState.Error &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertTrue(completed)
        assertFalse(foundValid)
        assertTrue(vm.uiState.value is SubscriptionUiState.Error)
    }

    @Test
    fun `initializeBilling awaits purchase sync and skips product query when restored even if unavailable`() {
        setOnline(true)
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Initial
        var restored = false
        every { InAppBillingHandler.hasValidSubscription() } answers { restored }
        coEvery { PipKeyManager.checkRpnAvailability(any()) } returns (false to "Unavailable")
        coEvery { InAppBillingHandler.refreshPurchasesAwait(any(), any()) } coAnswers {
            restored = true
            stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Active
            true
        }

        val vm = RethinkPlusViewModel(app)
        vm.initializeBilling()

        val deadline = System.currentTimeMillis() + 2_000L
        while (vm.uiState.value !is SubscriptionUiState.AlreadySubscribed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertTrue("Expected AlreadySubscribed, was ${vm.uiState.value}", vm.uiState.value is SubscriptionUiState.AlreadySubscribed)
        coVerify(exactly = 1) { InAppBillingHandler.refreshPurchasesAwait(any(), any()) }
        coVerify(exactly = 0) { InAppBillingHandler.queryProductDetailsWithTimeout() }
        coVerify(exactly = 0) { PipKeyManager.checkRpnAvailability(any()) }
    }

    @Test
    fun `onBillingConnected awaits purchase sync before querying products and emits AlreadySubscribed`() {
        setOnline(true)
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Initial
        var restored = false
        every { InAppBillingHandler.hasValidSubscription() } answers { restored }
        val syncGate = CompletableDeferred<Unit>()
        coEvery { InAppBillingHandler.refreshPurchasesAwait(any(), any()) } coAnswers {
            syncGate.await()
            restored = true
            stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Active
            true
        }

        val vm = RethinkPlusViewModel(app)
        vm.onBillingConnected(true, "Connected")

        assertTrue(vm.uiState.value is SubscriptionUiState.Loading)
        coVerify(exactly = 0) { InAppBillingHandler.queryProductDetailsWithTimeout() }

        syncGate.complete(Unit)
        val deadline = System.currentTimeMillis() + 2_000L
        while (vm.uiState.value !is SubscriptionUiState.AlreadySubscribed &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
        assertTrue("Expected AlreadySubscribed, was ${vm.uiState.value}", vm.uiState.value is SubscriptionUiState.AlreadySubscribed)
        coVerify(exactly = 1) { InAppBillingHandler.refreshPurchasesAwait(any(), any()) }
        coVerify(exactly = 0) { InAppBillingHandler.queryProductDetailsWithTimeout() }
    }

    @Test
    fun `late Active redirects from Ready in normal mode but stays Ready in extend and resubscribe modes`() {
        setOnline(true)
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Initial
        every { InAppBillingHandler.hasValidSubscription() } returns false
        coEvery { InAppBillingHandler.refreshPurchasesAwait(any(), any()) } returns true
        coEvery { PipKeyManager.checkRpnAvailability(any()) } returns (true to "")

        val normalVm = RethinkPlusViewModel(app)
        normalVm.initializeBilling()
        normalVm.setProducts(listOf(subscriptionProduct()))
        assertTrue(normalVm.uiState.value is SubscriptionUiState.Ready)
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Active
        assertTrue("Expected AlreadySubscribed, was ${normalVm.uiState.value}", normalVm.uiState.value is SubscriptionUiState.AlreadySubscribed)

        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Initial
        val extendVm = RethinkPlusViewModel(app).apply { extendMode = true }
        extendVm.initializeBilling()
        extendVm.setProducts(listOf(oneTimeProduct()))
        assertTrue(extendVm.uiState.value is SubscriptionUiState.Ready)
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Active
        assertTrue(extendVm.uiState.value is SubscriptionUiState.Ready)

        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Initial
        val resubVm = RethinkPlusViewModel(app).apply { resubscribeMode = true }
        resubVm.initializeBilling()
        resubVm.setProducts(listOf(subscriptionProduct()))
        assertTrue(resubVm.uiState.value is SubscriptionUiState.Ready)
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Active
        assertTrue(resubVm.uiState.value is SubscriptionUiState.Ready)
    }

    @Test
    fun `resetInFlightPurchase redirects to AlreadySubscribed when valid sub exists despite loaded products`() {
        stateFlow.value = SubscriptionStateMachineV2.SubscriptionState.Initial
        every { InAppBillingHandler.hasValidSubscription() } returns false
        val vm = RethinkPlusViewModel(app)
        vm.setProducts(listOf(subscriptionProduct()))
        assertTrue(vm.uiState.value is SubscriptionUiState.Ready)

        every { InAppBillingHandler.hasValidSubscription() } returns true
        vm.resetInFlightPurchase()
        assertTrue(
            "Expected AlreadySubscribed, was ${vm.uiState.value}",
            vm.uiState.value is SubscriptionUiState.AlreadySubscribed
        )
    }
}
