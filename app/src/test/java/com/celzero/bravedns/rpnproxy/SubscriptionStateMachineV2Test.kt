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
package com.celzero.bravedns.rpnproxy

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.Purchase
import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.database.SubscriptionStatusRepository
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.iab.PurchaseDetail
import com.celzero.bravedns.service.PersistentState
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Unit tests for [com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2].
 *
 * ### Test strategy
 * - All Koin dependencies ([SubscriptionStatusRepository], [com.celzero.bravedns.rpnproxy.StateMachineDatabaseSyncService],
 *   [PersistentState]) are replaced with MockK relaxed mocks.
 * - [RpnProxyManager] is a Kotlin `object`; mocked via [mockkObject].
 * - [createMachine] constructs a fresh machine and waits [MACHINE_INIT_WAIT_MS] for the
 *   `initializeStateMachine()` coroutine (launched on Dispatchers.IO) to complete.
 * - By default `loadStateFromDatabase()` returns `null` so init is a no-op and the machine
 *   settles in [com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Initial].
 * - Tests that need a specific starting state call [transitionToActive] /
 *   [transitionToActiveWithData] helpers.
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SubscriptionStateMachineV2Test : KoinTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private lateinit var mockRepository: SubscriptionStatusRepository
    private lateinit var mockDbSyncService: StateMachineDatabaseSyncService
    private lateinit var mockPersistentState: PersistentState

    companion object {
        /** Time (ms) to wait after constructing a machine for its IO-dispatched init to complete. */
        private const val MACHINE_INIT_WAIT_MS = 300L
        /** Time (ms) to wait for `scope.launch { }` side-effects (deactivateRpn, processRpnPurchase). */
        private const val SIDE_EFFECT_WAIT_MS = 500L

        private const val STD_PRODUCT  = "standard.tier"
        private const val INAPP_2YRS   = "proxy-yearly-2"
        private const val INAPP_ONETIME = "onetime.tier"
        private const val SUBS_MONTHLY  = "proxy-monthly"
    }

    // =========================================================================
    // setUp / tearDown
    // =========================================================================

    @Before
    fun setUp() {
        try { stopKoin() } catch (_: Exception) { /* ignore Koin wasn't started */ }

        mockRepository      = mockk(relaxed = true)
        mockDbSyncService   = mockk(relaxed = true)
        mockPersistentState = mockk(relaxed = true)

        // Logger.logLevel falls back gracefully if PersistentState is unavailable,
        // but providing the mock makes log-level reads explicit and avoids noise.
        every { mockPersistentState.goLoggerLevel } returns 5L  // Logger.LoggerLevel.ERROR.id = 5
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.ANTI_CENSORSHIP.id

        // Default: empty DB init restores nothing, machine settles at Initial.
        coEvery { mockDbSyncService.loadStateFromDatabase() }                   returns null
        coEvery { mockDbSyncService.recordHistoryOnly(any(), any(), any(), any()) } just Runs
        coEvery { mockDbSyncService.savePurchaseDetail(any()) }                 returns 1L
        coEvery { mockDbSyncService.performSystemCheck() }                      returns null
        coEvery { mockDbSyncService.savePurchaseFailureHistory(any(), any()) }  just Runs
        coEvery { mockDbSyncService.saveUserCancelledPurchaseHistory(any()) }   just Runs

        coEvery { mockRepository.upsert(any()) }                     returns 1L
        coEvery { mockRepository.insert(any()) }                     returns 1L
        coEvery { mockRepository.getCurrentSubscription() }          returns null
        coEvery { mockRepository.getByPurchaseToken(any()) }         returns null
        coEvery { mockRepository.getSubscriptionsByStates(any()) }   returns emptyList()
        coEvery { mockRepository.getSubscriptionsByStatesRaw(any()) } returns emptyList()

        // RpnProxyManager is a Kotlin object, must be mocked with mockkObject.
        mockkObject(RpnProxyManager)
        every { RpnProxyManager.rpnMode() } returns RpnProxyManager.RpnMode.ANTI_CENSORSHIP
        coEvery { RpnProxyManager.getSessionTokenFromPayload(any()) } returns ""
        coEvery { RpnProxyManager.activateRpn(any(), any()) }        just Runs
        coEvery { RpnProxyManager.deactivateRpn(any()) }             just Runs
        coEvery { RpnProxyManager.processRpnPurchase(any(), any()) } returns true
        coEvery { RpnProxyManager.processRpnPurchase(any(), any(), any()) } returns true

        startKoin {
            modules(module {
                single<SubscriptionStatusRepository>    { mockRepository }
                single<StateMachineDatabaseSyncService> { mockDbSyncService }
                single<PersistentState>                 { mockPersistentState }
            })
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        unmockkAll()
        clearAllMocks()
    }

    // =========================================================================
    // 1. SubscriptionState property tests (pure unit — no Koin / machine needed)
    // =========================================================================

    @Test fun `Active isActive is true`()  { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Active.isActive) }
    @Test fun `Grace isActive is true`()   { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Grace.isActive) }
    @Test fun `Expired isActive is false`(){ assertFalse(SubscriptionStateMachineV2.SubscriptionState.Expired.isActive) }
    @Test fun `Revoked isActive is false`(){ assertFalse(SubscriptionStateMachineV2.SubscriptionState.Revoked.isActive) }
    @Test fun `Cancelled isActive is false`(){ assertFalse(SubscriptionStateMachineV2.SubscriptionState.Cancelled.isActive) }

    @Test fun `Active hasValidSubscription is true`()    { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Active.hasValidSubscription) }
    @Test fun `Grace hasValidSubscription is true`()     { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Grace.hasValidSubscription) }
    @Test fun `Cancelled hasValidSubscription is true`() { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Cancelled.hasValidSubscription) }
    @Test fun `OnHold hasValidSubscription is true`()    { assertTrue(SubscriptionStateMachineV2.SubscriptionState.OnHold.hasValidSubscription) }
    @Test fun `Paused hasValidSubscription is true`()    { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Paused.hasValidSubscription) }
    @Test fun `Expired hasValidSubscription is false`()  { assertFalse(SubscriptionStateMachineV2.SubscriptionState.Expired.hasValidSubscription) }
    @Test fun `Revoked hasValidSubscription is false`()  { assertFalse(SubscriptionStateMachineV2.SubscriptionState.Revoked.hasValidSubscription) }
    @Test fun `Initial hasValidSubscription is false`()  { assertFalse(SubscriptionStateMachineV2.SubscriptionState.Initial.hasValidSubscription) }

    @Test fun `Initial canMakePurchase is true`()  { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Initial.canMakePurchase) }
    @Test fun `Expired canMakePurchase is true`()  { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Expired.canMakePurchase) }
    @Test fun `Revoked canMakePurchase is true`()  { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Revoked.canMakePurchase) }
    @Test fun `Active canMakePurchase is false`()  { assertFalse(SubscriptionStateMachineV2.SubscriptionState.Active.canMakePurchase) }
    @Test fun `Grace canMakePurchase is false`()   { assertFalse(SubscriptionStateMachineV2.SubscriptionState.Grace.canMakePurchase) }
    @Test fun `PurchaseInitiated canMakePurchase is false`() {
        assertFalse(SubscriptionStateMachineV2.SubscriptionState.PurchaseInitiated.canMakePurchase)
    }

    @Test fun `Cancelled isCancelled is true`()    { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Cancelled.isCancelled) }
    @Test fun `Active isCancelled is false`()      { assertFalse(SubscriptionStateMachineV2.SubscriptionState.Active.isCancelled) }
    @Test fun `Expired isExpired is true`()        { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Expired.isExpired) }
    @Test fun `Active isExpired is false`()        { assertFalse(SubscriptionStateMachineV2.SubscriptionState.Active.isExpired) }
    @Test fun `Revoked isRevoked is true`()        { assertTrue(SubscriptionStateMachineV2.SubscriptionState.Revoked.isRevoked) }
    @Test fun `Active isRevoked is false`()        { assertFalse(SubscriptionStateMachineV2.SubscriptionState.Active.isRevoked) }

    // =========================================================================
    // 2. Machine initialization / handleSystemCheckAndDatabaseRestoration
    // =========================================================================

    @Test
    fun `startPurchase enters PurchaseInitiated from PurchasePending and rejects duplicate starts`() = runBlocking {
        val machine = createMachine()
        machine.completePurchase(makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-start-purchase"))
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, machine.currentMachineState())

        assertTrue(machine.startPurchase())
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchaseInitiated, machine.currentMachineState())
        assertFalse(machine.startPurchase())
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchaseInitiated, machine.currentMachineState())
    }

    @Test
    fun `machine is Initial after init when DB is empty`() {
        val machine = createMachine()
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Initial, machine.currentMachineState())
    }

    @Test
    fun `init with Active DB state restores Active in memory - no DB write`() {
        val sub  = makeActiveSub()
        coEvery { mockDbSyncService.loadStateFromDatabase() } returns makeDatabaseStateInfo(sub, SubscriptionStateMachineV2.SubscriptionState.Active)
        coEvery { mockRepository.getCurrentSubscription() }          returns sub
        coEvery { mockRepository.getByPurchaseToken(sub.purchaseToken) } returns sub

        val machine = createMachine()

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        // Restoration is memory-only — upsert must NOT be called
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `init with Expired DB state restores Expired in memory - no DB write`() {
        val sub = makeActiveSub().also {
            it.status       = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            it.billingExpiry = System.currentTimeMillis() - 1_000L
        }
        coEvery { mockDbSyncService.loadStateFromDatabase() } returns makeDatabaseStateInfo(sub, SubscriptionStateMachineV2.SubscriptionState.Expired)
        coEvery { mockRepository.getCurrentSubscription() } returns sub

        val machine = createMachine()

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `init with Revoked DB state restores Revoked in memory - no DB write`() {
        val sub = makeActiveSub().also {
            it.status = SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
        }
        coEvery { mockDbSyncService.loadStateFromDatabase() } returns makeDatabaseStateInfo(sub, SubscriptionStateMachineV2.SubscriptionState.Revoked)
        coEvery { mockRepository.getCurrentSubscription() } returns sub

        val machine = createMachine()

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Revoked, machine.currentMachineState())
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `init with Cancelled SUBS DB state and future expiry restores Cancelled in memory`() {
        val sub = makeActiveSub().also {
            it.status       = SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
            it.billingExpiry = System.currentTimeMillis() + 7 * 24 * 60 * 60 * 1000L
        }
        coEvery { mockDbSyncService.loadStateFromDatabase() } returns makeDatabaseStateInfo(sub, SubscriptionStateMachineV2.SubscriptionState.Cancelled)
        coEvery { mockRepository.getCurrentSubscription() }          returns sub
        coEvery { mockRepository.getByPurchaseToken(sub.purchaseToken) } returns sub

        val machine = createMachine()

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Cancelled, machine.currentMachineState())
        // DB status must NOT be overwritten during memory-only restoration
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `init with Cancelled SUBS DB state and past billingExpiry remains Cancelled`() {
        // A local SUBS estimate cannot override Play's entitlement state.
        val sub = makeActiveSub().also {
            it.status       = SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
            it.billingExpiry = System.currentTimeMillis() - 1_000L
        }
        coEvery { mockDbSyncService.loadStateFromDatabase() } returns makeDatabaseStateInfo(sub, SubscriptionStateMachineV2.SubscriptionState.Cancelled)
        coEvery { mockRepository.getCurrentSubscription() }          returns sub
        coEvery { mockRepository.getByPurchaseToken(sub.purchaseToken) } returns sub

        val machine = createMachine()

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Cancelled, machine.currentMachineState())
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `init with billingExpiry=0 and Expired DB recommendedState stays Expired`() {
        // When the DB row is Expired, respect that regardless of billingExpiry.
        // Expired+0 was previously resurrected to Active; now it stays Expired.
        val sub = makeActiveSub().also {
            it.status       = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
            it.billingExpiry = 0L  // expiry unknown
        }
        coEvery { mockDbSyncService.loadStateFromDatabase() } returns makeDatabaseStateInfo(sub, SubscriptionStateMachineV2.SubscriptionState.Expired)
        coEvery { mockRepository.getCurrentSubscription() }          returns sub
        coEvery { mockRepository.getByPurchaseToken(sub.purchaseToken) } returns sub

        val machine = createMachine()

        // Expired stays Expired — Play reconcile will correct if needed
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
    }

    // =========================================================================
    // 3. paymentSuccessful — handlePaymentSuccessful
    // =========================================================================

    @Test
    fun `paymentSuccessful from Initial transitions to Active and upserts DB`() = runBlocking {
        val machine = createMachine()
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Initial, machine.currentMachineState())

        val pd = makePurchaseDetail(STD_PRODUCT)
        machine.paymentSuccessful(pd)
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        coVerify(atLeast = 1) { mockRepository.upsert(any()) }
    }

    @Test
    fun `paymentSuccessful dedup guard - same token, expiry, status - is no-op`() = runBlocking {
        val machine = createMachine()
        val expiry  = System.currentTimeMillis() + 30 * 24 * 60 * 60 * 1000L
        val token   = "tok-dedup"
        val pd      = makePurchaseDetail(STD_PRODUCT, purchaseToken = token, expiryTime = expiry)

        // Existing ACTIVE row with every dedup field matching
        val existing = makeActiveSub(purchaseToken = token).also {
            it.billingExpiry    = expiry
            it.productId        = pd.productId
            it.planId           = pd.planId
            it.productTitle     = pd.productTitle
            it.developerPayload = pd.payload
            it.status           = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns existing
        coEvery { mockRepository.getCurrentSubscription() }  returns existing

        machine.paymentSuccessful(pd)
        delay(100)

        // All fields already current → no DB write, and dedup refresh preserves manual RPN stop
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        coVerify(timeout = SIDE_EFFECT_WAIT_MS) { RpnProxyManager.processRpnPurchase(any(), any(), false) }
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    @Test
    fun `paymentSuccessful guard bypassed when isAutoRenewing=true within 5 min window (genuine resubscription)`() = runBlocking {
        val machine = createMachine()
        val oldToken = "tok-old"
        val newToken = "tok-resubscribe"
        // isAutoRenewing=true: Play has re-enabled auto-renewal — genuine resubscription
        val pd      = makePurchaseDetail(STD_PRODUCT, purchaseToken = newToken, isAutoRenewing = true)

        // DB row shows CANCELLED just 1 minute ago — within the 5-minute guard window
        val existing = makeActiveSub(purchaseToken = oldToken).also {
            it.status        = SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
            it.lastUpdatedTs = System.currentTimeMillis() - 60_000L
        }
        coEvery { mockRepository.getByPurchaseToken(newToken) } returns null
        coEvery { mockRepository.getCurrentSubscription() }  returns existing

        machine.paymentSuccessful(pd)
        delay(100)

        // Guard bypassed for DIFFERENT token — DB must be updated to ACTIVE
        coVerify(atLeast = 1) {
            mockRepository.upsert(match {
                it.status == SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id && it.purchaseToken == newToken
            })
        }
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    @Test
    fun `paymentSuccessful LOCAL_CANCEL_REVOKE_GUARD prevents DB write when token CANCELLED within 5 min and still not auto-renewing`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-guard-cancel"
        // isAutoRenewing=false: subscription is still canceled — guard should protect
        val pd      = makePurchaseDetail(STD_PRODUCT, purchaseToken = token, isAutoRenewing = false)

        // DB row shows CANCELLED just 1 minute ago — within the 5-minute guard
        val existing = makeActiveSub(purchaseToken = token).also {
            it.status       = SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
            it.lastUpdatedTs = System.currentTimeMillis() - 60_000L
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns existing
        coEvery { mockRepository.getCurrentSubscription() }  returns existing

        machine.paymentSuccessful(pd)
        delay(100)

        // Guard fires — no DB upsert; state still transitions to Active in memory
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    @Test
    fun `paymentSuccessful LOCAL_CANCEL_REVOKE_GUARD prevents DB write when token REVOKED within 5 min`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-guard-revoke"
        // isAutoRenewing=false: revoked tokens are never auto-renewing
        val pd      = makePurchaseDetail(STD_PRODUCT, purchaseToken = token, isAutoRenewing = false)

        val existing = makeActiveSub(purchaseToken = token).also {
            it.status       = SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
            it.lastUpdatedTs = System.currentTimeMillis() - 120_000L  // 2 minutes ago
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns existing
        coEvery { mockRepository.getCurrentSubscription() }  returns existing

        machine.paymentSuccessful(pd)
        delay(100)

        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `paymentSuccessful allows DB write when CANCELLED token is older than 5 min guard`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-guard-old"
        val pd      = makePurchaseDetail(STD_PRODUCT, purchaseToken = token)

        // Updated 10 minutes ago — OUTSIDE the 5-minute guard window
        val existing = makeActiveSub(purchaseToken = token).also {
            it.status       = SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
            it.lastUpdatedTs = System.currentTimeMillis() - 10 * 60_000L
            // All other dedup fields differ from pd so dedup guard won't fire
            it.productTitle  = "OldTitle"
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns existing
        coEvery { mockRepository.getCurrentSubscription() }  returns existing

        machine.paymentSuccessful(pd)
        delay(100)

        // Guard window expired — DB write should happen
        coVerify(atLeast = 1) { mockRepository.upsert(any()) }
    }

    @Test
    fun `paymentSuccessful plan change marks old token EXPIRED and saves new token`() = runBlocking {
        val machine  = createMachine()
        val oldToken = "tok-old-plan"
        val newToken = "tok-new-plan"
        val expiry   = System.currentTimeMillis() + 30 * 24 * 60 * 60 * 1000L

        // Current DB subscription: ACTIVE with the old token
        val existingActive = makeActiveSub(purchaseToken = oldToken, productId = STD_PRODUCT)
        coEvery { mockRepository.getByPurchaseToken(newToken) } returns null
        coEvery { mockRepository.getByPurchaseToken(oldToken) } returns null
        coEvery { mockRepository.getCurrentSubscription() }     returns existingActive

        val newPd = makePurchaseDetail(SUBS_MONTHLY, purchaseToken = newToken, expiryTime = expiry)
        machine.paymentSuccessful(newPd)
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())

        // Old token must be marked EXPIRED (plan-change expiry)
        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == oldToken &&
                it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        }
        // New token must be saved as ACTIVE
        coVerify {
            mockRepository.upsert(match {
                it.productId == SUBS_MONTHLY &&
                it.status == SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
            })
        }
    }

    @Test
    fun `paymentSuccessful launches processRpnPurchase`() = runBlocking {
        val machine = createMachine()
        val pd = makePurchaseDetail(STD_PRODUCT)

        machine.paymentSuccessful(pd)
        Thread.sleep(SIDE_EFFECT_WAIT_MS)  // Wait for scope.launch (IO) side-effect

        coVerify { RpnProxyManager.processRpnPurchase(any(), any()) }
    }

    @Test
    fun `paymentSuccessful leaves state unchanged when purchase row cannot be persisted`() = runBlocking {
        val machine = createMachine()
        coEvery { mockRepository.getByPurchaseToken(any()) } returns null
        coEvery { mockRepository.getCurrentSubscription() } returns null
        coEvery { mockRepository.upsert(any()) } returns 0L

        machine.paymentSuccessful(makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-write-fails"))
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Initial, machine.currentMachineState())
    }

    @Test
    fun `INAPP entitlement refresh updates only the older row when another purchase is current`() = runBlocking {
        val machine = createMachine()
        val current = makeActiveSub(purchaseToken = "tok-current")
        val older = makeActiveSub(purchaseToken = "tok-older", productId = INAPP_ONETIME).apply {
            id = 2
            lastUpdatedTs = current.lastUpdatedTs - 1000L
        }
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(current))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.Active)
        coEvery { mockRepository.getByPurchaseToken(older.purchaseToken) } returns older
        val saved = slot<SubscriptionStatus>()
        coEvery { mockRepository.updatePreservingTimestamp(capture(saved)) } returns 1
        val refreshed = makePurchaseDetail(
            older.productId,
            purchaseToken = older.purchaseToken,
            expiryTime = older.billingExpiry + 1000L,
            isAutoRenewing = false,
            payload = "new-payload"
        )

        machine.refreshReconciledInAppPurchase(refreshed)

        assertEquals(current.purchaseToken, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        assertEquals(older.id, saved.captured.id)
        assertEquals(older.lastUpdatedTs, saved.captured.lastUpdatedTs)
        assertEquals(refreshed.payload, saved.captured.developerPayload)
        assertEquals(refreshed.expiryTime, saved.captured.billingExpiry)
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        coVerify(exactly = 0) { RpnProxyManager.processRpnPurchase(any(), any()) }
    }

    @Test
    fun `INAPP entitlement refresh for the current row still processes payment success`() = runBlocking {
        val machine = createMachine()
        val current = makeActiveSub(purchaseToken = "tok-current", productId = INAPP_ONETIME)
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(current))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.Active)
        coEvery { mockRepository.getByPurchaseToken(current.purchaseToken) } returns current
        val refreshed = makePurchaseDetail(
            current.productId,
            purchaseToken = current.purchaseToken,
            isAutoRenewing = false,
            payload = "new-payload"
        )

        machine.refreshReconciledInAppPurchase(
            refreshed, SubscriptionStateMachineV2.InAppRowVersion(current), current.developerPayload
        )

        assertEquals(refreshed.payload, machine.getSubscriptionData()?.subscriptionStatus?.developerPayload)
        coVerify { mockRepository.upsert(match { it.id == current.id }) }
        coVerify(timeout = SIDE_EFFECT_WAIT_MS) { RpnProxyManager.processRpnPurchase(any(), any()) }
    }

    @Test
    fun `INAPP refresh stays row-only during initiated checkout even for the previous current token`() = runBlocking {
        val machine = createMachine()
        val previous = makeActiveSub(purchaseToken = "tok-previous", productId = INAPP_ONETIME)
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(previous))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.PurchaseInitiated)
        coEvery { mockRepository.getByPurchaseToken(previous.purchaseToken) } returns previous
        coEvery { mockRepository.updatePreservingTimestamp(any()) } returns 1

        machine.refreshReconciledInAppPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = previous.purchaseToken))

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchaseInitiated, machine.currentMachineState())
        coVerify { mockRepository.updatePreservingTimestamp(match { it.id == previous.id }) }
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        coVerify(exactly = 0) { RpnProxyManager.processRpnPurchase(any(), any()) }
    }

    @Test
    fun `unrelated INAPP refresh cannot complete pending checkout`() = runBlocking {
        val machine = createMachine()
        val pending = makeActiveSub(purchaseToken = "tok-pending", productId = INAPP_ONETIME)
        val older = makeActiveSub(purchaseToken = "tok-older", productId = INAPP_ONETIME).apply { id = 2 }
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(pending))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.PurchasePending)
        coEvery { mockRepository.getByPurchaseToken(older.purchaseToken) } returns older
        coEvery { mockRepository.updatePreservingTimestamp(any()) } returns 1

        machine.refreshReconciledInAppPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = older.purchaseToken))

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, machine.currentMachineState())
        assertEquals(pending.purchaseToken, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify { mockRepository.updatePreservingTimestamp(match { it.id == older.id }) }
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        coVerify(exactly = 0) { RpnProxyManager.processRpnPurchase(any(), any()) }
    }

    @Test
    fun `pending checkout own INAPP result still completes payment`() = runBlocking {
        val machine = createMachine()
        val pending = makeActiveSub(purchaseToken = "tok-pending", productId = INAPP_ONETIME)
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(pending))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.PurchasePending)
        coEvery { mockRepository.getByPurchaseToken(pending.purchaseToken) } returns pending

        machine.refreshReconciledInAppPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = pending.purchaseToken))

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        coVerify { mockRepository.upsert(match { it.id == pending.id }) }
    }

    @Test
    fun `INAPP refresh still recovers when no checkout is in progress`() = runBlocking {
        val machine = createMachine()
        val restored = makeActiveSub(purchaseToken = "tok-restored", productId = INAPP_ONETIME)
        coEvery { mockRepository.getByPurchaseToken(restored.purchaseToken) } returns restored

        machine.refreshReconciledInAppPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = restored.purchaseToken))

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        assertEquals(restored.purchaseToken, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify { mockRepository.upsert(any()) }
    }

    @Test
    fun `INAPP snapshot refresh rejects changed payload version or mismatching captured payload`() = runBlocking {
        for (change in listOf("payload", "version", "captured-payload")) {
            val machine = createMachine()
            val row = makeActiveSub(purchaseToken = "tok-$change", productId = INAPP_ONETIME)
            val snapshot = SubscriptionStateMachineV2.InAppRowVersion(row)
            val payload = row.developerPayload
            when (change) {
                "payload" -> row.developerPayload = "concurrent-payload"
                "version" -> row.billingExpiry += 86_400_000L
            }
            machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(row))
            machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.Active)
            coEvery { mockRepository.getByPurchaseToken(row.purchaseToken) } returns row
            val refreshed = makePurchaseDetail(INAPP_ONETIME, purchaseToken = row.purchaseToken, payload = "stale-response")

            machine.refreshReconciledInAppPurchase(refreshed, snapshot,
                if (change == "captured-payload") "wrong-payload" else payload)

            assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
            assertEquals(row.developerPayload, machine.getSubscriptionData()?.subscriptionStatus?.developerPayload)
        }
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        coVerify(exactly = 0) { mockRepository.updatePreservingTimestamp(any()) }
        coVerify(exactly = 0) { RpnProxyManager.processRpnPurchase(any(), any()) }
    }

    @Test
    fun `INAPP snapshot refresh preserves row-only updates when version and payload match`() = runBlocking {
        val machine = createMachine()
        val current = makeActiveSub(purchaseToken = "tok-current", productId = STD_PRODUCT)
        val older = makeActiveSub(purchaseToken = "tok-older", productId = INAPP_ONETIME).apply { id = 2 }
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(current))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.Active)
        coEvery { mockRepository.getByPurchaseToken(older.purchaseToken) } returns older
        coEvery { mockRepository.updatePreservingTimestamp(any()) } returns 1

        machine.refreshReconciledInAppPurchase(
            makePurchaseDetail(INAPP_ONETIME, purchaseToken = older.purchaseToken, payload = "new-payload"),
            SubscriptionStateMachineV2.InAppRowVersion(older), older.developerPayload
        )

        coVerify { mockRepository.updatePreservingTimestamp(match { it.id == older.id && it.developerPayload == "new-payload" }) }
        assertEquals(current.purchaseToken, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
    }

    @Test
    fun `older INAPP refresh cannot complete another token's server acknowledgement`() = runBlocking {
        val machine = createMachine()
        val pending = makeActiveSub(purchaseToken = "tok-pending", productId = INAPP_ONETIME).apply {
            status = SubscriptionStatus.SubscriptionState.STATE_ACK_PENDING.id
        }
        val older = makeActiveSub(purchaseToken = "tok-older", productId = INAPP_ONETIME).apply { id = 2 }
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(pending))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.ServerAckPending)
        coEvery { mockRepository.getByPurchaseToken(older.purchaseToken) } returns older
        coEvery { mockRepository.updatePreservingTimestamp(any()) } returns 1

        machine.refreshReconciledInAppPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = older.purchaseToken))

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.ServerAckPending, machine.currentMachineState())
        assertEquals(pending.purchaseToken, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify { mockRepository.updatePreservingTimestamp(match { it.id == older.id }) }
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        coVerify(exactly = 0) { RpnProxyManager.processRpnPurchase(any(), any()) }
    }

    @Test
    fun `INAPP refresh can complete the pending token's server acknowledgement`() = runBlocking {
        val machine = createMachine()
        val pending = makeActiveSub(purchaseToken = "tok-pending", productId = INAPP_ONETIME).apply {
            status = SubscriptionStatus.SubscriptionState.STATE_ACK_PENDING.id
        }
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(pending))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.ServerAckPending)
        coEvery { mockRepository.getByPurchaseToken(pending.purchaseToken) } returns pending

        machine.refreshReconciledInAppPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = pending.purchaseToken))

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        coVerify { mockRepository.upsert(match { it.id == pending.id }) }
        coVerify(timeout = SIDE_EFFECT_WAIT_MS) { RpnProxyManager.processRpnPurchase(any(), any()) }
    }

    @Test
    fun `linked reactivation cannot replace a valid purchase or a pending acknowledgement`() = runBlocking {
        for (state in listOf(
            SubscriptionStateMachineV2.SubscriptionState.Active,
            SubscriptionStateMachineV2.SubscriptionState.ServerAckPending
        )) {
            val machine = createMachine()
            val current = makeActiveSub(purchaseToken = "tok-current")
            machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(current))
            machine.stateMachine.directTransitionTo(state)

            assertFalse(machine.reactivateLinkedPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = "tok-linked")))

            assertEquals(state, machine.currentMachineState())
            assertEquals(current.purchaseToken, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        }
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        coVerify(exactly = 0) { RpnProxyManager.activateRpn(any(), any()) }
    }

    @Test
    fun `linked reactivation accepts a current INAPP row whose finite billing window ended`() = runBlocking {
        val machine = createMachine()
        val current = makeActiveSub(purchaseToken = "tok-expired-current", productId = INAPP_ONETIME).apply {
            billingExpiry = System.currentTimeMillis() - 1000L
        }
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(current))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.Active)

        assertTrue(machine.reactivateLinkedPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = "tok-linked")))

        assertEquals("tok-linked", machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify { RpnProxyManager.activateRpn(match { it.purchaseToken == "tok-linked" }, any()) }
    }

    @Test
    fun `expired INAPP recovery still protects server acknowledgement pending`() = runBlocking {
        val machine = createMachine()
        val current = makeActiveSub(purchaseToken = "tok-pending", productId = INAPP_ONETIME).apply {
            billingExpiry = System.currentTimeMillis() - 1000L
        }
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(current))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.ServerAckPending)

        assertFalse(machine.reactivateLinkedPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = "tok-linked")))

        assertEquals(current.purchaseToken, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify(exactly = 0) { RpnProxyManager.activateRpn(any(), any()) }
    }

    @Test
    fun `linked billing window expiry is finite positive INAPP expiry at or before now`() {
        val now = System.currentTimeMillis()
        val current = makeActiveSub(productId = INAPP_ONETIME)
        for (expiry in listOf(0L, -1L, Long.MAX_VALUE, now + 1L)) {
            current.billingExpiry = expiry
            assertFalse(SubscriptionStateMachineV2.hasExpiredInAppBillingWindow(current, now))
        }
        for (expiry in listOf(now, now - 1L)) {
            current.billingExpiry = expiry
            assertTrue(SubscriptionStateMachineV2.hasExpiredInAppBillingWindow(current, now))
        }
        current.productId = STD_PRODUCT
        assertFalse(SubscriptionStateMachineV2.hasExpiredInAppBillingWindow(current, now))
        assertFalse(SubscriptionStateMachineV2.hasExpiredInAppBillingWindow(null, now))
    }

    @Test
    fun `linked reactivation still activates when no valid purchase is current`() = runBlocking {
        val machine = createMachine()

        assertTrue(machine.reactivateLinkedPurchase(makePurchaseDetail(INAPP_ONETIME, purchaseToken = "tok-linked")))

        assertEquals("tok-linked", machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify { RpnProxyManager.activateRpn(match { it.purchaseToken == "tok-linked" }, any()) }
    }

    // =========================================================================
    // 4. reconcileWithPlayBilling — SUBS
    // =========================================================================

    @Test
    fun `reconcile empty SUBS snapshot expires stale SUBS rows`() = runBlocking {
        val machine  = createMachine()
        val staleSub = makeActiveSub(purchaseToken = "tok-stale", productId = STD_PRODUCT).also {
            it.lastUpdatedTs = System.currentTimeMillis() - 2 * 24 * 60 * 60 * 1000L
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(staleSub)

        machine.reconcileWithPlayBilling(
            purchases = emptyList(),
            queriedProductType = BillingClient.ProductType.SUBS
        )

        coVerify {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id })
        }
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
    }

    @Test
    fun `reconcile empty SUBS snapshot preserves recently-active rows`() = runBlocking {
        val machine    = createMachine()
        val recentSub  = makeActiveSub(purchaseToken = "tok-recent", productId = STD_PRODUCT).also {
            it.lastUpdatedTs = System.currentTimeMillis() - 10 * 60 * 1000L
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(recentSub)

        machine.reconcileWithPlayBilling(
            purchases = emptyList(),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        // Fresh-row guard: a row updated within 24h (paid minutes ago) must not be
        // expired by a transient empty Play snapshot (field bug: paid 22:38,
        // expired 22:56).
        coVerify(exactly = 0) {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id })
        }
        assertEquals(
            SubscriptionStateMachineV2.SubscriptionState.Active,
            machine.currentMachineState()
        )
    }

    @Test
    fun `reconcile empty INAPP snapshot is a no-op`() = runBlocking {
        val machine = createMachine()

        machine.reconcileWithPlayBilling(
            purchases = emptyList(),
            queriedProductType = BillingClient.ProductType.INAPP
        )

        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Initial, machine.currentMachineState())
    }

    @Test
    fun `active purchase snapshot propagates database read failures`() = runBlocking {
        val machine = createMachine()
        coEvery { mockRepository.getSubscriptionsByStatesRaw(any()) } throws
            IllegalStateException("database read failed")

        val error = runCatching { machine.getActiveSubsPurchase() }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
    }

    @Test
    fun `reconcile active SUBS (acknowledged, autoRenewing) transitions machine to Active`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-active-subs"
        val expiry  = System.currentTimeMillis() + 30 * 24 * 60 * 60 * 1000L

        val purchase = makeMockPurchase(
            productId      = STD_PRODUCT,
            purchaseToken  = token,
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = true
        )
        coEvery { mockRepository.getByPurchaseToken(token) }     returns null
        coEvery { mockRepository.getCurrentSubscription() }      returns null
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        machine.reconcileWithPlayBilling(
            purchases         = listOf(purchase),
            purchaseExpiryMap = mapOf(token to expiry),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    @Test
    fun `reconcile SUBS with isAutoRenewing=false retains Cancelled machine and DB state`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-cancelled-subs"
        val expiry  = System.currentTimeMillis() + 10 * 24 * 60 * 60 * 1000L

        val purchase = makeMockPurchase(
            productId      = STD_PRODUCT,
            purchaseToken  = token,
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = false  // cancelled but still in billing period
        )
        val existingRow = makeActiveSub(purchaseToken = token)
        coEvery { mockRepository.getByPurchaseToken(token) }       returns existingRow
        coEvery { mockRepository.getCurrentSubscription() }        returns existingRow
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        machine.reconcileWithPlayBilling(
            purchases         = listOf(purchase),
            purchaseExpiryMap = mapOf(token to expiry),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Cancelled, machine.currentMachineState())
        // DB row updated to CANCELLED
        coVerify {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id })
        }
    }

    @Test
    fun `reconcile SUBS PENDING purchase maps machine to PurchasePending`() = runBlocking {
        val machine  = createMachine()
        val purchase = makeMockPurchase(
            productId      = STD_PRODUCT,
            purchaseToken  = "tok-pending",
            purchaseState  = Purchase.PurchaseState.PENDING,
            isAcknowledged = false,
            isAutoRenewing = false
        )
        coEvery { mockRepository.getByPurchaseToken(any()) }       returns null
        coEvery { mockRepository.getCurrentSubscription() }        returns null
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        machine.reconcileWithPlayBilling(
            purchases          = listOf(purchase),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        // PENDING → PurchaseCompleted event → PurchasePending state
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, machine.currentMachineState())
    }

    @Test
    fun `reconcile SUBS PURCHASED but unacknowledged maps to PurchasePending`() = runBlocking {
        val machine  = createMachine()
        val purchase = makeMockPurchase(
            productId      = STD_PRODUCT,
            purchaseToken  = "tok-unack",
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = false,  // not yet acknowledged
            isAutoRenewing = true
        )
        coEvery { mockRepository.getByPurchaseToken(any()) }       returns null
        coEvery { mockRepository.getCurrentSubscription() }        returns null
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        machine.reconcileWithPlayBilling(
            purchases          = listOf(purchase),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, machine.currentMachineState())
    }

    @Test
    fun `reconcile already-Active same token and expiry is a fast-path no-op on second call`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-same"
        val expiry  = System.currentTimeMillis() + 30 * 24 * 60 * 60 * 1000L

        val purchase = makeMockPurchase(
            productId      = STD_PRODUCT,
            purchaseToken  = token,
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = true
        )
        coEvery { mockRepository.getByPurchaseToken(token) }       returns null
        coEvery { mockRepository.getCurrentSubscription() }        returns null
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        // First reconcile: activates the subscription
        machine.reconcileWithPlayBilling(
            purchases         = listOf(purchase),
            purchaseExpiryMap = mapOf(token to expiry),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())

        // Second reconcile: same token + same expiry → fast-path skip
        val savedRow = makeActiveSub(purchaseToken = token).also { it.billingExpiry = expiry }
        coEvery { mockRepository.getByPurchaseToken(token) }       returns savedRow
        coEvery { mockRepository.getCurrentSubscription() }        returns savedRow
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()
        clearMocks(mockRepository, answers = false)
        coEvery { mockRepository.upsert(any()) }               returns 1L
        coEvery { mockRepository.getByPurchaseToken(token) }   returns savedRow
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        machine.reconcileWithPlayBilling(
            purchases         = listOf(purchase),
            purchaseExpiryMap = mapOf(token to expiry),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        // No DB writes on the second (no-op) reconcile
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `reconcile SUBS orphaned token absent from Play snapshot is expired in DB`() = runBlocking {
        val machine   = createMachine()
        val expiry    = System.currentTimeMillis() + 30 * 24 * 60 * 60 * 1000L
        val orphanTok = "tok-orphan"
        val newTok    = "tok-new"

        // DB has an ACTIVE SUBS row with orphanTok — NOT in the Play snapshot.
        // lastUpdatedTs is set beyond the fresh-row guard window so the orphaned
        // expiry is not itself suppressed by the guard under test below.
        val orphanSub = makeActiveSub(purchaseToken = orphanTok, productId = STD_PRODUCT).also {
            it.lastUpdatedTs = System.currentTimeMillis() - 25 * 60 * 60 * 1000L // 25h ago
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(orphanSub)
        coEvery { mockRepository.getByPurchaseToken(newTok) }      returns null
        coEvery { mockRepository.getCurrentSubscription() }        returns null

        val purchase = makeMockPurchase(
            productId      = STD_PRODUCT,
            purchaseToken  = newTok,
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = true
        )

        machine.reconcileWithPlayBilling(
            purchases         = listOf(purchase),
            purchaseExpiryMap = mapOf(newTok to expiry),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        // Orphaned row must be marked EXPIRED
        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == orphanTok &&
                it.status        == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        }
    }

    /**
     * Same fresh-row protection as R6, but for the orphaned-token path (a non-empty
     * Play snapshot that simply omits this row's token) rather than the empty-snapshot
     * path: a row that changed state less than 24h ago must not be expired just
     * because a momentarily incomplete/partial Play response omitted its token.
     */
    @Test
    fun `reconcile SUBS orphaned token freshly-updated row does not expire`() = runBlocking {
        val machine   = createMachine()
        val expiry    = System.currentTimeMillis() + 30 * 24 * 60 * 60 * 1000L
        val orphanTok = "tok-orphan-fresh"
        val newTok    = "tok-new"

        val orphanSub = makeActiveSub(purchaseToken = orphanTok, productId = STD_PRODUCT).also {
            it.lastUpdatedTs = System.currentTimeMillis() - 10 * 60 * 1000L // 10 min ago
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(orphanSub)
        coEvery { mockRepository.getByPurchaseToken(newTok) }      returns null
        coEvery { mockRepository.getCurrentSubscription() }        returns null

        val purchase = makeMockPurchase(
            productId      = STD_PRODUCT,
            purchaseToken  = newTok,
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = true
        )

        machine.reconcileWithPlayBilling(
            purchases         = listOf(purchase),
            purchaseExpiryMap = mapOf(newTok to expiry),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        coVerify(exactly = 0) {
            mockRepository.upsert(match {
                it.purchaseToken == orphanTok &&
                it.status        == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        }
    }


    // =========================================================================
    // 5. reconcileWithPlayBilling — INAPP
    // =========================================================================

    @Test
    fun `reconcile active INAPP purchase not yet expired transitions machine to Active`() = runBlocking {
        val machine      = createMachine()
        val futureExpiry = System.currentTimeMillis() + 2 * 365 * 24 * 60 * 60 * 1000L
        val token        = "tok-inapp-active"

        val purchase = makeMockPurchase(
            productId      = INAPP_2YRS,
            purchaseToken  = token,
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = false  // INAPP: no auto-renewal
        )
        coEvery { mockRepository.getByPurchaseToken(token) }       returns null
        coEvery { mockRepository.getCurrentSubscription() }        returns null
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        machine.reconcileWithPlayBilling(
            purchases         = listOf(purchase),
            purchaseExpiryMap = mapOf(token to futureExpiry),
            queriedProductType = BillingClient.ProductType.INAPP
        )
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    @Test
    fun `reconcile INAPP purchase with past local expiry maps machine to Expired`() = runBlocking {
        val machine     = createMachine()
        val pastExpiry  = System.currentTimeMillis() - 1_000L  // 1 second in the past
        val token       = "tok-inapp-expired"

        val purchase = makeMockPurchase(
            productId      = INAPP_2YRS,
            purchaseToken  = token,
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = false
        )
        coEvery { mockRepository.getByPurchaseToken(any()) }       returns null
        coEvery { mockRepository.getCurrentSubscription() }        returns null
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        machine.reconcileWithPlayBilling(
            purchases         = listOf(purchase),
            purchaseExpiryMap = mapOf(token to pastExpiry),
            queriedProductType = BillingClient.ProductType.INAPP
        )
        delay(100)

        // INAPP: local clock is the sole authority for expiry
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
    }

    @Test
    fun `reconcile INAPP purchase with Long_MAX_VALUE expiry (unknown) maps to Active`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-inapp-unknown-expiry"

        val purchase = makeMockPurchase(
            productId      = INAPP_2YRS,
            purchaseToken  = token,
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = false
        )
        coEvery { mockRepository.getByPurchaseToken(any()) }       returns null
        coEvery { mockRepository.getCurrentSubscription() }        returns null
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        // Long.MAX_VALUE = "expiry not yet computed by Play"
        machine.reconcileWithPlayBilling(
            purchases         = listOf(purchase),
            purchaseExpiryMap = mapOf(token to Long.MAX_VALUE),
            queriedProductType = BillingClient.ProductType.INAPP
        )
        delay(100)

        // hasRealExpiry = false (MAX_VALUE) → not considered expired → Active
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    // =========================================================================
    // 6. expireStaleInAppFromDb
    // =========================================================================

    @Test
    fun `INAPP expiry cannot expire or clamp a row committed after the validated snapshot`() = runBlocking {
        val machine = createMachine()
        val candidate = makeActiveSub(purchaseToken = "tok-candidate", productId = INAPP_ONETIME).apply {
            id = 1
            billingExpiry = System.currentTimeMillis() - 1000L
        }
        val newlyCommitted = makeActiveSub(purchaseToken = "tok-new", productId = INAPP_ONETIME).apply {
            id = 2
            billingExpiry = System.currentTimeMillis() + 86_400_000L
        }
        val originalExpiry = newlyCommitted.billingExpiry
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(candidate, newlyCommitted)

        machine.expireStaleInAppFromDb(emptySet(), candidateRowVersions = mapOf(candidate.id to SubscriptionStateMachineV2.InAppRowVersion(candidate)))

        coVerify { mockRepository.upsert(match { it.id == candidate.id }) }
        coVerify(exactly = 0) { mockRepository.upsert(match { it.id == newlyCommitted.id }) }
        assertEquals(originalExpiry, newlyCommitted.billingExpiry)
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id, newlyCommitted.status)
    }

    @Test
    fun `INAPP expiry defers changed rows including refreshes preserving lastUpdatedTs`() = runBlocking {
        val machine = createMachine()
        val changed = makeActiveSub(purchaseToken = "tok-changed", productId = INAPP_ONETIME).apply { id = 1 }
        val unchanged = makeActiveSub(purchaseToken = "tok-stale", productId = INAPP_ONETIME).apply { id = 2 }
        val versions = listOf(changed, unchanged).associate { it.id to SubscriptionStateMachineV2.InAppRowVersion(it) }
        val originalTimestamp = changed.lastUpdatedTs
        changed.developerPayload = "new-payload"
        changed.billingExpiry += 86_400_000L
        val refreshedExpiry = changed.billingExpiry
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(changed, unchanged)

        machine.expireStaleInAppFromDb(setOf("tok-other"), candidateRowVersions = versions)

        coVerify(exactly = 0) { mockRepository.upsert(match { it.id == changed.id }) }
        coVerify { mockRepository.upsert(match { it.id == unchanged.id && it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id }) }
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id, changed.status)
        assertEquals(refreshedExpiry, changed.billingExpiry)
        assertEquals(originalTimestamp, changed.lastUpdatedTs)
    }

    @Test
    fun `retry preserved INAPP row is not a valid fallback after expiring current purchase`() = runBlocking {
        for (expiry in listOf(0L, System.currentTimeMillis() - 1000L, System.currentTimeMillis() + 86_400_000L)) {
            val machine = createMachine()
            val uncertain = makeActiveSub(purchaseToken = "tok-uncertain", productId = INAPP_ONETIME).apply {
                id = 2
                billingExpiry = expiry
            }
            val current = makeActiveSub(purchaseToken = "tok-expired", productId = INAPP_ONETIME)
            machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(current))
            machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.Active)
            coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(uncertain, current)
            val versions = listOf(uncertain, current).associate { it.id to SubscriptionStateMachineV2.InAppRowVersion(it) }

            machine.expireStaleInAppFromDb(emptySet(), setOf(uncertain.id), versions)

            assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
            assertEquals(current.purchaseToken, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
            assertEquals(SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id, uncertain.status)
            assertEquals(expiry, uncertain.billingExpiry)
        }
        coVerify(exactly = 0) { mockRepository.upsert(match { it.id == 2 }) }
        coVerify(exactly = 0) { RpnProxyManager.activateRpn(match { it.purchaseToken == "tok-uncertain" }, any()) }
    }

    @Test
    fun `server confirmed INAPP row qualifies as fallback despite past local billing expiry`() = runBlocking {
        val machine = createMachine()
        val confirmed = makeActiveSub(purchaseToken = "tok-confirmed", productId = INAPP_ONETIME).apply {
            id = 2
            billingExpiry = System.currentTimeMillis() - 1000L
        }
        val current = makeActiveSub(purchaseToken = "tok-expired", productId = INAPP_ONETIME)
        machine.stateMachine.updateData(SubscriptionStateMachineV2.SubscriptionData(current))
        machine.stateMachine.directTransitionTo(SubscriptionStateMachineV2.SubscriptionState.Active)
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(confirmed, current)
        val versions = listOf(confirmed, current).associate { it.id to SubscriptionStateMachineV2.InAppRowVersion(it) }

        machine.expireStaleInAppFromDb(emptySet(), setOf(confirmed.id), versions, setOf(confirmed.id))

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        assertEquals(confirmed.purchaseToken, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify(timeout = SIDE_EFFECT_WAIT_MS) { RpnProxyManager.activateRpn(match { it.purchaseToken == confirmed.purchaseToken }, any()) }
    }

    @Test
    fun `empty validated INAPP snapshot never expires newly committed rows`() = runBlocking {
        val machine = createMachine()
        val newlyCommitted = makeActiveSub(purchaseToken = "tok-new", productId = INAPP_ONETIME)
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(newlyCommitted)

        machine.expireStaleInAppFromDb(emptySet(), candidateRowVersions = emptyMap())

        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id, newlyCommitted.status)
    }

    @Test
    fun `wrongly consumed local DB master INAPP row stays Active when Play snapshot is empty and preserved`() = runBlocking {
        val machine = createMachine()
        transitionToActive(machine)

        val now = System.currentTimeMillis()
        val consumedInApp = makeActiveSub(purchaseToken = "tok-wrongly-consumed", productId = INAPP_2YRS).apply {
            id = 41
            billingExpiry = now + 365L * 24 * 60 * 60 * 1000L
        }
        val versions = mapOf(consumedInApp.id to SubscriptionStateMachineV2.InAppRowVersion(consumedInApp))
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(consumedInApp)

        // Play returns empty snapshot (playTokens = emptySet()), while server validation preserves the local DB row.
        machine.expireStaleInAppFromDb(
            playTokens = emptySet(),
            preservedRowIds = setOf(consumedInApp.id),
            candidateRowVersions = versions,
            confirmedValidRowIds = emptySet()
        )

        coVerify(exactly = 0) { mockRepository.upsert(match { it.id == consumedInApp.id }) }
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id, consumedInApp.status)
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    @Test
    fun `extending wrongly consumed INAPP purchase with new INAPP token preserves both active rows`() = runBlocking {
        val machine = createMachine()
        transitionToActive(machine)

        val now = System.currentTimeMillis()
        val oldConsumed = makeActiveSub(purchaseToken = "tok-old-consumed", productId = INAPP_2YRS).apply {
            id = 42
            billingExpiry = now + 180L * 24 * 60 * 60 * 1000L
        }
        val newExtend = makeActiveSub(purchaseToken = "tok-new-extend", productId = INAPP_2YRS).apply {
            id = 43
            billingExpiry = now + 2L * 365 * 24 * 60 * 60 * 1000L
        }
        val versions = listOf(oldConsumed, newExtend)
            .associate { it.id to SubscriptionStateMachineV2.InAppRowVersion(it) }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(oldConsumed, newExtend)

        // Play returns only the new unconsumed extend token while server preserves the old wrongly-consumed token.
        machine.expireStaleInAppFromDb(
            playTokens = setOf("tok-new-extend"),
            preservedRowIds = setOf(oldConsumed.id),
            candidateRowVersions = versions,
            confirmedValidRowIds = setOf(oldConsumed.id)
        )

        coVerify(exactly = 0) {
            mockRepository.upsert(match { it.id == oldConsumed.id || it.id == newExtend.id })
        }
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id, oldConsumed.status)
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id, newExtend.status)
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    @Test
    fun `expireStaleInAppFromDb locally-expired INAPP row is marked EXPIRED`() = runBlocking {
        val machine   = createMachine()
        transitionToActive(machine)

        val inAppSub = makeActiveSub(purchaseToken = "tok-expired-inapp", productId = INAPP_2YRS).also {
            it.billingExpiry = System.currentTimeMillis() - 1_000L  // expired locally
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(inAppSub)

        machine.expireStaleInAppFromDb(playTokens = setOf("tok-expired-inapp"))

        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-expired-inapp" &&
                it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        }
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
    }

    @Test
    fun `expireStaleInAppFromDb token absent from non-empty Play snapshot is expired`() = runBlocking {
        val machine  = createMachine()
        transitionToActive(machine)

        val inAppSub = makeActiveSub(purchaseToken = "tok-absent", productId = INAPP_2YRS).also {
            it.billingExpiry = System.currentTimeMillis() + 365 * 24 * 60 * 60 * 1000L  // not locally expired
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(inAppSub)

        // Pass a non-empty set that does NOT contain "tok-absent" → absent-from-Play
        machine.expireStaleInAppFromDb(playTokens = setOf("tok-other"))

        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-absent" &&
                it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        } // All INAPP rows were expired → state should be Expired
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
    }

    /**
     * Regression test for the bug where a user with two INAPP purchases (e.g. bought a new
     * plan after the original one) had their subscription forcibly expired.
     *
     * Scenario:
     *  - DB contains two active INAPP rows: an OLD superseded token (absent from Play) and a
     *    NEW active token (present in Play).
     *  - Play snapshot returns only the NEW token.
     *  - expireStaleInAppFromDb should expire the OLD row (DB cleanup) but MUST NOT fire
     *    SubscriptionExpired because the NEW purchase is still active.
     */
    @Test
    fun `expireStaleInAppFromDb old superseded token expired but newer active token keeps state Active`() = runBlocking {
        val machine = createMachine()
        transitionToActive(machine)

        val now = System.currentTimeMillis()
        val oldSub = makeActiveSub(purchaseToken = "tok-old-superseded", productId = INAPP_2YRS).also {
            it.billingExpiry = now + 365 * 24 * 60 * 60 * 1000L  // still future — was superseded, not expired
        }
        val newSub = makeActiveSub(purchaseToken = "tok-new-active", productId = INAPP_2YRS).also {
            it.id = 2
            it.billingExpiry = now + 2 * 365 * 24 * 60 * 60 * 1000L  // further-future new purchase
        }
        // DB returns both rows as active
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(oldSub, newSub)

        // Play snapshot only contains the NEW token; old one is absent (superseded)
        machine.expireStaleInAppFromDb(playTokens = setOf("tok-new-active"))

        // Old row must be expired in DB
        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-old-superseded" &&
                it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        }
        // New row must NOT be touched
        coVerify(exactly = 0) {
            mockRepository.upsert(match { it.purchaseToken == "tok-new-active" })
        }
        // State machine MUST remain Active — the user still has a valid purchase
        assertEquals(
            "State must remain Active when a newer INAPP purchase is still valid in Play snapshot",
            SubscriptionStateMachineV2.SubscriptionState.Active,
            machine.currentMachineState()
        )
    }

    @Test
    fun `expireStaleInAppFromDb empty playTokens (no INAPP records) expires all active INAPP rows`() = runBlocking {
        val machine  = createMachine()
        transitionToActive(machine)

        val inAppSub = makeActiveSub(purchaseToken = "tok-any-inapp", productId = INAPP_ONETIME).also {
            it.billingExpiry = System.currentTimeMillis() + 365 * 24 * 60 * 60 * 1000L
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(inAppSub)

        machine.expireStaleInAppFromDb(playTokens = emptySet())

        coVerify {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id })
        }
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
    }

    @Test
    fun `expireStaleInAppFromDb valid INAPP present in Play snapshot and not locally expired is NOT touched`() = runBlocking {
        val machine  = createMachine()
        val inAppSub = makeActiveSub(purchaseToken = "tok-valid-inapp", productId = INAPP_2YRS).also {
            it.billingExpiry = System.currentTimeMillis() + 365 * 24 * 60 * 60 * 1000L
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(inAppSub)

        // Token IS in the snapshot and not locally expired → no action
        machine.expireStaleInAppFromDb(playTokens = setOf("tok-valid-inapp"))

        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `expireStaleInAppFromDb does not touch SUBS rows`() = runBlocking {
        val machine = createMachine()
        transitionToActive(machine)

        // SUBS row that would be locally expired — must NOT be touched by expireStaleInAppFromDb
        val subRow = makeActiveSub(purchaseToken = "tok-subs", productId = STD_PRODUCT).also {
            it.billingExpiry = System.currentTimeMillis() - 1_000L
        }
        // Reset mock counters from transitionToActive (which called upsert) so the
        // verification below only measures calls made by expireStaleInAppFromDb itself.
        clearMocks(mockRepository, answers = false)
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(subRow)
        coEvery { mockRepository.upsert(any()) }                  returns 1L

        machine.expireStaleInAppFromDb(playTokens = emptySet())

        // SUBS row is filtered out — no upsert
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    // =========================================================================
    // 7. State lifecycle — Cancel / Expire / Revoke from Active
    // =========================================================================

    @Test
    fun `userCancelled transitions Active to Cancelled and writes CANCELLED to DB`() = runBlocking {
        val machine = createMachine()
        val sub     = makeActiveSub()
        transitionToActiveWithData(machine, sub)

        coEvery { mockRepository.upsert(any()) }            returns 1L
        coEvery { mockRepository.getCurrentSubscription() } returns sub

        machine.userCancelled()
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Cancelled, machine.currentMachineState())
        coVerify {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id })
        }
    }

    @Test
    fun `subscriptionExpired transitions Active to Expired and writes EXPIRED to DB`() = runBlocking {
        val machine = createMachine()
        val sub     = makeActiveSub()
        transitionToActiveWithData(machine, sub)

        coEvery { mockRepository.upsert(any()) }            returns 1L
        coEvery { mockRepository.getCurrentSubscription() } returns sub

        machine.subscriptionExpired()
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
        coVerify {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id })
        }
    }

    @Test
    fun `subscriptionRevoked transitions Active to Revoked and writes REVOKED to DB`() = runBlocking {
        val machine = createMachine()
        val sub     = makeActiveSub()
        transitionToActiveWithData(machine, sub)

        coEvery { mockRepository.upsert(any()) }            returns 1L
        coEvery { mockRepository.getCurrentSubscription() } returns sub

        machine.subscriptionRevoked()
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Revoked, machine.currentMachineState())
        coVerify {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_REVOKED.id })
        }
    }

    @Test
    fun `subscriptionRevoked persists clamped expiry before emitting Revoked state`() = runBlocking {
        val machine = createMachine()
        val now = System.currentTimeMillis()
        val sub = makeActiveSub(purchaseToken = "tok-revoke-order").apply {
            billingExpiry = now + 10 * 86_400_000L
            accountExpiry = now + 10 * 86_400_000L
        }
        val pd = makePurchaseDetail(
            STD_PRODUCT,
            purchaseToken = "tok-revoke-order",
            expiryTime = sub.billingExpiry
        )
        coEvery { mockRepository.getByPurchaseToken(pd.purchaseToken) } returns null
        coEvery { mockRepository.getCurrentSubscription() } returns null
        coEvery { mockRepository.upsert(any()) } returns 1L
        machine.paymentSuccessful(pd)
        delay(100)

        var upsertCalledBeforeEmit = false
        var observedStatusWhenRevoked = -1
        var observedDetailExpiryWhenRevoked = Long.MAX_VALUE
        coEvery { mockRepository.getCurrentSubscription() } returns sub
        coEvery { mockRepository.upsert(any()) } answers {
            upsertCalledBeforeEmit =
                machine.currentMachineState() != SubscriptionStateMachineV2.SubscriptionState.Revoked
            1L
        }

        val job = launch(Dispatchers.Unconfined) {
            machine.currentState.collect { state ->
                if (state == SubscriptionStateMachineV2.SubscriptionState.Revoked) {
                    val data = machine.getSubscriptionData()
                    observedStatusWhenRevoked = data?.subscriptionStatus?.status ?: -1
                    observedDetailExpiryWhenRevoked = data?.purchaseDetail?.expiryTime ?: Long.MAX_VALUE
                }
            }
        }
        try {
            machine.subscriptionRevoked("tok-revoke-order")
            delay(50)
        } finally {
            job.cancel()
        }

        assertTrue("Expected DB upsert before transitioning to Revoked", upsertCalledBeforeEmit)
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_REVOKED.id, observedStatusWhenRevoked)
        assertTrue(
            "Expected purchaseDetail.expiryTime to be clamped before emitting Revoked, was $observedDetailExpiryWhenRevoked",
            observedDetailExpiryWhenRevoked < now + 60_000L
        )
    }

    @Test
    fun `terminal event for non-current purchase updates only its row`() = runBlocking {
        val machine = createMachine()
        val current = makeActiveSub(purchaseToken = "tok-current", productId = STD_PRODUCT)
        val expired = makeActiveSub(purchaseToken = "tok-expired-inapp", productId = INAPP_2YRS)
        transitionToActiveWithData(machine, current)
        coEvery { mockRepository.getByPurchaseToken("tok-expired-inapp") } returns expired
        coEvery { mockRepository.getCurrentSubscription() } returns current
        coEvery { mockRepository.upsert(any()) } returns 1L

        machine.subscriptionExpired("tok-expired-inapp")

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        assertEquals("tok-current", machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-expired-inapp" &&
                    it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        }
        coVerify(exactly = 0) {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-current" &&
                    it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        }
    }

    @Test
    fun `same revoked token cannot be reactivated by stale Play payment`() = runBlocking {
        val machine = createMachine()
        val revoked = makeActiveSub(purchaseToken = "tok-revoked", productId = STD_PRODUCT)
        transitionToActiveWithData(machine, revoked)
        coEvery { mockRepository.getByPurchaseToken("tok-revoked") } returns revoked
        coEvery { mockRepository.getCurrentSubscription() } returns revoked
        coEvery { mockRepository.upsert(any()) } returns 1L

        machine.subscriptionRevoked("tok-revoked")
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Revoked, machine.currentMachineState())

        clearMocks(mockRepository, answers = false)
        coEvery { mockRepository.getByPurchaseToken("tok-revoked") } returns revoked
        machine.paymentSuccessful(makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-revoked"))

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Revoked, machine.currentMachineState())
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `failed revoke write keeps in-memory token revoked and blocks stale Play payment`() = runBlocking {
        val machine = createMachine()
        val sub = makeActiveSub(purchaseToken = "tok-revoke-write-fails", productId = STD_PRODUCT)
        transitionToActiveWithData(machine, sub)
        clearMocks(RpnProxyManager, answers = false)
        coEvery { mockRepository.getByPurchaseToken(sub.purchaseToken) } returns sub
        coEvery { mockRepository.getCurrentSubscription() } returns sub
        coEvery { mockRepository.upsert(any()) } returns 0L

        machine.subscriptionRevoked(sub.purchaseToken)
        machine.paymentSuccessful(makePurchaseDetail(STD_PRODUCT, purchaseToken = sub.purchaseToken))
        delay(SIDE_EFFECT_WAIT_MS)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Revoked, machine.currentMachineState())
        assertFalse(machine.hasValidSubscription())
        assertEquals(
            SubscriptionStatus.SubscriptionState.STATE_REVOKED.id,
            machine.getSubscriptionData()?.subscriptionStatus?.status
        )
        coVerify(exactly = 0) { RpnProxyManager.processRpnPurchase(any(), any()) }
        coVerify(atLeast = 1) { RpnProxyManager.deactivateRpn("revoked") }
    }

    @Test
    fun `restoring a revoked token cannot move Initial to Active`() = runBlocking {
        val machine = createMachine()
        val revoked = makeActiveSub(purchaseToken = "tok-revoked-restore", productId = STD_PRODUCT).also {
            it.status = SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
        }
        coEvery { mockRepository.getByPurchaseToken(revoked.purchaseToken) } returns revoked

        machine.restoreSubscription(makePurchaseDetail(STD_PRODUCT, purchaseToken = revoked.purchaseToken))
        delay(SIDE_EFFECT_WAIT_MS)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Revoked, machine.currentMachineState())
        assertFalse(machine.hasValidSubscription())
        coVerify(exactly = 0) { RpnProxyManager.activateRpn(any()) }
        coVerify(atLeast = 1) { RpnProxyManager.deactivateRpn("revoked") }
    }

    @Test
    fun `token-scoped cancellation does not change current machine purchase`() = runBlocking {
        val machine = createMachine()
        val current = makeActiveSub(purchaseToken = "tok-current", productId = STD_PRODUCT)
        val target = makeActiveSub(purchaseToken = "tok-other", productId = STD_PRODUCT)
        transitionToActiveWithData(machine, current)
        coEvery { mockRepository.getByPurchaseToken("tok-other") } returns target
        coEvery { mockRepository.getCurrentSubscription() } returns current
        coEvery { mockRepository.upsert(any()) } returns 1L

        machine.userCancelled("tok-other", "test")

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        assertEquals("tok-current", machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-other" &&
                    it.status == SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
            })
        }
    }

    @Test
    fun `subscriptionExpired transitions to Expired and persists STATE_EXPIRED without racing deactivateRpn`() = runBlocking {
        val machine = createMachine()
        val sub     = makeActiveSub()
        transitionToActiveWithData(machine, sub)

        coEvery { mockRepository.upsert(any()) }            returns 1L
        coEvery { mockRepository.getCurrentSubscription() } returns sub

        machine.subscriptionExpired()
        Thread.sleep(SIDE_EFFECT_WAIT_MS)  // allow any async callbacks to settle

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
        coVerify {
            mockRepository.upsert(match {
                it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        }
        // Teardown is owned by RpnProxyManager.handleStateChange(Expired) after verifyAndRestoreOnExpiry()
        coVerify(exactly = 0) { RpnProxyManager.deactivateRpn(any()) }
    }

    @Test
    fun `subscriptionRevoked launches deactivateRpn with 'revoked' reason`() = runBlocking {
        val machine = createMachine()
        val sub     = makeActiveSub()
        transitionToActiveWithData(machine, sub)

        coEvery { mockRepository.upsert(any()) }            returns 1L
        coEvery { mockRepository.getCurrentSubscription() } returns sub

        machine.subscriptionRevoked()
        Thread.sleep(SIDE_EFFECT_WAIT_MS)

        coVerify { RpnProxyManager.deactivateRpn("revoked") }
    }

    @Test
    fun `SystemCheck preserves cancelled and pending machine states`() = runBlocking {
        val cancelledMachine = createMachine()
        val sub = makeActiveSub(purchaseToken = "tok-cancelled", productId = STD_PRODUCT)
        transitionToActiveWithData(cancelledMachine, sub)
        cancelledMachine.userCancelled(sub.purchaseToken, "test")
        cancelledMachine.systemCheck()
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Cancelled, cancelledMachine.currentMachineState())

        val pendingMachine = createMachine()
        pendingMachine.completePurchase(makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-pending"))
        pendingMachine.systemCheck()
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, pendingMachine.currentMachineState())
    }

    @Test
    fun `ServerAckPending accepts repeated completion without leaving ack-pending state`() = runBlocking {
        val machine = createMachine()
        val detail = makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-ack-pending")

        machine.completePurchase(detail)
        machine.serverAckFailed("first failure")
        machine.completePurchase(detail)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.ServerAckPending, machine.currentMachineState())
    }

    @Test
    fun `subscriptionExpired already-EXPIRED row is idempotent - no second DB write`() = runBlocking {
        val machine = createMachine()
        val sub     = makeActiveSub()
        transitionToActiveWithData(machine, sub)

        coEvery { mockRepository.upsert(any()) }            returns 1L
        coEvery { mockRepository.getCurrentSubscription() } returns sub

        // First expiration: writes EXPIRED to DB, machine transitions to Expired
        machine.subscriptionExpired()
        delay(100)
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())

        // Reset verification counters; the idempotent Expired→Expired transition
        // uses a no-op action (line 472-474), not handleSubscriptionExpiredWithData
        clearMocks(mockRepository, answers = false)
        coEvery { mockRepository.upsert(any()) }            returns 1L
        coEvery { mockRepository.getCurrentSubscription() } returns sub

        // Second expiration: already Expired → idempotent, no DB write
        machine.subscriptionExpired()
        delay(100)

        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `paymentSuccessful resubscription updates CANCELLED to ACTIVE`() = runBlocking {
        val machine  = createMachine()
        // A genuine resubscription always gets a NEW purchaseToken from Google Play
        // (see handlePaymentSuccessful comment ~line 1902). The old CANCELLED token stays
        // in the DB; the new token drives the ACTIVE write.
        val oldToken = "tok-cancelled"
        val newToken = "tok-resub"
        val existing = makeActiveSub(purchaseToken = oldToken).also {
            it.status = SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
        }
        // New token not yet in DB; getCurrentSubscription returns the old CANCELLED row.
        coEvery { mockRepository.getByPurchaseToken(newToken) } returns null
        coEvery { mockRepository.getCurrentSubscription() }     returns existing

        // Play now says isAutoRenewing = true with a brand-new token (resubscribed)
        val pd = makePurchaseDetail(STD_PRODUCT, purchaseToken = newToken, isAutoRenewing = true)
        machine.paymentSuccessful(pd)
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == newToken && it.status == SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
            })
        }
    }

    @Test
    fun `reconcile elects best purchase among multiple INAPP extensions`() = runBlocking {
        val machine = createMachine()
        val token1  = "tok-ext-1"
        val token2  = "tok-ext-2"
        val now     = System.currentTimeMillis()
        val expiry1 = now + 1000L
        val expiry2 = now + 2000L // Better because later expiry

        val p1 = makeMockPurchase(INAPP_2YRS, token1, Purchase.PurchaseState.PURCHASED, true, false)
        val p2 = makeMockPurchase(INAPP_2YRS, token2, Purchase.PurchaseState.PURCHASED, true, false)

        machine.reconcileWithPlayBilling(
            purchases = listOf(p1, p2),
            purchaseExpiryMap = mapOf(token1 to expiry1, token2 to expiry2),
            queriedProductType = BillingClient.ProductType.INAPP
        )
        delay(100)

        // Verify token2 was elected to drive the state machine
        assertEquals(token2, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        assertEquals(expiry2, machine.getSubscriptionData()?.subscriptionStatus?.billingExpiry)
    }

    @Test
    fun `reconcile elects SUBS over INAPP even if INAPP has later expiry`() = runBlocking {
        val machine = createMachine()
        val tokenSubs = "tok-subs"
        val tokenInApp = "tok-inapp"
        val now = System.currentTimeMillis()
        val expirySubs = now + 1000L
        val expiryInApp = now + 5000L // Later but INAPP

        val pSubs = makeMockPurchase(STD_PRODUCT, tokenSubs, Purchase.PurchaseState.PURCHASED, true, true)
        val pInApp = makeMockPurchase(INAPP_2YRS, tokenInApp, Purchase.PurchaseState.PURCHASED, true, false)

        machine.reconcileWithPlayBilling(
            purchases = listOf(pSubs, pInApp),
            purchaseExpiryMap = mapOf(tokenSubs to expirySubs, tokenInApp to expiryInApp),
            queriedProductType = BillingClient.ProductType.SUBS // Mixed query
        )
        delay(100)

        // Verify SUBS was elected
        assertEquals(tokenSubs, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
    }

    @Test
    fun `reconcile correctly elects between mixed expired and valid INAPP`() = runBlocking {
        val machine = createMachine()
        val tokenExpired = "tok-expired"
        val tokenValid   = "tok-valid"
        val now = System.currentTimeMillis()
        val expiryExpired = now - 5000L
        val expiryValid   = now + 10000L

        val pExpired = makeMockPurchase(INAPP_2YRS, tokenExpired, Purchase.PurchaseState.PURCHASED, true, false)
        val pValid   = makeMockPurchase(INAPP_2YRS, tokenValid, Purchase.PurchaseState.PURCHASED, true, false)

        machine.reconcileWithPlayBilling(
            purchases = listOf(pExpired, pValid),
            purchaseExpiryMap = mapOf(tokenExpired to expiryExpired, tokenValid to expiryValid),
            queriedProductType = BillingClient.ProductType.INAPP
        )
        delay(100)

        // State machine should point to the valid one
        assertEquals(tokenValid, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    @Test
    fun `reconcile with only expired INAPP transitions machine to Expired`() = runBlocking {
        val machine = createMachine()
        val tokenExpired = "tok-expired-only"
        val expiry = System.currentTimeMillis() - 1000L

        val p = makeMockPurchase(INAPP_2YRS, tokenExpired, Purchase.PurchaseState.PURCHASED, true, false)

        machine.reconcileWithPlayBilling(
            purchases = listOf(p),
            purchaseExpiryMap = mapOf(tokenExpired to expiry),
            queriedProductType = BillingClient.ProductType.INAPP
        )
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
    }

    @Test
    fun `reconcile with generic payload does NOT overwrite good DB payload`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-payload-prot"
        val goodPayload = "{\"ws\":{\"sessiontoken\":\"good-token\"}}"
        val genericPayload = "{}" // generic JSON without 'ws'

        // 1. Initial payment with good payload
        val pdGood = makePurchaseDetail(STD_PRODUCT, purchaseToken = token, payload = goodPayload)
        machine.paymentSuccessful(pdGood)
        delay(100)

        // Verify it was saved
        coVerify { mockRepository.upsert(match { it.developerPayload == goodPayload }) }

        // 2. Reconcile with generic payload
        val pGeneric = makeMockPurchase(STD_PRODUCT, token, Purchase.PurchaseState.PURCHASED, true, true).also {
            every { it.developerPayload } returns genericPayload
        }
        
        machine.reconcileWithPlayBilling(
            purchases = listOf(pGeneric),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        // Fast-path skip should trigger because payload is considered "unchanged" (protection)
        // If it didn't skip, it would call handlePaymentSuccessful which also protects.
        // We can verify that the final data in the machine still has the GOOD payload.
        assertEquals(goodPayload, machine.getSubscriptionData()?.subscriptionStatus?.developerPayload)
    }

    @Test
    fun `handlePaymentSuccessful updates generic payload with good payload`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-payload-upd"
        val goodPayload = "{\"ws\":{\"sessiontoken\":\"better-token\"}}"
        val genericPayload = "{}"

        // Existing row has generic payload
        val existing = makeActiveSub(purchaseToken = token).also {
            it.developerPayload = genericPayload
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns existing

        // Incoming purchase has GOOD payload (e.g. from server ack)
        val pdGood = makePurchaseDetail(STD_PRODUCT, purchaseToken = token, payload = goodPayload)
        
        machine.paymentSuccessful(pdGood)
        delay(100)

        // Should update DB with the GOOD payload
        coVerify { mockRepository.upsert(match { it.developerPayload == goodPayload }) }
    }

    // =========================================================================
    // 8. Utility methods
    // =========================================================================

    @Test
    fun `getCurrentState returns Initial after empty-DB machine creation`() {
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Initial, createMachine().currentMachineState())
    }

    @Test
    fun `canMakePurchase returns true when in Initial state`() {
        assertTrue(createMachine().canMakePurchase())
    }

    @Test
    fun `hasValidSubscription returns false when in Initial state`() {
        assertFalse(createMachine().hasValidSubscription())
    }

    @Test
    fun `isSubscriptionActive returns false when in Initial state`() {
        assertFalse(createMachine().isSubscriptionActive())
    }

    @Test
    fun `isNewPurchase returns true when token not in DB`() = runBlocking {
        val machine = createMachine()
        coEvery { mockRepository.getByPurchaseToken("tok-brand-new") } returns null

        assertTrue(machine.isNewPurchase("tok-brand-new"))
    }

    @Test
    fun `isNewPurchase returns false when token already in DB`() = runBlocking {
        val machine = createMachine()
        coEvery { mockRepository.getByPurchaseToken("tok-existing") } returns makeActiveSub(purchaseToken = "tok-existing")

        assertFalse(machine.isNewPurchase("tok-existing"))
    }

    @Test
    fun `createPurchaseDetailFromSubscription maps SUBS productId to SUBS productType`() {
        val machine = createMachine()
        val sub     = makeActiveSub(productId = STD_PRODUCT)

        val pd = machine.createPurchaseDetailFromSubscription(sub)

        assertEquals(BillingClient.ProductType.SUBS, pd.productType)
        assertTrue("SUBS should be auto-renewing unless cancelled", pd.isAutoRenewing)
    }

    @Test
    fun `createPurchaseDetailFromSubscription maps INAPP productId to INAPP productType`() {
        val machine = createMachine()
        val sub     = makeActiveSub(productId = INAPP_2YRS)

        val pd = machine.createPurchaseDetailFromSubscription(sub)

        assertEquals(BillingClient.ProductType.INAPP, pd.productType)
        assertFalse("INAPP should never auto-renew", pd.isAutoRenewing)
    }

    @Test
    fun `createPurchaseDetailFromSubscription SUBS CANCELLED status isAutoRenewing=false`() {
        val machine = createMachine()
        val sub     = makeActiveSub(productId = STD_PRODUCT).also {
            it.status = SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
        }

        val pd = machine.createPurchaseDetailFromSubscription(sub)

        assertFalse("Cancelled SUBS should not be auto-renewing", pd.isAutoRenewing)
    }

    // =========================================================================
    // Regression tests (R6, R8, R9, R10) for production edge cases from support reports.
    // =========================================================================

    /**
     * R6 (Bug 3 / report 3): a row that became ACTIVE less than 24h ago must never
     * be expired via the empty-SUBS-snapshot path. Report 3 shows a row paid at
     * 22:38 being expired at 22:56 by "Play returned empty SUBS snapshot".
     */
    @Test
    fun `R6 reconcile empty SUBS snapshot with freshly-paid row does not expire`() = runBlocking {
        val machine   = createMachine()
        val recentSub = makeActiveSub(purchaseToken = "tok-fresh", productId = STD_PRODUCT).also {
            it.lastUpdatedTs = System.currentTimeMillis() - 10 * 60 * 1000L  // 10 min ago
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(recentSub)

        machine.reconcileWithPlayBilling(
            purchases = emptyList(),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        coVerify(exactly = 0) {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id })
        }
        assertEquals(
            "freshly-paid row must not transition the machine to Expired",
            SubscriptionStateMachineV2.SubscriptionState.Active,
            machine.currentMachineState()
        )
    }

    /**
     * R8 (flaw 5/15 / report 3): firing UserCancelled when the only DB row is
     * EXPIRED must NOT stamp it CANCELLED with "User cancelled subscription".
     * This is the exact writer of report 3's `EXPIRED -> CANCELLED` entry.
     */
    @Test
    fun `R8 userCancelled with only an expired row does not write cancelled`() = runBlocking {
        val machine = createMachine()
        val expiredRow = makeActiveSub(purchaseToken = "tok-expired").also {
            it.status        = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            it.billingExpiry = System.currentTimeMillis() - 60_000L
            it.accountExpiry = it.billingExpiry
        }
        coEvery { mockRepository.getCurrentSubscription() } returns expiredRow

        machine.userCancelled()
        delay(100)

        coVerify(exactly = 0) {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id })
        }
        coVerify(exactly = 0) {
            mockDbSyncService.recordHistoryOnly(any(), any(), any(), any())
        }
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Initial, machine.currentMachineState())
        assertFalse(machine.hasValidSubscription())
    }

    /**
     * R9 (flaw 12): an empty SUBS snapshot must not fire SubscriptionExpired (and
     * deactivate RPN) when a still-valid INAPP row coexists with the stale SUBS row.
     */
    @Test
    fun `R9 empty SUBS snapshot with coexisting valid INAPP keeps machine active`() = runBlocking {
        val machine = createMachine()
        val staleSubs = makeActiveSub(purchaseToken = "tok-subs", productId = STD_PRODUCT).also {
            it.lastUpdatedTs = System.currentTimeMillis() - 2 * 24 * 60 * 60 * 1000L
        }
        val validInapp = makeActiveSub(purchaseToken = "tok-inapp", productId = INAPP_2YRS).also {
            it.id = 2  // distinct primary key from staleSubs (makeActiveSub defaults id=1)
        }
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(staleSubs, validInapp)
        transitionToActiveWithData(machine, validInapp)

        machine.reconcileWithPlayBilling(
            purchases = emptyList(),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(SIDE_EFFECT_WAIT_MS)

        assertEquals(
            "machine must stay Active on the still-valid INAPP row",
            SubscriptionStateMachineV2.SubscriptionState.Active,
            machine.currentMachineState()
        )
        coVerify(exactly = 0) { RpnProxyManager.deactivateRpn(any()) }
    }

    /**
     * R10 (flaw 14): reconcile maps a Play-Expired INAPP token to a data-less
     * SubscriptionExpired event; the handler then acts on the machine's CURRENT
     * row (a different, active SUBS) instead of the reconciled token.
     */
    @Test
    fun `R10 reconcile expired INAPP token does not expire the current active SUBS row`() = runBlocking {
        val machine = createMachine()
        val currentRow = makeActiveSub(purchaseToken = "tok-current-subs", productId = STD_PRODUCT)
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(currentRow)
        transitionToActiveWithData(machine, currentRow)

        val expiredInapp = makeMockPurchase(
            productId      = INAPP_2YRS,
            purchaseToken  = "tok-old-inapp",
            purchaseState  = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = false
        )
        machine.reconcileWithPlayBilling(
            purchases          = listOf(expiredInapp),
            purchaseExpiryMap  = mapOf("tok-old-inapp" to System.currentTimeMillis() - 24 * 60 * 60 * 1000L),
            queriedProductType = BillingClient.ProductType.INAPP
        )
        delay(100)

        coVerify(exactly = 0) {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-current-subs" &&
                it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            })
        }
        assertEquals(
            "machine must stay Active on the current SUBS row",
            SubscriptionStateMachineV2.SubscriptionState.Active,
            machine.currentMachineState()
        )
    }

    // =========================================================================
    // Case21: stale-expiry inheritance + server expiry write-back
    // =========================================================================

    /**
     * A NEW purchase token must never inherit the previous row's (stale/clamped)
     * billingExpiry when Play's own estimate is unknown (offerDetails not loaded —
     * cold start). Field case21: paid 22:38, the fresh row got the old row's
     * past window and was expired 17 minutes later.
     */
    @Test
    fun `reconcile new token with unknown play expiry does not inherit stale db expiry`() = runBlocking {
        val machine = createMachine()
        val staleExpiry = System.currentTimeMillis() - 2 * 24 * 3600_000L // 2 days past
        val oldRow = makeActiveSub(purchaseToken = "tok-old").also {
            it.billingExpiry = staleExpiry
            it.lastUpdatedTs = System.currentTimeMillis() - 2 * 24 * 3600_000L
        }
        // Seed the machine's current data with the OLD row (as after a wrongful expiry).
        machine.stateMachine.updateData(
            SubscriptionStateMachineV2.SubscriptionData(
                subscriptionStatus = oldRow,
                purchaseDetail = makePurchaseDetail(STD_PRODUCT, "tok-old", expiryTime = staleExpiry)
            )
        )

        val newPurchase = makeMockPurchase(
            STD_PRODUCT, "tok-new",
            Purchase.PurchaseState.PURCHASED, isAcknowledged = true, isAutoRenewing = true
        )
        coEvery { mockRepository.getByPurchaseToken("tok-new") } returns null
        coEvery { mockRepository.getCurrentSubscription() } returns oldRow
        coEvery { mockRepository.upsert(any()) } returns 1L

        machine.reconcileWithPlayBilling(
            purchases          = listOf(newPurchase),
            purchaseExpiryMap  = mapOf("tok-new" to Long.MAX_VALUE), // offerDetails unavailable
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(200)

        coVerify {
            mockRepository.upsert(match { row ->
                row.purchaseToken == "tok-new" &&
                    // MAX_VALUE is normalised to 0 (unknown) by handlePaymentSuccessful;
                    // either way the STALE window must not be stamped onto the new row.
                    (row.billingExpiry == 0L || row.billingExpiry == Long.MAX_VALUE) &&
                    row.billingExpiry != staleExpiry
            })
        }
    }

    /** refreshBillingExpiryFromServer is token-strict, extend-only and future-only. */
    @Test
    fun `refreshBillingExpiryFromServer writes only forward future moves for the exact token`() = runBlocking {
        val machine = createMachine()
        val now = System.currentTimeMillis()
        val past = now - 1000L
        val future = now + 30 * 24 * 3600_000L

        val row = makeActiveSub(purchaseToken = "tok-r").also { it.billingExpiry = past }
        coEvery { mockRepository.getByPurchaseToken("tok-r") } returns row
        coEvery { mockRepository.updateBillingExpiry(1, any(), any()) } returns 1

        // past server expiry → no-op
        assertFalse(machine.refreshBillingExpiryFromServer("tok-r", now - 1L))
        // MAX (unknown) → no-op
        assertFalse(machine.refreshBillingExpiryFromServer("tok-r", Long.MAX_VALUE))
        // unknown token (no row) → no-op, no fallback lookup
        coEvery { mockRepository.getByPurchaseToken("tok-x") } returns null
        assertFalse(machine.refreshBillingExpiryFromServer("tok-x", future))

        // future, greater than row → written
        assertTrue(machine.refreshBillingExpiryFromServer("tok-r", future))
        coVerify { mockRepository.updateBillingExpiry(1, future, any()) }

        // extend-only: a row already holding a later window is not shrunk
        val laterRow = makeActiveSub(purchaseToken = "tok-later").also {
            it.id = 2
            it.billingExpiry = future + 1000L
        }
        coEvery { mockRepository.getByPurchaseToken("tok-later") } returns laterRow
        assertFalse(machine.refreshBillingExpiryFromServer("tok-later", future))
        coVerify(exactly = 0) { mockRepository.updateBillingExpiry(2, future, any()) }
    }

    // =========================================================================
    // refreshPayloadForToken
    // =========================================================================

    /**
     * Regression: the reset path used to update only the in-memory machine data,
     * so after a restart the stale DB payload overwrote a fresh server entitlement.
     * refreshPayloadForToken must persist BOTH.
     */
    @Test
    fun `refreshPayloadForToken persists the payload to the DB row and the machine data`() = runBlocking {
        val machine = createMachine()
        val sub = makeActiveSub(purchaseToken = "tok-refresh")
        transitionToActiveWithData(machine, sub)
        clearMocks(mockRepository, answers = false)
        coEvery { mockRepository.upsert(any()) } returns 1L

        val refreshed = machine.refreshPayloadForToken("tok-refresh", "payload-fresh")

        assertTrue(refreshed)
        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-refresh" && it.developerPayload == "payload-fresh"
            })
        }
        assertEquals("payload-fresh", machine.getSubscriptionData()?.subscriptionStatus?.developerPayload)
    }

    @Test
    fun `refreshPayloadForToken returns false for a foreign token and writes nothing`() = runBlocking {
        val machine = createMachine()
        val sub = makeActiveSub(purchaseToken = "tok-current")
        transitionToActiveWithData(machine, sub)
        clearMocks(mockRepository, answers = false)
        coEvery { mockRepository.upsert(any()) } returns 1L

        val refreshed = machine.refreshPayloadForToken("tok-other", "payload-x")

        assertFalse(refreshed)
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
        assertEquals("tok-current", machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
    }

    // =========================================================================
    // 9. PurchaseCompleted token scoping + PurchasePending restore
    // =========================================================================

    @Test
    fun `completePurchase for a different token persists but keeps active machine data`() = runBlocking {
        val machine  = createMachine()
        val activeSub = makeActiveSub(purchaseToken = "tok-active", productId = STD_PRODUCT)
        transitionToActiveWithData(machine, activeSub)

        machine.completePurchase(makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-pending-b"))
        delay(100)

        assertEquals("tok-active", machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify { mockDbSyncService.savePurchaseDetail(any()) }
    }

    @Test
    fun `completePurchase same-token reconciliation still updates machine data`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-reconcile"

        machine.completePurchase(makePurchaseDetail(STD_PRODUCT, purchaseToken = token))
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, machine.currentMachineState())

        machine.completePurchase(makePurchaseDetail(STD_PRODUCT, purchaseToken = token))

        assertEquals(token, machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
    }

    @Test
    fun `completePurchase merges the stored longer expiry into machine data`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-expiry-merge"
        val longer  = System.currentTimeMillis() + 5 * 365 * 24 * 60 * 60 * 1000L
        val shorter = System.currentTimeMillis() + 2 * 365 * 24 * 60 * 60 * 1000L
        val storedRow = makeActiveSub(purchaseToken = token, productId = INAPP_ONETIME).also {
            it.billingExpiry = longer
            it.accountExpiry = longer
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns storedRow

        machine.completePurchase(
            makePurchaseDetail(INAPP_ONETIME, purchaseToken = token, expiryTime = shorter)
        )
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, machine.currentMachineState())
        assertEquals(longer, machine.getSubscriptionData()?.subscriptionStatus?.billingExpiry)
        assertEquals(longer, machine.getSubscriptionData()?.subscriptionStatus?.accountExpiry)
        assertEquals(longer, machine.getSubscriptionData()?.purchaseDetail?.expiryTime)
    }

    @Test
    fun `completePurchase preserves same-token cid when incoming identity is blank`() = runBlocking {
        val machine = createMachine()
        val token = "tok-cid-restore"
        val storedRow = makeActiveSub(purchaseToken = token, productId = INAPP_ONETIME).also {
            it.accountId = "cid-persisted"
            it.deviceId = SubscriptionStatus.DEVICE_ID_INDICATOR
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns storedRow

        machine.completePurchase(
            makePurchaseDetail(INAPP_ONETIME, purchaseToken = token).copy(accountId = "", deviceId = "")
        )
        delay(100)

        val restored = machine.getSubscriptionData()
        assertEquals("cid-persisted", restored?.subscriptionStatus?.accountId)
        assertEquals("cid-persisted", restored?.purchaseDetail?.accountId)
        assertEquals(SubscriptionStatus.DEVICE_ID_INDICATOR, restored?.purchaseDetail?.deviceId)
    }

    @Test
    fun `completePurchase does not rebind same token to a different cid`() = runBlocking {
        val machine = createMachine()
        val token = "tok-cid-rebind"
        val storedRow = makeActiveSub(purchaseToken = token, productId = INAPP_ONETIME).also {
            it.accountId = "cid-persisted"
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns storedRow

        machine.completePurchase(
            makePurchaseDetail(INAPP_ONETIME, purchaseToken = token).copy(accountId = "cid-other")
        )
        delay(100)

        assertEquals(
            "cid-persisted",
            machine.getSubscriptionData()?.subscriptionStatus?.accountId
        )
        assertEquals("cid-persisted", machine.getSubscriptionData()?.purchaseDetail?.accountId)
    }

    @Test
    fun `PurchasePending accepts restore of an active subscription`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-pend-restore"
        machine.completePurchase(makePurchaseDetail(INAPP_2YRS, purchaseToken = token))
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, machine.currentMachineState())

        val activeRow = makeActiveSub(purchaseToken = token, productId = INAPP_2YRS)
        coEvery { mockRepository.getByPurchaseToken(token) } returns activeRow

        machine.restoreSubscription(makePurchaseDetail(INAPP_2YRS, purchaseToken = token))
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
    }

    @Test
    fun `legacy PURCHASED DB state stays pending until Play confirms it`() = runBlocking {
        val sub = makeActiveSub(purchaseToken = "tok-purchased", productId = INAPP_2YRS).also {
            it.status = SubscriptionStatus.SubscriptionState.STATE_PURCHASED.id
        }
        coEvery { mockDbSyncService.loadStateFromDatabase() } returns
            makeDatabaseStateInfo(sub, SubscriptionStateMachineV2.SubscriptionState.PurchasePending)

        val machine = createMachine()
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, machine.currentMachineState())
        assertEquals("tok-purchased", machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    // =========================================================================
    // 10. Confirmed one-time identity and expiry reconciliation
    // =========================================================================

    @Test
    fun `paymentSuccessful generic plan keeps resolved identity and expiry`() = runBlocking {
        val machine  = createMachine()
        val token    = "tok-identity"
        val now      = System.currentTimeMillis()
        val fiveYear = now + 5 * 365 * 24 * 60 * 60 * 1000L
        val resolved = makePurchaseDetail(INAPP_ONETIME, purchaseToken = token).copy(
            planId = "proxy-yearly-5", productTitle = "5 years", expiryTime = fiveYear,
            isPlanIdServerConfirmed = true
        )

        coEvery { mockRepository.getByPurchaseToken(token) } returns null
        coEvery { mockRepository.getCurrentSubscription() } returns null
        machine.paymentSuccessful(resolved)
        delay(100)

        val saved = slot<SubscriptionStatus>()
        coVerify { mockRepository.upsert(capture(saved)) }
        assertEquals("proxy-yearly-5", saved.captured.planId)
        assertEquals("5 years", saved.captured.productTitle)
        assertEquals(fiveYear, saved.captured.billingExpiry)

        // A non-authoritative cached option with a shorter estimate must not downgrade.
        clearMocks(mockRepository, answers = false)
        coEvery { mockRepository.getByPurchaseToken(token) } returns saved.captured
        coEvery { mockRepository.getCurrentSubscription() } returns saved.captured
        coEvery { mockRepository.upsert(any()) } returns 1L

        val generic = makePurchaseDetail(INAPP_ONETIME, purchaseToken = token).copy(
            planId = "proxy-yearly-2",
            productTitle = "2 years",
            expiryTime = now + 2 * 365 * 24 * 60 * 60 * 1000L
        )
        machine.paymentSuccessful(generic)
        delay(100)

        assertEquals("proxy-yearly-5", machine.getSubscriptionData()?.subscriptionStatus?.planId)
        assertEquals("proxy-yearly-5", machine.getSubscriptionData()?.purchaseDetail?.planId)
        assertEquals("5 years", machine.getSubscriptionData()?.subscriptionStatus?.productTitle)
        assertTrue((machine.getSubscriptionData()?.subscriptionStatus?.billingExpiry ?: 0L) >
            now + 3 * 365 * 24 * 60 * 60 * 1000L)
        // dedup: nothing changed vs the persisted row, so no rewrite
        coVerify(exactly = 0) { mockRepository.upsert(any()) }
    }

    @Test
    fun `paymentSuccessful takes the latest resolved plan over a stored resolved one`() = runBlocking {
        val machine = createMachine()
        val token   = "tok-latest"
        val now     = System.currentTimeMillis()
        val row = makeActiveSub(purchaseToken = token, productId = INAPP_ONETIME).also {
            it.planId = "proxy-yearly-2"
            it.productTitle = "2 years"
            it.billingExpiry = now + 2 * 365 * 24 * 60 * 60 * 1000L
            it.accountExpiry = it.billingExpiry
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns row
        coEvery { mockRepository.getCurrentSubscription() } returns row

        val upgraded = makePurchaseDetail(INAPP_ONETIME, purchaseToken = token).copy(
            planId = "proxy-yearly-5", productTitle = "5 years",
            expiryTime = now + 5 * 365 * 24 * 60 * 60 * 1000L,
            isPlanIdServerConfirmed = true
        )
        machine.paymentSuccessful(upgraded)
        delay(100)

        assertEquals("proxy-yearly-5", machine.getSubscriptionData()?.subscriptionStatus?.planId)
        assertEquals("5 years", machine.getSubscriptionData()?.subscriptionStatus?.productTitle)
        assertEquals(
            InAppBillingHandler.REVOKE_WINDOW_ONE_TIME_5YRS_DAYS,
            machine.getSubscriptionData()?.subscriptionStatus?.windowDays
        )
        coVerify { mockRepository.upsert(match {
            it.planId == "proxy-yearly-5" && it.productTitle == "5 years" &&
                it.billingExpiry > row.billingExpiry
        }) }
    }

    @Test
    fun `paymentSuccessful applies confirmed shorter one-time expiry`() = runBlocking {
        val machine = createMachine()
        val token = "tok-shorter-confirmed"
        val now = System.currentTimeMillis()
        val oldExpiry = now + 5 * 365 * 24 * 60 * 60 * 1000L
        val correctedExpiry = now + 2 * 365 * 24 * 60 * 60 * 1000L
        val row = makeActiveSub(purchaseToken = token, productId = INAPP_ONETIME).also {
            it.planId = "proxy-yearly-5"
            it.productTitle = "5 years"
            it.billingExpiry = oldExpiry
            it.accountExpiry = oldExpiry
        }
        coEvery { mockRepository.getByPurchaseToken(token) } returns row
        coEvery { mockRepository.getCurrentSubscription() } returns row

        val corrected = makePurchaseDetail(INAPP_ONETIME, purchaseToken = token).copy(
            planId = "proxy-yearly-2",
            productTitle = "2 years",
            expiryTime = correctedExpiry,
            isPlanIdServerConfirmed = true
        )
        machine.paymentSuccessful(corrected)
        delay(100)

        val current = machine.getSubscriptionData()
        assertEquals("proxy-yearly-2", current?.subscriptionStatus?.planId)
        assertEquals(correctedExpiry, current?.subscriptionStatus?.billingExpiry)
        assertEquals("proxy-yearly-2", current?.purchaseDetail?.planId)
        assertEquals(correctedExpiry, current?.purchaseDetail?.expiryTime)
        coVerify { mockRepository.upsert(match {
            it.planId == "proxy-yearly-2" &&
                it.billingExpiry == correctedExpiry &&
                it.accountExpiry == correctedExpiry
        }) }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    /**
     * Constructs a fresh [SubscriptionStateMachineV2] and waits [MACHINE_INIT_WAIT_MS] for the
     * `initializeStateMachine()` coroutine (which runs on [kotlinx.coroutines.Dispatchers.IO]) to
     * complete.  With the default mock of `loadStateFromDatabase() = null`, the machine settles at
     * [SubscriptionStateMachineV2.SubscriptionState.Initial].
     */
    private fun createMachine(): SubscriptionStateMachineV2 {
        val machine = SubscriptionStateMachineV2()
        Thread.sleep(MACHINE_INIT_WAIT_MS)
        return machine
    }

    /** Creates a [PurchaseDetail] representing a freshly-purchased active subscription. */
    private fun makePurchaseDetail(
        productId: String,
        purchaseToken: String  = "test-token-${System.nanoTime()}",
        expiryTime: Long       = System.currentTimeMillis() + 30 * 24 * 60 * 60 * 1000L,
        isAutoRenewing: Boolean = true,
        payload: String = ""
    ) = PurchaseDetail(
        productId        = productId,
        planId           = productId,
        productTitle     = "Test Product",
        state            = Purchase.PurchaseState.PURCHASED,
        planTitle        = "Test Plan",
        purchaseToken    = purchaseToken,
        productType      = if (productId.contains("onetime", true) || productId.contains("yearly-"))
                               BillingClient.ProductType.INAPP
                           else
                               BillingClient.ProductType.SUBS,
        purchaseTime     = "2025-01-01",
        purchaseTimeMillis = System.currentTimeMillis() - 24 * 60 * 60 * 1000L,
        isAutoRenewing   = isAutoRenewing,
        accountId        = "acc-test",
        deviceId         = "",
        payload          = payload,
        expiryTime       = expiryTime,
        status           = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id,
        windowDays       = 3,
        orderId          = "order-test"
    )

    /** Creates a [SubscriptionStatus] row representing an active SUBS subscription. */
    private fun makeActiveSub(
        purchaseToken: String = "test-token",
        productId: String     = STD_PRODUCT
    ) = SubscriptionStatus().apply {
        id            = 1
        this.purchaseToken = purchaseToken
        this.productId     = productId
        planId        = productId
        productTitle  = "Test Product"
        status        = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
        state         = Purchase.PurchaseState.PURCHASED
        purchaseTime  = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        billingExpiry = System.currentTimeMillis() + 30 * 24 * 60 * 60 * 1000L
        accountExpiry = billingExpiry
        lastUpdatedTs = System.currentTimeMillis()
    }

    /** Wraps a [SubscriptionStatus] into the [StateMachineDatabaseSyncService.DatabaseStateInfo] type. */
    private fun makeDatabaseStateInfo(
        sub: SubscriptionStatus,
        recommendedState: SubscriptionStateMachineV2.SubscriptionState
    ) = StateMachineDatabaseSyncService.DatabaseStateInfo(
        currentSubscription = sub,
        recommendedState    = recommendedState,
        lastTransitionTime  = System.currentTimeMillis()
    )

    /** Creates a mock [Purchase] with the given parameters. */
    private fun makeMockPurchase(
        productId: String,
        purchaseToken: String,
        purchaseState: Int,
        isAcknowledged: Boolean,
        isAutoRenewing: Boolean
    ): Purchase {
        val p = mockk<Purchase>()
        every { p.products }           returns listOf(productId)
        every { p.purchaseToken }      returns purchaseToken
        every { p.purchaseState }      returns purchaseState
        every { p.isAcknowledged }     returns isAcknowledged
        every { p.isAutoRenewing }     returns isAutoRenewing
        every { p.developerPayload }   returns ""
        every { p.originalJson }       returns ""
        every { p.accountIdentifiers } returns null
        every { p.orderId }            returns "order-mock"
        every { p.purchaseTime }       returns System.currentTimeMillis() - 3_600_000L
        return p
    }

    /** Transitions the machine from [Initial] to [Active] via a synthetic [paymentSuccessful]. */
    private suspend fun transitionToActive(machine: SubscriptionStateMachineV2) {
        val pd = makePurchaseDetail(STD_PRODUCT)
        coEvery { mockRepository.getByPurchaseToken(pd.purchaseToken) } returns null
        coEvery { mockRepository.getCurrentSubscription() }             returns null
        coEvery { mockRepository.upsert(any()) }                        returns 1L
        machine.paymentSuccessful(pd)
        delay(100)
    }

    /**
     * Transitions the machine to Active using a [PurchaseDetail] derived from [sub].
     * After the call returns, [machine] is in [Active] state and the state machine's internal
     * [SubscriptionStateMachineV2.SubscriptionData] holds a row with [sub]'s token/productId.
     */
    private suspend fun transitionToActiveWithData(
        machine: SubscriptionStateMachineV2,
        sub: SubscriptionStatus
    ) {
        val pd = makePurchaseDetail(sub.productId, purchaseToken = sub.purchaseToken)
        coEvery { mockRepository.getByPurchaseToken(pd.purchaseToken) } returns null
        coEvery { mockRepository.getCurrentSubscription() }             returns null
        coEvery { mockRepository.upsert(any()) }                        returns 1L
        machine.paymentSuccessful(pd)
        delay(100)
        sub.status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
    }

    @Test
    fun `subscriptionExpired on current SUBS token falls back to surviving valid INAPP row`() = runBlocking {
        val machine = createMachine()
        val now = System.currentTimeMillis()
        val subsRow = makeActiveSub(purchaseToken = "tok-subs-expiring", productId = STD_PRODUCT).apply {
            id = 10
            billingExpiry = now + 1_800_000L
        }
        val consumedInAppRow = makeActiveSub(purchaseToken = "tok-consumed-inapp", productId = INAPP_2YRS).apply {
            id = 11
            billingExpiry = now + 365L * 24 * 60 * 60 * 1000L
            developerPayload = "{\"ws\":{\"sessiontoken\":\"inapp-token\"}}"
        }
        transitionToActiveWithData(machine, subsRow)
        clearMocks(RpnProxyManager, answers = false)
        coEvery { mockRepository.getCurrentSubscription() } returns subsRow
        coEvery { mockRepository.getByPurchaseToken("tok-subs-expiring") } returns subsRow
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(subsRow, consumedInAppRow)
        coEvery { mockRepository.upsert(any()) } returns 1L

        machine.subscriptionExpired("tok-subs-expiring")
        delay(SIDE_EFFECT_WAIT_MS)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        assertEquals("tok-consumed-inapp", machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
        coVerify {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-subs-expiring" &&
                    it.status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id &&
                    it.billingExpiry <= System.currentTimeMillis()
            })
        }
        coVerify(exactly = 0) { RpnProxyManager.deactivateRpn(any()) }
        coVerify(atLeast = 1) {
            RpnProxyManager.activateRpn(match { it.purchaseToken == "tok-consumed-inapp" }, any())
        }
    }

    @Test
    fun `reconcileWithPlayBilling refuses to resurrect already expired SUBS token from stale Play cache`() = runBlocking {
        val machine = createMachine()
        val purchaseTime = System.currentTimeMillis() - 600_000L
        val subsRow = makeActiveSub(purchaseToken = "tok-stale-subs", productId = STD_PRODUCT).apply {
            id = 20
            this.purchaseTime = purchaseTime
            billingExpiry = System.currentTimeMillis() + 30L * 24 * 60 * 60 * 1000L
        }
        transitionToActiveWithData(machine, subsRow)
        coEvery { mockRepository.getCurrentSubscription() } returns subsRow
        coEvery { mockRepository.getByPurchaseToken("tok-stale-subs") } returns subsRow

        machine.subscriptionExpired("tok-stale-subs")
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())

        val expiredDbRow = subsRow.also {
            it.status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            it.billingExpiry = System.currentTimeMillis()
        }
        clearMocks(mockRepository, answers = false)
        coEvery { mockRepository.getByPurchaseToken("tok-stale-subs") } returns expiredDbRow
        coEvery { mockRepository.getCurrentSubscription() } returns expiredDbRow

        val stalePlayPurchase = makeMockPurchase(
            productId = STD_PRODUCT,
            purchaseToken = "tok-stale-subs",
            purchaseState = Purchase.PurchaseState.PURCHASED,
            isAcknowledged = true,
            isAutoRenewing = true
        ).also {
            every { it.purchaseTime } returns purchaseTime
        }

        machine.reconcileWithPlayBilling(
            purchases = listOf(stalePlayPurchase),
            purchaseExpiryMap = mapOf("tok-stale-subs" to System.currentTimeMillis() + 30L * 24 * 60 * 60 * 1000L),
            queriedProductType = BillingClient.ProductType.SUBS
        )
        delay(100)

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())
        assertFalse(machine.hasValidSubscription())
        coVerify(exactly = 0) {
            mockRepository.upsert(match { it.status == SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id })
        }
    }

    @Test
    fun `expired ws payload does not clear serverExpiredTokens while current ws payload clears it`() = runBlocking {
        val machine = createMachine()
        val now = System.currentTimeMillis()
        val expiredSub = makeActiveSub(purchaseToken = "tok-server-exp", productId = INAPP_2YRS).apply {
            id = 31
            billingExpiry = now + 86_400_000L
        }
        val otherSub = makeActiveSub(purchaseToken = "tok-other-exp", productId = STD_PRODUCT).apply {
            id = 32
            billingExpiry = now + 86_400_000L
        }
        transitionToActiveWithData(machine, expiredSub)
        coEvery { mockRepository.getByPurchaseToken("tok-server-exp") } returns expiredSub
        coEvery { mockRepository.getCurrentSubscription() } returns expiredSub
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns emptyList()

        machine.subscriptionExpired("tok-server-exp")
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())

        // Point active state back to a separate valid token so updatePayloadForToken / restoreSubscription can run.
        expiredSub.status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
        transitionToActiveWithData(machine, expiredSub)
        val expiredWsPayload =
            """{"ws":{"sessiontoken":"s-exp","expiry":"2020-01-01T00:00:00Z","status":"valid"}}"""
        machine.updatePayloadForToken("tok-server-exp", expiredWsPayload)

        coEvery { mockRepository.getByPurchaseToken("tok-other-exp") } returns otherSub
        coEvery { mockRepository.getCurrentSubscription() } returns otherSub
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(otherSub, expiredSub)
        transitionToActiveWithData(machine, otherSub)
        machine.subscriptionExpired("tok-other-exp")
        // expiredSub remains blocked by serverExpiredTokens even though it carries a stale ws block.
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())

        // Now deliver an unexpired future ws payload via restoreSubscription; serverExpiredTokens must clear it.
        val futureWsPayload =
            """{"ws":{"sessiontoken":"s-fresh","expiry":"2099-01-01T00:00:00Z","status":"valid"}}"""
        coEvery { mockRepository.getByPurchaseToken("tok-server-exp") } returns expiredSub
        machine.restoreSubscription(
            makePurchaseDetail(
                INAPP_2YRS,
                purchaseToken = "tok-server-exp",
                payload = futureWsPayload,
                isAutoRenewing = false
            )
        )
        coEvery { mockRepository.getCurrentSubscription() } returns otherSub
        coEvery { mockRepository.getByPurchaseToken("tok-other-exp") } returns otherSub
        coEvery { mockRepository.getSubscriptionsByStates(any()) } returns listOf(otherSub, expiredSub)
        transitionToActiveWithData(machine, otherSub)
        machine.subscriptionExpired("tok-other-exp")

        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        assertEquals("tok-server-exp", machine.getSubscriptionData()?.subscriptionStatus?.purchaseToken)
    }

    @Test
    fun `paymentSuccessful with rpnMode NONE preserves manual stop only for existing active or cancelled row`() = runBlocking {
        every { RpnProxyManager.rpnMode() } returns RpnProxyManager.RpnMode.NONE

        // 1. Existing ACTIVE row updated (e.g. renewal expiry bump) -> preserves manual stop (autoEnableRpn = false)
        val machine1 = createMachine()
        val now = System.currentTimeMillis()
        val activeRow = makeActiveSub(purchaseToken = "tok-existing-active").apply {
            billingExpiry = now + 86_400_000L
        }
        coEvery { mockRepository.getByPurchaseToken("tok-existing-active") } returns activeRow
        coEvery { mockRepository.getCurrentSubscription() } returns activeRow
        machine1.paymentSuccessful(
            makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-existing-active", expiryTime = now + 172_800_000L)
        )
        coVerify(timeout = SIDE_EFFECT_WAIT_MS) {
            RpnProxyManager.processRpnPurchase(any(), any(), false)
        }

        // 2. Completing an ACK_PENDING purchase -> auto-enables RPN via 2-arg call even if mode is NONE
        clearMocks(RpnProxyManager, answers = false)
        val machine2 = createMachine()
        val pendingRow = makeActiveSub(purchaseToken = "tok-ack-pending").apply {
            status = SubscriptionStatus.SubscriptionState.STATE_ACK_PENDING.id
        }
        coEvery { mockRepository.getByPurchaseToken("tok-ack-pending") } returns pendingRow
        coEvery { mockRepository.getCurrentSubscription() } returns pendingRow
        machine2.paymentSuccessful(makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-ack-pending"))
        coVerify(timeout = SIDE_EFFECT_WAIT_MS) {
            RpnProxyManager.processRpnPurchase(any(), any())
        }
        coVerify(exactly = 0) {
            RpnProxyManager.processRpnPurchase(any(), any(), false)
        }

        // 3. Brand-new purchase -> auto-enables RPN via 2-arg call even if mode is NONE
        clearMocks(RpnProxyManager, answers = false)
        val machine3 = createMachine()
        coEvery { mockRepository.getByPurchaseToken("tok-brand-new") } returns null
        coEvery { mockRepository.getCurrentSubscription() } returns null
        machine3.paymentSuccessful(makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-brand-new"))
        coVerify(timeout = SIDE_EFFECT_WAIT_MS) {
            RpnProxyManager.processRpnPurchase(any(), any())
        }
        coVerify(exactly = 0) {
            RpnProxyManager.processRpnPurchase(any(), any(), false)
        }
    }

    @Test
    fun `recoverExpiredSubscription transitions Expired to Active clears serverExpiredTokens and persists STATE_ACTIVE`() = runBlocking {
        val futureExpiry = System.currentTimeMillis() + 86_400_000L
        val validPayload = """{"ws":{"sessiontoken":"tok-recovered","status":"valid"}}"""
        every { RpnProxyManager.isPayloadEntitlementCurrent(validPayload) } returns true
        every { RpnProxyManager.extractWsObject(validPayload) } returns validPayload.toByteArray()

        val machine = createMachine()
        val expiredRow = makeActiveSub(purchaseToken = "tok-rec-1").apply {
            status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            billingExpiry = System.currentTimeMillis() - 60_000L
            accountExpiry = System.currentTimeMillis() - 60_000L
        }
        coEvery { mockRepository.getByPurchaseToken("tok-rec-1") } returns expiredRow
        coEvery { mockRepository.getCurrentSubscription() } returns expiredRow
        machine.subscriptionExpired("tok-rec-1")
        assertTrue(machine.isTokenServerExpired("tok-rec-1"))
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Expired, machine.currentMachineState())

        val recovered = machine.recoverExpiredSubscription(
            makePurchaseDetail(
                STD_PRODUCT,
                purchaseToken = "tok-rec-1",
                payload = validPayload,
                expiryTime = futureExpiry
            )
        )

        assertTrue(recovered)
        assertFalse(machine.isTokenServerExpired("tok-rec-1"))
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, machine.currentMachineState())
        assertTrue(machine.hasValidSubscription())
        coVerify(atLeast = 1) {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-rec-1" &&
                    it.status == SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
            })
        }
        Thread.sleep(SIDE_EFFECT_WAIT_MS)
        coVerify(exactly = 0) { RpnProxyManager.processRpnPurchase(any(), any()) }
        coVerify(exactly = 0) { RpnProxyManager.processRpnPurchase(any(), any(), any()) }
    }

    @Test
    fun `recoverExpiredSubscription refuses to resurrect revoked purchase`() = runBlocking {
        val validPayload = """{"ws":{"sessiontoken":"tok-rev","status":"valid"}}"""
        every { RpnProxyManager.isPayloadEntitlementCurrent(validPayload) } returns true

        val machine = createMachine()
        val revokedRow = makeActiveSub(purchaseToken = "tok-rev-1").apply {
            status = SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
        }
        coEvery { mockRepository.getByPurchaseToken("tok-rev-1") } returns revokedRow
        coEvery { mockRepository.getCurrentSubscription() } returns revokedRow

        val recovered = machine.recoverExpiredSubscription(
            makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-rev-1", payload = validPayload)
        )

        assertFalse(recovered)
        coVerify(exactly = 0) {
            mockRepository.upsert(match {
                it.purchaseToken == "tok-rev-1" &&
                    it.status == SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
            })
        }
    }

    @Test
    fun `recoverExpiredSubscription rejects empty or expired payload`() = runBlocking {
        every { RpnProxyManager.isPayloadEntitlementCurrent("") } returns false
        every { RpnProxyManager.isPayloadEntitlementCurrent("stale") } returns false

        val machine = createMachine()
        assertFalse(
            machine.recoverExpiredSubscription(
                makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-empty", payload = "")
            )
        )
        assertFalse(
            machine.recoverExpiredSubscription(
                makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-stale", payload = "stale")
            )
        )
    }

    @Test
    fun `recoverExpiredSubscription refuses recovery during active checkout states`() = runBlocking {
        val validPayload = """{"ws":{"sessiontoken":"tok-chk","status":"valid"}}"""
        every { RpnProxyManager.isPayloadEntitlementCurrent(validPayload) } returns true
        val detail = makePurchaseDetail(STD_PRODUCT, purchaseToken = "tok-chk-1", payload = validPayload)

        val initMachine = createMachine()
        initMachine.startPurchase()
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchaseInitiated, initMachine.currentMachineState())
        assertFalse(initMachine.recoverExpiredSubscription(detail))

        val pendingMachine = createMachine()
        pendingMachine.startPurchase()
        pendingMachine.completePurchase(detail)
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.PurchasePending, pendingMachine.currentMachineState())
        assertFalse(pendingMachine.recoverExpiredSubscription(detail))

        val ackMachine = createMachine()
        ackMachine.startPurchase()
        ackMachine.completePurchase(detail)
        ackMachine.serverAckFailed("server down")
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.ServerAckPending, ackMachine.currentMachineState())
        assertFalse(ackMachine.recoverExpiredSubscription(detail))
    }
}
