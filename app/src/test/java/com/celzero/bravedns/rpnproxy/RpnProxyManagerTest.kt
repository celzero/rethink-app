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
package com.celzero.bravedns.rpnproxy

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.celzero.bravedns.database.CountryConfig
import com.celzero.bravedns.database.CountryConfigRepository
import com.celzero.bravedns.database.RpnProxy
import com.celzero.bravedns.database.RpnProxyRepository
import com.celzero.bravedns.database.SubscriptionStatus
import com.celzero.bravedns.database.SubscriptionStatusRepository
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.iab.BillingBackendClient
import com.celzero.bravedns.iab.DidResult
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.iab.PurchaseDetail
import com.celzero.bravedns.iab.QueryEntitlementResult
import com.celzero.bravedns.service.EncryptedFileManager
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.VpnController
import com.celzero.bravedns.rpnproxy.RpnProxyManager.WinUpdateResult
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.RpnEntitlement
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Field

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ShadowBackend::class])
class RpnProxyManagerTest : KoinTest {

    private lateinit var context: Context
    private val mockRpnProxyDb: RpnProxyRepository = mockk(relaxed = true)
    private val mockCountryConfigRepo: CountryConfigRepository = mockk(relaxed = true)
    private lateinit var mockPersistentState: PersistentState
    private val mockBillingBackendClient: BillingBackendClient = mockk(relaxed = true)
    private val mockSubscriptionStatusDb: SubscriptionStatusRepository = mockk(relaxed = true)
    private val mockAppConfig: AppConfig = mockk(relaxed = true)
    private lateinit var mockStateMachine: SubscriptionStateMachineV2

    private val stateFlow = MutableStateFlow<SubscriptionStateMachineV2.SubscriptionState>(SubscriptionStateMachineV2.SubscriptionState.Initial)

    @Before
    fun setUp() {
        mockPersistentState = mockk(relaxed = true)
        mockStateMachine = mockk(relaxed = true)
        context = ApplicationProvider.getApplicationContext()
        try { stopKoin() } catch (_: Exception) {}

        startKoin {
            modules(module {
                single { context }
                single { mockRpnProxyDb }
                single { mockCountryConfigRepo }
                single { mockPersistentState }
                single { mockBillingBackendClient }
                single { mockSubscriptionStatusDb }
                single { mockStateMachine }
                single { mockAppConfig }
            })
        }

        mockkObject(VpnController)
        mockkObject(InAppBillingHandler)
        // The real handler posts UI on the main dispatcher, which never runs under runTest.
        coEvery { InAppBillingHandler.handleUnauthorized401(any(), any(), any()) } just Runs
        coEvery {
            InAppBillingHandler.handleConflict409(any(), any(), any(), any(), any(), any())
        } returns Pair(false, BillingBackendClient.ACK_MARKER_CONFLICT)
        every { InAppBillingHandler.postDeviceNotRegisteredError(any(), any()) } just Runs
        // DID reconciliation succeeds by default; failure tests override this stub
        coEvery { InAppBillingHandler.resolveDidForServerCalls(any(), any(), any()) } returns "did-default"
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns null
        coEvery { InAppBillingHandler.rebindDidForCid(any(), any()) } returns "did-default"
        mockkObject(EncryptedFileManager)
        mockkObject(ProxyManager)
        mockkObject(IpRulesManager)

        // Mock properties correctly for a relaxed mock
        every { mockStateMachine.currentState } returns stateFlow

        // RpnProxyManager is a Kotlin object whose `by inject()` delegates are static.
        // Replace the delegates, then keep the exact PersistentState instance its getter resolves.
        setStaticFinalField(RpnProxyManager::class.java, "applicationContext\$delegate", lazyOf(context))
        setStaticFinalField(RpnProxyManager::class.java, "db\$delegate", lazyOf(mockRpnProxyDb))
        setStaticFinalField(RpnProxyManager::class.java, "countryConfigRepo\$delegate", lazyOf(mockCountryConfigRepo))
        setStaticFinalField(RpnProxyManager::class.java, "persistentState\$delegate", lazyOf(mockPersistentState))
        mockPersistentState = getManagerPersistentState()
        clearMocks(mockPersistentState)
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.ANTI_CENSORSHIP.id
        setStaticFinalField(RpnProxyManager::class.java, "billingBackendClient\$delegate", lazyOf(mockBillingBackendClient))
        setStaticFinalField(RpnProxyManager::class.java, "subscriptionStatusRepository\$delegate", lazyOf(mockSubscriptionStatusDb))
        setStaticFinalField(RpnProxyManager::class.java, "subscriptionStateMachine\$delegate", lazyOf(mockStateMachine))
        setStaticFinalField(RpnProxyManager::class.java, "appConfig\$delegate", lazyOf(mockAppConfig))

        // Safely clear cache
        try {
            getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").clear()
        } catch (_: Exception) {}

        // Reset state
        RpnProxyManager.deactivateRpn("test setup")
    }

    @After
    fun tearDown() {
        stopKoin()
        unmockkObject(IpRulesManager)
        unmockkAll()
    }

    /**
     * Sets a static final field (e.g. Kotlin object `by inject()` delegate Lazies).
     * Plain reflection cannot mutate static final fields on JDK 12+; sun.misc.Unsafe
     * bypasses the final-field check. Robolectric JVMs permit this.
     */
    @Suppress("DiscouragedPrivateApi", "PrivateApi")
    private fun setStaticFinalField(clazz: Class<*>, fieldName: String, value: Any?) {
        val field = clazz.getDeclaredField(fieldName)
        field.isAccessible = true
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val offset = unsafeClass.getMethod("staticFieldOffset", Field::class.java).invoke(theUnsafe, field)
        val base = unsafeClass.getMethod("staticFieldBase", Field::class.java).invoke(theUnsafe, field)
        unsafeClass.getMethod(
            "putObject",
            Any::class.java,
            Long::class.javaPrimitiveType,
            Any::class.java
        ).invoke(theUnsafe, base, offset, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getPrivateField(obj: Any, fieldName: String): T {
        val field: Field = obj.javaClass.getDeclaredField(fieldName)
        field.isAccessible = true
        return field.get(obj) as T
    }

    @Suppress("DiscouragedPrivateApi", "PrivateApi")
    private fun getManagerPersistentState(): PersistentState {
        val getter = RpnProxyManager::class.java.getDeclaredMethod("getPersistentState")
        getter.isAccessible = true
        return getter.invoke(RpnProxyManager) as PersistentState
    }

    // =========================================================================
    // 1. Activation / Deactivation
    // =========================================================================

    @Test
    fun `activateRpn prioritizes explicit payload and persists`() = runTest {
        val purchase = makePurchaseDetail("prd-1")
        val payload = "{\"ws\":{\"sessiontoken\":\"t1\"}}"

        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        every { mockStateMachine.hasValidSubscription() } returns true
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id

        RpnProxyManager.activateRpn(purchase, payload)

        coVerify { EncryptedFileManager.write(any(), any<ByteArray>(), any()) }
        verify(exactly = 1) { mockPersistentState.rpnState = RpnProxyManager.RpnState.ENABLED.id }
        verify(exactly = 0) { mockPersistentState.rpnState = RpnProxyManager.RpnState.DISABLED.id }
    }

    @Test
    fun `activateRpn already enabled skips state change`() = runTest {
        val purchase = makePurchaseDetail("prd-1")
        val payload = "{\"ws\":{\"sessiontoken\":\"t1\"}}"

        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.ENABLED.id

        RpnProxyManager.activateRpn(purchase, payload)

        coVerify { EncryptedFileManager.write(any(), any<ByteArray>(), any()) }
        assertEquals(RpnProxyManager.RpnState.ENABLED.id, mockPersistentState.rpnState)
    }

    @Test
    fun `activateRpn empty productId returns without activation`() = runTest {
        val purchase = makePurchaseDetail("")
        val payload = "{\"ws\":{\"sessiontoken\":\"t1\"}}"

        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns true

        RpnProxyManager.activateRpn(purchase, payload)

        // rpnState should still be DISABLED because productId is empty
        assertEquals(RpnProxyManager.RpnState.DISABLED.id, mockPersistentState.rpnState)
    }

    @Test
    fun `activateRpn no valid subscription returns`() = runTest {
        val purchase = makePurchaseDetail("prd-1")

        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns false

        RpnProxyManager.activateRpn(purchase)

        verify(exactly = 0) { mockPersistentState.rpnState = RpnProxyManager.RpnState.ENABLED.id }
    }

    @Test
    fun `activateRpn empty payload falls back to DB developerPayload`() = runTest {
        val purchase = makePurchaseDetail("prd-1", payload = "")

        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns true
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken(any()) } returns null
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns SubscriptionStatus().apply {
            developerPayload = "{\"ws\":{\"sessiontoken\":\"db-token\"}}"
        }

        RpnProxyManager.activateRpn(purchase)

        // Should have tried to store the DB payload
        coVerify { mockSubscriptionStatusDb.getCurrentSubscription() }
    }

    @Test
    fun `deactivateRpn already disabled skips`() {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id

        RpnProxyManager.deactivateRpn("test")

        assertEquals(RpnProxyManager.RpnState.DISABLED.id, mockPersistentState.rpnState)
    }

    @Test
    fun `deactivateRpn normal deactivation clears server meta`() {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.ENABLED.id

        RpnProxyManager.deactivateRpn("manual deactivation")

        verify(exactly = 1) { mockPersistentState.rpnState = RpnProxyManager.RpnState.DISABLED.id }
    }

    @Test
    fun `stopProxy already stopped skips`() = runTest {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.NONE.id

        RpnProxyManager.stopProxy()

        assertEquals(RpnProxyManager.RpnMode.NONE.id, mockPersistentState.rpnMode)
        coVerify(exactly = 0) { VpnController.unregisterWin() }
    }

    @Test
    fun `stopProxy normal stop resets mode and deactivates`() = runTest {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.ENABLED.id
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.HIDE_IP.id

        RpnProxyManager.stopProxy()

        verify(exactly = 1) { mockPersistentState.rpnMode = RpnProxyManager.RpnMode.NONE.id }
        verify(exactly = 1) { mockPersistentState.rpnState = RpnProxyManager.RpnState.DISABLED.id }
        coVerify { VpnController.unregisterWin() }
    }

    @Test
    fun `startProxy already running handles proxies`() = runTest {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.ENABLED.id
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.ANTI_CENSORSHIP.id

        RpnProxyManager.startProxy()

        // Should NOT change mode/state, just handle proxies
        assertEquals(RpnProxyManager.RpnMode.ANTI_CENSORSHIP.id, mockPersistentState.rpnMode)
        assertEquals(RpnProxyManager.RpnState.ENABLED.id, mockPersistentState.rpnState)
        coVerify { VpnController.handleRpnProxies() }
    }

    @Test
    fun `startProxy normal start sets mode and enables`() = runTest {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.NONE.id

        RpnProxyManager.startProxy()

        verify(exactly = 1) { mockPersistentState.rpnMode = RpnProxyManager.RpnMode.ANTI_CENSORSHIP.id }
        verify(exactly = 1) { mockPersistentState.rpnState = RpnProxyManager.RpnState.ENABLED.id }
        coVerify { VpnController.handleRpnProxies() }
    }

    // =========================================================================
    // 2. Purchase Processing
    // =========================================================================

    @Test
    fun `processRpnPurchase null purchase calls subscriptionExpired`() = runTest {
        val existingSub = SubscriptionStatus()

        val result = RpnProxyManager.processRpnPurchase(null, existingSub)

        assertFalse(result)
        coVerify { mockStateMachine.subscriptionExpired() }
    }

    @Test
    fun `processRpnPurchase empty productId calls purchaseFailed`() = runTest {
        val purchase = makePurchaseDetail("")
        val existingSub = SubscriptionStatus()

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub)

        assertFalse(result)
        coVerify { mockStateMachine.purchaseFailed(any(), any()) }
    }

    @Test
    fun `processRpnPurchase fresh entitlement needed queries server`() = runTest {
        val purchase = makePurchaseDetail("proxy-yearly-2", payload = "")
        val existingSub = SubscriptionStatus().apply {
            accountExpiry = 0L
            billingExpiry = System.currentTimeMillis() + 86400000L
            developerPayload = ""
        }
        val serverPayload = "{\"ws\":{\"sessiontoken\":\"server-token\"}}"
        val updatedPurchase = purchase.copy(payload = serverPayload, expiryTime = System.currentTimeMillis() + 86400000L)

        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns true
        coEvery { mockBillingBackendClient.storedIdentityDidForCurrentEnv() } returns "did-1"
        coEvery { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) } returns updatedPurchase
        coEvery { mockSubscriptionStatusDb.updateDeveloperPayload(any(), any(), any()) } returns 1
        every { mockStateMachine.getSubscriptionData() } returns null
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        // isPayloadUsable resolves the session token through the tunnel entitlement
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns mockk {
            coEvery { token() } returns "server-token"
        }

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub)

        assertTrue(result)
        coVerify { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) }
    }

    @Test
    fun `processRpnPurchase payload valid skips server query`() = runTest {
        val validPayload = "{\"ws\":{\"sessiontoken\":\"valid-token\"}}"
        val purchase = makePurchaseDetail("proxy-yearly-2", payload = validPayload)
        val existingSub = SubscriptionStatus().apply {
            accountExpiry = System.currentTimeMillis() + 86400000L
            billingExpiry = System.currentTimeMillis() + 86400000L
        }

        // create mock entitlement from payload
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns mockk {
            coEvery { token() } returns "valid-token"
        }
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns true

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub)

        coVerify(exactly = 0) { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) }
    }

    @Test
    fun `processRpnPurchase server error falls back to DB payload`() = runTest {
        val purchase = makePurchaseDetail("proxy-yearly-2", payload = "")
        val dbPayload = "{\"ws\":{\"sessiontoken\":\"db-token\"}}"
        val existingSub = SubscriptionStatus().apply {
            accountExpiry = 0L
            billingExpiry = System.currentTimeMillis() + 86400000L
            developerPayload = dbPayload
        }

        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns true
        coEvery { mockBillingBackendClient.storedIdentityDidForCurrentEnv() } returns "did-1"
        coEvery { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) } throws RuntimeException("Server error")
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns mockk {
            coEvery { token() } returns "db-token"
        }
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub)

        assertTrue(result)
    }

    @Test
    fun `processRpnPurchase server payload updates state machine and DB`() = runTest {
        val purchase = makePurchaseDetail("proxy-yearly-2", payload = "")
        val serverPayload = "{\"ws\":{\"sessiontoken\":\"server-token\"}}"
        val existingSub = SubscriptionStatus().apply {
            accountExpiry = 0L
            billingExpiry = System.currentTimeMillis() + 86400000L
            developerPayload = ""
        }
        val updatedPurchase = purchase.copy(
            payload = serverPayload,
            expiryTime = System.currentTimeMillis() + 86400000L
        )
        val subData = SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = existingSub,
            purchaseDetail = updatedPurchase,
            lastUpdated = System.currentTimeMillis()
        )

        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns true
        coEvery { mockBillingBackendClient.storedIdentityDidForCurrentEnv() } returns "did-1"
        coEvery { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) } returns updatedPurchase
        every { mockStateMachine.getSubscriptionData() } returns subData
        coEvery { mockSubscriptionStatusDb.updateDeveloperPayload(any(), any(), any()) } returns 1
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns mockk {
            coEvery { token() } returns "server-token"
        }
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub)

        assertTrue(result)
        coVerify { mockSubscriptionStatusDb.updateDeveloperPayload(any(), eq(serverPayload), any()) }
    }

    @Test
    fun `processRpnPurchase restore reconciles missing DID before server query`() = runTest {
        val purchase = makePurchaseDetail("standard.tier").copy(accountId = "acc-restore-1")
        val existingSub = SubscriptionStatus().apply {
            accountExpiry = 0L
            billingExpiry = System.currentTimeMillis() + 86400000L
            developerPayload = ""
        }

        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns true
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc-restore-1", any(), false) } returns "did-minted-1"
        coEvery { mockBillingBackendClient.storedIdentityDidForCurrentEnv() } returns "did-minted-1"
        coEvery { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) } returns
            makePurchaseDetail("standard.tier", payload = "")
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns null

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub)

        assertFalse(result)
        coVerify(exactly = 1) { InAppBillingHandler.resolveDidForServerCalls("acc-restore-1", any(), false) }
        coVerify(exactly = 1) {
            InAppBillingHandler.queryEntitlementFromServer("acc-restore-1", "did-minted-1", any())
        }
    }

    @Test
    fun `processRpnPurchase unresolvable DID skips server query without surfacing error`() = runTest {
        val purchase = makePurchaseDetail("standard.tier").copy(accountId = "acc-restore-2")
        val existingSub = SubscriptionStatus().apply {
            accountExpiry = 0L
            billingExpiry = System.currentTimeMillis() + 86400000L
            developerPayload = ""
        }

        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns true
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc-restore-2", any(), false) } returns null
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns null

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub)

        assertFalse(result)
        // purchase flow must not surface sticky errors for an unresolvable DID
        verify(exactly = 0) { InAppBillingHandler.postDeviceNotRegisteredError(any(), any()) }
        coVerify(exactly = 0) { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) }
    }

    // =========================================================================
    // 3. Try Reactivate Linked Purchase
    // =========================================================================

    @Test
    fun `tryReactivateLinkedPurchase blank params returns false`() = runTest {
        assertFalse(RpnProxyManager.tryReactivateLinkedPurchase("", "did-1", "tok-1").reactivated)
        assertFalse(RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "", "tok-1").reactivated)
        assertFalse(RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "").reactivated)
    }

    @Test
    fun `tryReactivateLinkedPurchase token not in DB returns false`() = runTest {
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns null

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-1")

        assertFalse(result.reactivated)
    }

    @Test
    fun `tryReactivateLinkedPurchase server confirms valid reactivates`() = runTest {
        val linkedSub = SubscriptionStatus().apply { id = 17; purchaseToken = "tok-1"; productId = "proxy-yearly-2" }
        val linkedPD = makePurchaseDetail("proxy-yearly-2", purchaseToken = "tok-1")

        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns linkedSub
        every { mockStateMachine.createPurchaseDetailFromSubscription(linkedSub) } returns linkedPD
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } answers {
            QueryEntitlementResult.Success(linkedPD.copy(payload = "{\"ws\":{\"sessiontoken\":\"t\"}}"))
        }
        coEvery { mockStateMachine.reactivateLinkedPurchase(any()) } returns true
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns false
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-1")

        assertTrue(result.reactivated)
        assertEquals(17, result.rowId)
        coVerify(exactly = 1) { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") }
        coVerify { mockStateMachine.reactivateLinkedPurchase(any()) }
    }

    @Test
    fun `linked purchase recovery skips another valid current purchase without storing entitlement`() = runTest {
        val current = SubscriptionStatus().apply { purchaseToken = "tok-current" }
        every { mockStateMachine.getSubscriptionData() } returns
            SubscriptionStateMachineV2.SubscriptionData(current)
        every { mockStateMachine.hasValidSubscription() } returns true

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-linked")

        assertFalse(result.reactivated)
        assertNull(result.rowId)
        coVerify(exactly = 0) { mockSubscriptionStatusDb.getByPurchaseToken(any()) }
        coVerify(exactly = 0) { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) }
        coVerify(exactly = 0) { mockStateMachine.reactivateLinkedPurchase(any()) }
        coVerify(exactly = 0) { EncryptedFileManager.write(any(), any<String>(), any()) }
        coVerify(exactly = 0) { EncryptedFileManager.write(any(), any<ByteArray>(), any()) }
    }

    @Test
    fun `linked entitlement query is allowed when the current INAPP billing window ended`() = runTest {
        val current = SubscriptionStatus().apply {
            purchaseToken = "tok-expired-current"
            productId = InAppBillingHandler.ONE_TIME_PRODUCT_2YRS
            billingExpiry = System.currentTimeMillis() - 1000L
        }
        val linkedSub = SubscriptionStatus().apply { id = 19; purchaseToken = "tok-linked" }
        val linkedPD = makePurchaseDetail("proxy-yearly-2", purchaseToken = "tok-linked")
        every { mockStateMachine.getSubscriptionData() } returns SubscriptionStateMachineV2.SubscriptionData(current)
        every { mockStateMachine.hasValidSubscription() } returns true
        every { mockStateMachine.currentMachineState() } returns SubscriptionStateMachineV2.SubscriptionState.Active
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-linked") } returns linkedSub
        every { mockStateMachine.createPurchaseDetailFromSubscription(linkedSub) } returns linkedPD
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), "tok-linked") } returns
            QueryEntitlementResult.Success(linkedPD)
        coEvery { mockStateMachine.reactivateLinkedPurchase(linkedPD) } returns true

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-linked")

        assertTrue(result.reactivated)
        assertEquals(19, result.rowId)
        coVerify { mockBillingBackendClient.queryEntitlement("acc-1", "did-1", linkedPD, "tok-linked") }
        coVerify { mockStateMachine.reactivateLinkedPurchase(linkedPD) }
    }

    @Test
    fun `linked query still skips expired INAPP during server acknowledgement pending`() = runTest {
        val current = SubscriptionStatus().apply {
            purchaseToken = "tok-pending"
            productId = InAppBillingHandler.ONE_TIME_PRODUCT_2YRS
            billingExpiry = System.currentTimeMillis() - 1000L
        }
        every { mockStateMachine.getSubscriptionData() } returns SubscriptionStateMachineV2.SubscriptionData(current)
        every { mockStateMachine.hasValidSubscription() } returns false
        every { mockStateMachine.currentMachineState() } returns SubscriptionStateMachineV2.SubscriptionState.ServerAckPending

        assertFalse(RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-linked").reactivated)

        coVerify(exactly = 0) { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) }
    }

    @Test
    fun `linked reactivation returning false has no preserved row id`() = runTest {
        val linkedSub = SubscriptionStatus().apply { id = 18; purchaseToken = "tok-1" }
        val linkedPD = makePurchaseDetail("proxy-yearly-2", purchaseToken = "tok-1")
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns linkedSub
        every { mockStateMachine.createPurchaseDetailFromSubscription(linkedSub) } returns linkedPD
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Success(linkedPD)
        coEvery { mockStateMachine.reactivateLinkedPurchase(any()) } returns false

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-1")

        assertFalse(result.reactivated)
        assertNull(result.rowId)
        coVerify(exactly = 0) { EncryptedFileManager.write(any(), any<String>(), any()) }
        coVerify(exactly = 0) { EncryptedFileManager.write(any(), any<ByteArray>(), any()) }
    }

    @Test
    fun `tryReactivateLinkedPurchase server failure returns false`() = runTest {
        val linkedSub = SubscriptionStatus().apply { purchaseToken = "tok-1"; productId = "proxy-yearly-2" }
        val linkedPD = makePurchaseDetail("proxy-yearly-2", purchaseToken = "tok-1")

        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns linkedSub
        every { mockStateMachine.createPurchaseDetailFromSubscription(linkedSub) } returns linkedPD
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } answers {
            QueryEntitlementResult.Failure(linkedPD, null)
        }

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-1")
        assertFalse(result.reactivated)
    }

    @Test
    fun `tryReactivateLinkedPurchase server transient returns false`() = runTest {
        val linkedSub = SubscriptionStatus().apply { purchaseToken = "tok-1"; productId = "proxy-yearly-2" }
        val linkedPD = makePurchaseDetail("proxy-yearly-2", purchaseToken = "tok-1")

        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns linkedSub
        every { mockStateMachine.createPurchaseDetailFromSubscription(linkedSub) } returns linkedPD
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } answers {
            QueryEntitlementResult.Transient(linkedPD)
        }

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-1")
        assertFalse(result.reactivated)
    }

    @Test
    fun `tryReactivateLinkedPurchase server unauthorized returns false`() = runTest {
        val linkedSub = SubscriptionStatus().apply { purchaseToken = "tok-1" }
        val linkedPD = makePurchaseDetail("prd-1", purchaseToken = "tok-1")

        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns linkedSub
        every { mockStateMachine.createPurchaseDetailFromSubscription(linkedSub) } returns linkedPD
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } answers {
            QueryEntitlementResult.Unauthorized("acc-1", "did-1")
        }

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-1")
        assertFalse(result.reactivated)
    }

    @Test
    fun `tryReactivateLinkedPurchase server conflict returns false`() = runTest {
        val linkedSub = SubscriptionStatus().apply { purchaseToken = "tok-1" }
        val linkedPD = makePurchaseDetail("prd-1", purchaseToken = "tok-1")

        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns linkedSub
        every { mockStateMachine.createPurchaseDetailFromSubscription(linkedSub) } returns linkedPD
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } answers {
            QueryEntitlementResult.Conflict
        }

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-1")
        assertFalse(result.reactivated)
    }

    @Test
    fun `tryReactivateLinkedPurchase db exception returns false`() = runTest {
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } throws RuntimeException("DB error")

        val result = RpnProxyManager.tryReactivateLinkedPurchase("acc-1", "did-1", "tok-1")
        assertFalse(result.reactivated)
    }

    // =========================================================================
    // 4. Server Enable / Disable
    // =========================================================================

    @Test
    fun `enableWinServer empty key returns false`() = runTest {
        val result = RpnProxyManager.enableWinServer("")
        assertFalse(result.first)
    }

    @Test
    fun `enableWinServer server not found returns false`() = runTest {
        val result = RpnProxyManager.enableWinServer("nonexistent-key")
        assertFalse(result.first)
    }

    @Test
    fun `enableWinServer already enabled returns true`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", isEnabled = true)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)

        val result = RpnProxyManager.enableWinServer("nyc-key")

        assertTrue(result.first)
        assertEquals("Server already enabled", result.second)
    }

    @Test
    fun `enableWinServer success updates DB and cache`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", isEnabled = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)

        coEvery { VpnController.addNewWinServer("nyc-key") } returns Pair(true, "")
        coEvery { mockCountryConfigRepo.update(config) } returns Unit
        coEvery { mockCountryConfigRepo.incrementSelectionCount("nyc-key") } returns Unit

        val result = RpnProxyManager.enableWinServer("nyc-key")

        assertTrue(result.first)
        coVerify { mockCountryConfigRepo.update(config) }
        coVerify { mockCountryConfigRepo.incrementSelectionCount("nyc-key") }
        assertTrue(config.isEnabled)
    }

    @Test
    fun `enableWinServer VpnController failure propagates`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", isEnabled = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)

        coEvery { VpnController.addNewWinServer("nyc-key") } returns Pair(false, "Tunnel error")

        val result = RpnProxyManager.enableWinServer("nyc-key")

        assertFalse(result.first)
        assertFalse(config.isEnabled)
    }

    @Test
    fun `enableWinServer DB failure reverts cache`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", isEnabled = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)

        coEvery { VpnController.addNewWinServer("nyc-key") } returns Pair(true, "")
        coEvery { mockCountryConfigRepo.update(config) } throws RuntimeException("DB error")

        val result = RpnProxyManager.enableWinServer("nyc-key")

        assertFalse(result.first)
        // Cache should be reverted
        assertFalse(config.isEnabled)
    }

    @Test
    fun `disableWinServer empty key returns false`() = runTest {
        val result = RpnProxyManager.disableWinServer("")
        assertFalse(result.first)
    }

    @Test
    fun `disableWinServer server not found returns false`() = runTest {
        val result = RpnProxyManager.disableWinServer("nonexistent-key")
        assertFalse(result.first)
    }

    @Test
    fun `disableWinServer success updates DB and cache`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", isEnabled = true)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)

        coEvery { VpnController.removeWinServer("nyc-key") } returns Pair(true, "")
        coEvery { mockCountryConfigRepo.update(config) } returns Unit

        val result = RpnProxyManager.disableWinServer("nyc-key")

        assertTrue(result.first)
        assertFalse(config.isEnabled)
    }

    @Test
    fun `disableWinServer DB failure reverts cache`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", isEnabled = true)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)

        coEvery { VpnController.removeWinServer("nyc-key") } returns Pair(true, "")
        coEvery { mockCountryConfigRepo.update(config) } throws RuntimeException("DB error")

        val result = RpnProxyManager.disableWinServer("nyc-key")

        assertFalse(result.first)
        // Cache should be reverted back to enabled
        assertTrue(config.isEnabled)
    }

    // =========================================================================
    // 5. Server Property Setters (Hop, Lockdown, CatchAll, MobileOnly, Ssid)
    // =========================================================================

    @Test
    fun `setHopForWinServer empty key returns early`() = runTest {
        coEvery { VpnController.handleRpnHop(any(), any()) } returns Pair(true, "")

        RpnProxyManager.setHopForWinServer("", true)
        coVerify(exactly = 0) { mockCountryConfigRepo.update(any()) }
    }

    @Test
    fun `setHopForWinServer server not found returns early`() = runTest {
        RpnProxyManager.setHopForWinServer("nonexistent", true)
        coVerify(exactly = 0) { mockCountryConfigRepo.update(any()) }
    }

    @Test
    fun `setHopForWinServer success updates DB and tunnel`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", hopEnabled = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { mockCountryConfigRepo.update(config) } returns Unit
        coEvery { VpnController.handleRpnHop("nyc-key", true) } returns Pair(true, "")

        RpnProxyManager.setHopForWinServer("nyc-key", true)

        assertTrue(config.hopEnabled)
        coVerify { mockCountryConfigRepo.update(config) }
        coVerify { VpnController.handleRpnHop("nyc-key", true) }
    }

    @Test
    fun `setHopForWinServer DB failure reverts cache`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", hopEnabled = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { mockCountryConfigRepo.update(config) } throws RuntimeException("DB error")

        RpnProxyManager.setHopForWinServer("nyc-key", true)

        assertFalse(config.hopEnabled) // reverted
    }

    @Test
    fun `setLockdownForWinServer empty key returns early`() = runTest {
        RpnProxyManager.setLockdownForWinServer("", true)
        coVerify(exactly = 0) { mockCountryConfigRepo.update(any()) }
    }

    @Test
    fun `setLockdownForWinServer not found returns early`() = runTest {
        RpnProxyManager.setLockdownForWinServer("nonexistent", true)
        coVerify(exactly = 0) { mockCountryConfigRepo.update(any()) }
    }

    @Test
    fun `setLockdownForWinServer success`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", lockdown = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { mockCountryConfigRepo.update(config) } returns Unit

        RpnProxyManager.setLockdownForWinServer("nyc-key", true)

        assertTrue(config.lockdown)
        coVerify { mockCountryConfigRepo.update(config) }
    }

    @Test
    fun `setLockdownForWinServer DB failure reverts`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", lockdown = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { mockCountryConfigRepo.update(config) } throws RuntimeException("DB error")

        RpnProxyManager.setLockdownForWinServer("nyc-key", true)

        assertFalse(config.lockdown) // reverted
    }

    @Test
    fun `setCatchAllForWinServer enables inactive server`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", isEnabled = false, catchAll = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { VpnController.addNewWinServer("nyc-key") } returns Pair(true, "")
        coEvery { mockCountryConfigRepo.update(config) } returns Unit

        RpnProxyManager.setCatchAllForWinServer("nyc-key", true)

        assertTrue(config.isEnabled)
        assertTrue(config.catchAll)
    }

    @Test
    fun `setCatchAllForWinServer fails to enable inactive server returns early`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", isEnabled = false, catchAll = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { VpnController.addNewWinServer("nyc-key") } returns Pair(false, "Tunnel error")

        RpnProxyManager.setCatchAllForWinServer("nyc-key", true)

        assertFalse(config.catchAll)
        coVerify(exactly = 0) { mockCountryConfigRepo.update(any()) }
    }

    @Test
    fun `setCatchAllForWinServer DB failure reverts`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", isEnabled = true, catchAll = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { mockCountryConfigRepo.update(config) } throws RuntimeException("DB error")

        RpnProxyManager.setCatchAllForWinServer("nyc-key", true)

        assertFalse(config.catchAll) // reverted
    }

    @Test
    fun `setMobileOnlyForWinServer success`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", mobileOnly = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { mockCountryConfigRepo.update(config) } returns Unit

        RpnProxyManager.setMobileOnlyForWinServer("nyc-key", true)

        assertTrue(config.mobileOnly)
        coVerify { mockCountryConfigRepo.update(config) }
    }

    @Test
    fun `setMobileOnlyForWinServer DB failure reverts`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", mobileOnly = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { mockCountryConfigRepo.update(config) } throws RuntimeException("DB error")

        RpnProxyManager.setMobileOnlyForWinServer("nyc-key", true)

        assertFalse(config.mobileOnly) // reverted
    }

    @Test
    fun `setSsidEnabledForWinServer success`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", ssidBased = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { mockCountryConfigRepo.update(config) } returns Unit

        RpnProxyManager.setSsidEnabledForWinServer("nyc-key", true)

        assertTrue(config.ssidBased)
        coVerify { mockCountryConfigRepo.update(config) }
    }

    @Test
    fun `setSsidEnabledForWinServer DB failure reverts`() = runTest {
        val config = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key", ssidBased = false)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(config)
        coEvery { mockCountryConfigRepo.update(config) } throws RuntimeException("DB error")

        RpnProxyManager.setSsidEnabledForWinServer("nyc-key", true)

        assertFalse(config.ssidBased) // reverted
    }

    // =========================================================================
    // 6. syncWinServers
    // =========================================================================

    @Test
    fun `syncWinServers cleans up stale proxy mappings and protects AUTO`() = runTest {
        val stale = "stale-key"
        val existing = listOf(
            CountryConfig(id = RpnProxyManager.AUTO_SERVER_ID, cc = RpnProxyManager.AUTO_COUNTRY_CODE, key = RpnProxyManager.AUTO_SERVER_ID),
            CountryConfig(id = "us-1", cc = "US", key = stale)
        )
        val incoming = setOf(CountryConfig(id = "in-1", cc = "IN", key = "india-key"))

        coEvery { mockCountryConfigRepo.getAllConfigs() } returns existing
        coEvery { mockCountryConfigRepo.syncServers(any()) } returns 1
        coEvery { ProxyManager.removeProxyId(any()) } just Runs

        RpnProxyManager.syncWinServers(incoming)

        coVerify { ProxyManager.removeProxyId(Backend.RpnWin + stale) }
    }

    @Test
    fun `syncWinServers empty server list clears DB except AUTO`() = runTest {
        coEvery { mockCountryConfigRepo.syncServers(emptyList()) } returns 0
        coEvery { mockCountryConfigRepo.getAllConfigs() } returns emptyList()

        RpnProxyManager.syncWinServers(emptySet())

        coVerify { mockCountryConfigRepo.syncServers(emptyList()) }
    }

    // =========================================================================
    // 7. Config Evaluation (getAllPossibleConfigIdsForApp)
    // =========================================================================

    @Test
    fun `getAllPossibleConfigIdsForApp respects network eligibility`() = runTest {
        val cfgMob = CountryConfig(id = "c1", cc = "US", key = "k-mob", mobileOnly = true, isEnabled = true, catchAll = true)
        val cfgAny = CountryConfig(id = "c2", cc = "IN", key = "k-any", mobileOnly = false, isEnabled = true, catchAll = true)

        every { ProxyManager.getProxyIdsForApp(any()) } returns emptySet()
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").addAll(listOf(cfgMob, cfgAny))

        // WiFi
        val idsWifi = RpnProxyManager.getAllPossibleConfigIdsForApp(1, "1.1.1.1", 80, "", false, "")
        assertTrue(idsWifi.contains(Backend.RpnWin + "k-any"))
        assertFalse(idsWifi.contains(Backend.RpnWin + "k-mob"))

        // Mobile
        val idsMob = RpnProxyManager.getAllPossibleConfigIdsForApp(1, "1.1.1.1", 80, "", true, "")
        assertTrue(idsMob.contains(Backend.RpnWin + "k-mob"))
    }

    @Test
    fun `getAllPossibleConfigIdsForApp app-specific configs take priority`() = runTest {
        val appConfig = CountryConfig(id = "c1", cc = "US", key = "app-key", isEnabled = true, catchAll = false)
        val catchAllConfig = CountryConfig(id = "c2", cc = "IN", key = "catchall-key", isEnabled = true, catchAll = true)

        every { ProxyManager.getProxyIdsForApp(100) } returns setOf(Backend.RpnWin + "app-key")
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").addAll(listOf(appConfig, catchAllConfig))

        val ids = RpnProxyManager.getAllPossibleConfigIdsForApp(100, "1.1.1.1", 80, "", false, "")

        assertTrue(ids.contains(Backend.RpnWin + "app-key"))
    }

    @Test
    fun `auto app mapping routes through win and honors auto lockdown`() = runTest {
        val auto = CountryConfig(
            id = RpnProxyManager.AUTO_SERVER_ID,
            cc = RpnProxyManager.AUTO_COUNTRY_CODE,
            key = RpnProxyManager.AUTO_SERVER_ID,
            isEnabled = true,
            catchAll = false,
            lockdown = true
        )
        val other = CountryConfig(id = "c2", cc = "IN", key = "other", isEnabled = true, catchAll = true)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").addAll(listOf(auto, other))
        every { ProxyManager.getProxyIdsForApp(100) } returns
            setOf(Backend.RpnWin + RpnProxyManager.AUTO_SERVER_ID)
        val win = mockk<com.celzero.firestack.backend.Proxy>()
        every { win.id() } returns Backend.RpnWin
        coEvery { VpnController.getWinByKey("") } returns win

        val ids = RpnProxyManager.getAllPossibleConfigIdsForApp(100, "1.1.1.1", 80, "", false, "")
        assertEquals(listOf(Backend.RpnWin), ids)
    }

    @Test
    fun `getAllPossibleConfigIdsForApp lockdown blocks all configs`() = runTest {
        val lockdownConfig = CountryConfig(id = "c1", cc = "US", key = "lockdown-key", isEnabled = true, lockdown = true)
        val catchAllConfig = CountryConfig(id = "c2", cc = "IN", key = "catchall-key", isEnabled = true, catchAll = true)

        every { ProxyManager.getProxyIdsForApp(100) } returns setOf(Backend.RpnWin + "lockdown-key")
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").addAll(listOf(lockdownConfig, catchAllConfig))

        val ids = RpnProxyManager.getAllPossibleConfigIdsForApp(100, "1.1.1.1", 80, "", false, "")

        // Lockdown early-return strips the Backend.RpnWin prefix so only the lockdown
        // app-specific config id is returned without appending catch-all configs.
        assertEquals(
            setOf(Backend.RpnWin + "lockdown-key"),
            ids.toSet()
        )
    }

    @Test
    fun `processRpnPurchase with autoEnableRpn false stores entitlement without re-enabling stopped RPN`() = runTest {
        val futureExpiry = System.currentTimeMillis() + 86_400_000L
        val validPayload = "{\"ws\":{\"sessiontoken\":\"sess-manual-stop\"}}"
        val purchase = makePurchaseDetail(
            "standard.tier",
            purchaseToken = "tok-manual-stop",
            payload = validPayload
        ).copy(expiryTime = futureExpiry)
        val existingSub = SubscriptionStatus().apply {
            accountExpiry = futureExpiry
            billingExpiry = futureExpiry
            developerPayload = validPayload
        }
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockStateMachine.hasValidSubscription() } returns true
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns mockk {
            coEvery { token() } returns "sess-manual-stop"
        }
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub, autoEnableRpn = false)

        assertTrue(result)
        coVerify(exactly = 1) { EncryptedFileManager.write(any(), any<ByteArray>(), any()) }
        verify(exactly = 0) { mockPersistentState.rpnState = RpnProxyManager.RpnState.ENABLED.id }
        coVerify(exactly = 0) { VpnController.handleRpnProxies() }
    }

    @Test
    fun `option A - RPN not-equal only SSID rule stays eligible on mobile and ethernet and fails closed on unknown wifi`() = runTest {
        val exclJson = """[{"name":"HomeWiFi","type":"notequal_exact"}]"""
        val cfg = CountryConfig(
            id = "US-NYC", cc = "US", key = "us-nyc", isEnabled = true, catchAll = true,
            mobileOnly = false, ssidBased = true, ssids = exclJson
        )
        every { ProxyManager.getProxyIdsForApp(any()) } returns emptySet()
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(cfg)

        val mobileIds = RpnProxyManager.getAllPossibleConfigIdsForApp(
            1, "1.1.1.1", 80, "", usesMobileNw = true, ssid = "",
            isWifiActive = false, hasActiveNetwork = true
        )
        assertTrue(mobileIds.contains(Backend.RpnWin + "us-nyc"))

        val ethernetIds = RpnProxyManager.getAllPossibleConfigIdsForApp(
            1, "1.1.1.1", 80, "", usesMobileNw = false, ssid = "",
            isWifiActive = false, hasActiveNetwork = true
        )
        assertTrue(ethernetIds.contains(Backend.RpnWin + "us-nyc"))

        val unknownWifiIds = RpnProxyManager.getAllPossibleConfigIdsForApp(
            1, "1.1.1.1", 80, "", usesMobileNw = false, ssid = "",
            isWifiActive = true, hasActiveNetwork = true
        )
        assertFalse(unknownWifiIds.contains(Backend.RpnWin + "us-nyc"))

        val homeWifiIds = RpnProxyManager.getAllPossibleConfigIdsForApp(
            1, "1.1.1.1", 80, "", usesMobileNw = false, ssid = "HomeWiFi",
            isWifiActive = true, hasActiveNetwork = true
        )
        assertFalse(homeWifiIds.contains(Backend.RpnWin + "us-nyc"))
    }

    @Test
    fun `regression since e211731 - disabled RPN server with stale lockdown does not block app when AUTO always-on is enabled`() = runTest {
        val auto = CountryConfig(
            id = RpnProxyManager.AUTO_SERVER_ID,
            cc = RpnProxyManager.AUTO_COUNTRY_CODE,
            key = RpnProxyManager.AUTO_SERVER_ID,
            isEnabled = true,
            catchAll = true,
            lockdown = true
        )
        val disabledServer = CountryConfig(
            id = "US-NYC",
            cc = "US",
            key = "us-nyc",
            isEnabled = false,
            catchAll = false,
            lockdown = true,
            ssidBased = true,
            ssids = ""
        )
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache")
            .addAll(listOf(auto, disabledServer))
        every { ProxyManager.getProxyIdsForApp(10238) } returns setOf(Backend.RpnWin + "us-nyc")
        val win = mockk<com.celzero.firestack.backend.Proxy> {
            every { id() } returns Backend.RpnWin
        }
        coEvery { VpnController.getWinByKey("") } returns win

        val ids = RpnProxyManager.getAllPossibleConfigIdsForApp(
            10238, "", 0, "b67f7794189c.edge.sdk.awswaf.com",
            usesMobileNw = true, ssid = "", isWifiActive = false, hasActiveNetwork = true
        )

        assertFalse("Disabled RPN config must not return Block", ids.contains(Backend.Block))
        assertEquals(listOf(Backend.RpnWin), ids)
    }

    @Test
    fun `regression since e211731 - app mapped to winAUTO when getWinByKey returns null does not return Block`() = runTest {
        val auto = CountryConfig(
            id = RpnProxyManager.AUTO_SERVER_ID,
            cc = RpnProxyManager.AUTO_COUNTRY_CODE,
            key = RpnProxyManager.AUTO_SERVER_ID,
            isEnabled = true,
            catchAll = true,
            lockdown = true
        )
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(auto)
        every { ProxyManager.getProxyIdsForApp(10238) } returns
            setOf(Backend.RpnWin + RpnProxyManager.AUTO_SERVER_ID)
        coEvery { VpnController.getWinByKey("") } returns null
        coEvery { VpnController.getWinProxyId() } returns null

        val ids = RpnProxyManager.getAllPossibleConfigIdsForApp(
            10238, "", 0, "b67f7794189c.edge.sdk.awswaf.com",
            usesMobileNw = true, ssid = "", isWifiActive = false, hasActiveNetwork = true
        )

        assertFalse("Transient null getWinByKey must not return Block", ids.contains(Backend.Block))
        assertEquals(emptyList<String>(), ids)
    }

    @Test
    fun `regression since e211731 - relayed app-mapped RPN location on cellular when AUTO has ssidBased does not return Block`() = runTest {
        val auto = CountryConfig(
            id = RpnProxyManager.AUTO_SERVER_ID,
            cc = RpnProxyManager.AUTO_COUNTRY_CODE,
            key = RpnProxyManager.AUTO_SERVER_ID,
            isEnabled = true,
            catchAll = true,
            lockdown = true,
            ssidBased = true,
            ssids = ""
        )
        val relayed = CountryConfig(
            id = "US-NYC",
            cc = "US",
            key = "us-nyc",
            isEnabled = true,
            catchAll = false,
            lockdown = true,
            hopEnabled = true,
            mobileOnly = false,
            ssidBased = false
        )
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache")
            .addAll(listOf(auto, relayed))
        every { ProxyManager.getProxyIdsForApp(10238) } returns setOf(Backend.RpnWin + "us-nyc")
        val win = mockk<com.celzero.firestack.backend.Proxy> {
            every { id() } returns Backend.RpnWin
        }
        coEvery { VpnController.getWinByKey("") } returns win

        val ids = RpnProxyManager.getAllPossibleConfigIdsForApp(
            10238, "", 0, "b67f7794189c.edge.sdk.awswaf.com",
            usesMobileNw = true, ssid = "", isWifiActive = false, hasActiveNetwork = true
        )

        assertFalse("Relayed location with own flags unrestricted must not return Block on cellular", ids.contains(Backend.Block))
        assertEquals(listOf(Backend.RpnWin + "us-nyc"), ids)
    }

    @Test
    fun `disabled RPN server without automation falls through to catch-all AUTO instead of returning disabled config or Block`() = runTest {
        val auto = CountryConfig(
            id = RpnProxyManager.AUTO_SERVER_ID,
            cc = RpnProxyManager.AUTO_COUNTRY_CODE,
            key = RpnProxyManager.AUTO_SERVER_ID,
            isEnabled = true,
            catchAll = true,
            lockdown = true
        )
        val disabledServer = CountryConfig(
            id = "US-NYC",
            cc = "US",
            key = "us-nyc",
            isEnabled = false,
            catchAll = false,
            lockdown = true,
            mobileOnly = false,
            ssidBased = false
        )
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache")
            .addAll(listOf(auto, disabledServer))
        every { ProxyManager.getProxyIdsForApp(10235) } returns setOf(Backend.RpnWin + "us-nyc")
        val win = mockk<com.celzero.firestack.backend.Proxy> {
            every { id() } returns Backend.RpnWin
        }
        coEvery { VpnController.getWinByKey("") } returns win

        val ids = RpnProxyManager.getAllPossibleConfigIdsForApp(
            10235, "57.144.253.33", 80, "",
            usesMobileNw = true, ssid = "", isWifiActive = false, hasActiveNetwork = true
        )

        assertFalse(ids.contains(Backend.Block))
        assertFalse(ids.contains(Backend.RpnWin + "us-nyc"))
        assertEquals(listOf(Backend.RpnWin), ids)
    }

    @Test
    fun `legacy AUTO alias mappings (win, winStar) resolve via AUTO when active and never return Block when null`() = runTest {
        val auto = CountryConfig(
            id = RpnProxyManager.AUTO_SERVER_ID,
            cc = RpnProxyManager.AUTO_COUNTRY_CODE,
            key = RpnProxyManager.AUTO_SERVER_ID,
            isEnabled = true,
            catchAll = true,
            lockdown = true
        )
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(auto)
        val win = mockk<com.celzero.firestack.backend.Proxy> {
            every { id() } returns Backend.RpnWin
        }

        for (aliasPid in listOf(Backend.RpnWin, Backend.RpnWin + "**", Backend.RpnWin + "??")) {
            every { ProxyManager.getProxyIdsForApp(10235) } returns setOf(aliasPid)
            coEvery { VpnController.getWinByKey("") } returns win
            val activeIds = RpnProxyManager.getAllPossibleConfigIdsForApp(
                10235, "57.144.253.33", 80, "",
                usesMobileNw = true, ssid = "", isWifiActive = false, hasActiveNetwork = true
            )
            assertEquals(listOf(Backend.RpnWin), activeIds)

            coEvery { VpnController.getWinByKey("") } returns null
            coEvery { VpnController.getWinProxyId() } returns null
            val nullWinIds = RpnProxyManager.getAllPossibleConfigIdsForApp(
                10235, "57.144.253.33", 80, "",
                usesMobileNw = true, ssid = "", isWifiActive = false, hasActiveNetwork = true
            )
            assertEquals(emptyList<String>(), nullWinIds)
        }
    }

    // =========================================================================
    // 8. Payload Parsing (extractWsObject, getExpiryFromPayload)
    // =========================================================================

    @Test
    fun `extractWsObject empty payload returns null`() {
        assertNull(RpnProxyManager.extractWsObject(""))
    }

    @Test
    fun `extractWsObject shape2 top-level ws`() {
        val payload = """{"ws":{"cid":"cid1","sessiontoken":"tok1","expiry":"2028-05-09T05:01:46.547Z"}}"""
        val bytes = RpnProxyManager.extractWsObject(payload)
        assertNotNull(bytes)
        val str = String(bytes!!)
        assertTrue(str.contains("cid1"))
        assertTrue(str.contains("tok1"))
    }

    @Test
    fun `extractWsObject shape1 nested developerPayload`() {
        // Shape 1: full purchase originalJson: developerPayload is a string that itself is JSON
        val innerWs = """{"ws":{"cid":"cid1","sessiontoken":"tok1"}}"""
        val payload = """{"developerPayload":"${innerWs.replace("\"", "\\\"")}"}"""
        val bytes = RpnProxyManager.extractWsObject(payload)
        assertNotNull(bytes)
        val str = String(bytes!!)
        assertTrue(str.contains("cid1"))
        assertTrue(str.contains("tok1"))
    }

    @Test
    fun `extractWsObject invalid json returns null`() {
        assertNull(RpnProxyManager.extractWsObject("not-json"))
    }

    @Test
    fun `getExpiryFromPayload valid payload returns timestamp`() = runTest {
        val futureIso = System.currentTimeMillis() + 10 * 60 * 60 * 1000
        val payload = """{"ws":{"sessiontoken":"tok1","expiry":"$futureIso"}}"""

        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns mockk {
            coEvery { expiry() } returns futureIso
        }
        coEvery { mockBillingBackendClient.storedIdentityDidForCurrentEnv() } returns "did-1"

        val expiry = RpnProxyManager.getExpiryFromPayload(payload)
        assertNotNull(expiry)
        assertTrue(expiry!! > 0L)
    }

    @Test
    fun `getExpiryFromPayload empty payload returns null`() = runTest {
        val expiry = RpnProxyManager.getExpiryFromPayload("")

        assertNull(expiry)
    }

    // =========================================================================
    // 9b. Local entitlement freshness (isWsBytesEntitlementCurrent)
    // =========================================================================

    private fun isoUtc(epochMs: Long): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return fmt.format(java.util.Date(epochMs)) + ".000Z"
    }

    private fun wsJson(
        token: String = "tok1",
        expiryMs: Long? = null,
        status: String? = null,
        cid: String = "cid1"
    ): ByteArray {
        val fields = mutableListOf<String>()
        if (cid.isNotBlank()) fields.add("\"cid\":\"$cid\"")
        if (token.isNotEmpty()) fields.add("\"sessiontoken\":\"$token\"")
        if (expiryMs != null) fields.add("\"expiry\":\"${isoUtc(expiryMs)}\"")
        if (status != null) fields.add("\"status\":\"$status\"")
        return """{${fields.joinToString(",")}}""".toByteArray()
    }

    @Test
    fun `ws entitlement current with future expiry`() {
        val bytes = wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L)
        assertTrue(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement with zulu expiry and no fraction is current`() {
        val futureIso = isoUtc(System.currentTimeMillis() + 86_400_000L).removeSuffix(".000Z") + "Z"
        val bytes = """{"cid":"cid1","sessiontoken":"tok1","expiry":"$futureIso"}""".toByteArray()
        assertTrue(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement with positive offset expiry is parsed`() {
        // "+05:30" decodes a UTC-naive stamp 11h ahead of now to ~now+5h30m (current)
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val naive = fmt.format(java.util.Date(System.currentTimeMillis() + 11 * 60 * 60 * 1000L))
        val bytes = """{"cid":"cid1","sessiontoken":"tok1","expiry":"${naive}+05:30"}""".toByteArray()
        assertTrue(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement with fraction and positive offset keeps the offset`() {
        // the offset must survive fraction stripping
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val naive = fmt.format(java.util.Date(System.currentTimeMillis() + 11 * 60 * 60 * 1000L))
        val bytes = """{"cid":"cid1","sessiontoken":"tok1","expiry":"$naive.123+05:30"}""".toByteArray()
        assertTrue(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement with fraction and negative offset keeps the offset`() {
        // "-05:00" decodes the UTC-naive stamp 6h ahead of now to ~now+11h (current)
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val naive = fmt.format(java.util.Date(System.currentTimeMillis() + 6 * 60 * 60 * 1000L))
        val bytes = """{"cid":"cid1","sessiontoken":"tok1","expiry":"$naive.123-05:00"}""".toByteArray()
        assertTrue(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement with fraction and offset in the past is not current`() {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val naive = fmt.format(java.util.Date(System.currentTimeMillis() - 86_400_000L))
        val bytes = """{"cid":"cid1","sessiontoken":"tok1","expiry":"$naive.123+05:30"}""".toByteArray()
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement negative offset flips a past naive stamp to current`() {
        // discriminates the offset-first parse: dropping the offset decodes this to now-2h (expired)
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val naive = fmt.format(java.util.Date(System.currentTimeMillis() - 2 * 60 * 60 * 1000L))
        val bytes = """{"cid":"cid1","sessiontoken":"tok1","expiry":"$naive.000-05:00"}""".toByteArray()
        assertTrue(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement with zero expiry is not current`() {
        val bytes = """{"cid":"cid1","sessiontoken":"tok1","expiry":"1970-01-01T00:00:00.000Z"}""".toByteArray()
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement expired with past expiry`() {
        val bytes = wsJson(expiryMs = System.currentTimeMillis() - 86_400_000L)
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement with expired status is not current even if expiry is future`() {
        val bytes = wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L, status = "expired")
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement without sessiontoken is not current`() {
        val bytes = wsJson(token = "", expiryMs = System.currentTimeMillis() + 86_400_000L)
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement without expiry is not current`() {
        val bytes = wsJson()
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement with malformed expiry is not current`() {
        val bytes = """{"cid":"cid1","sessiontoken":"tok1","expiry":"not-a-date"}""".toByteArray()
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent(bytes))
    }

    @Test
    fun `ws entitlement malformed json is not current`() {
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent("not-json".toByteArray()))
    }

    @Test
    fun `ws entitlement null or empty bytes are not current`() {
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent(null))
        assertFalse(RpnProxyManager.isWsBytesEntitlementCurrent(ByteArray(0)))
    }

    @Test
    fun `payload entitlement current resolves shape-1 payload`() {
        val futureIso = isoUtc(System.currentTimeMillis() + 86_400_000L)
        val innerWs = """{"ws":{"sessiontoken":"tok1","expiry":"$futureIso"}}"""
        val payload = """{"developerPayload":"${innerWs.replace("\"", "\\\"")}"}"""
        assertTrue(RpnProxyManager.isPayloadEntitlementCurrent(payload))
        assertFalse(RpnProxyManager.isPayloadEntitlementCurrent(""))
    }

    // =========================================================================
    // 10. Win Servers Cache
    // =========================================================================

    @Test
    fun `getWinServers returns cached real servers`() = runTest {
        val real = CountryConfig(id = "us-nyc", cc = "US", key = "nyc-key")
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").addAll(listOf(real))

        val servers = RpnProxyManager.getWinServers()

        assertTrue(servers.isNotEmpty())
        assertTrue(servers.any { it.id != RpnProxyManager.AUTO_SERVER_ID })
    }

    @Test
    fun `getWinServers falls back to DB when cache has only AUTO`() = runTest {
        val auto = CountryConfig(id = RpnProxyManager.AUTO_SERVER_ID, cc = RpnProxyManager.AUTO_COUNTRY_CODE, key = RpnProxyManager.AUTO_SERVER_ID)
        val dbReal = CountryConfig(id = "de-fra", cc = "DE", key = "fra-key")
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(auto)
        coEvery { mockCountryConfigRepo.getAllConfigs() } returns listOf(auto, dbReal)

        val servers = RpnProxyManager.getWinServers()

        assertTrue(servers.isNotEmpty())
        assertTrue(servers.any { it.id == "de-fra" })
    }

    // =========================================================================
    // 10. AUTO Server
    // =========================================================================

    @Test
    fun `ensureAutoServerExists creates AUTO when missing`() = runTest {
        // production queries both exact and lowercase variants; both must be empty
        coEvery { mockCountryConfigRepo.getById(RpnProxyManager.AUTO_SERVER_ID) } returns null
        coEvery { mockCountryConfigRepo.getById(RpnProxyManager.AUTO_SERVER_ID.lowercase()) } returns null
        coEvery { mockCountryConfigRepo.insert(any()) } returns Unit

        RpnProxyManager.ensureAutoServerExists()

        coVerify { mockCountryConfigRepo.insert(match { it.id == RpnProxyManager.AUTO_SERVER_ID }) }
    }

    @Test
    fun `getAutoServer returns cached AUTO`() = runTest {
        val auto = CountryConfig(id = RpnProxyManager.AUTO_SERVER_ID, cc = RpnProxyManager.AUTO_COUNTRY_CODE, key = RpnProxyManager.AUTO_SERVER_ID)
        getPrivateField<MutableList<CountryConfig>>(RpnProxyManager, "winServersCache").add(auto)

        val result = RpnProxyManager.getAutoServer()
        assertNotNull(result)
        assertEquals(RpnProxyManager.AUTO_SERVER_ID, result!!.id)
    }

    // =========================================================================
    // 11. updateBillingAndAccountExpiry
    // =========================================================================

    @Test
    fun `updateBillingAndAccountExpiry both zero returns false`() = runTest {
        val result = RpnProxyManager.updateBillingAndAccountExpiry(0L, 0L)
        assertFalse(result)
    }

    @Test
    fun `updateBillingAndAccountExpiry no active sub returns false`() = runTest {
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns null

        val result = RpnProxyManager.updateBillingAndAccountExpiry(1000L, 0L)
        assertFalse(result)
    }

    @Test
    fun `updateBillingAndAccountExpiry success`() = runTest {
        val sub = SubscriptionStatus().apply { id = 1 }
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns sub
        coEvery { mockSubscriptionStatusDb.updateBillingExpiry(1, 1000L, any()) } returns 1
        coEvery { mockSubscriptionStatusDb.updateAccountExpiry(1, 2000L, any()) } returns 1

        val result = RpnProxyManager.updateBillingAndAccountExpiry(1000L, 2000L)
        assertTrue(result)
    }

    @Test
    fun `updateBillingAndAccountExpiry partial failure`() = runTest {
        val sub = SubscriptionStatus().apply { id = 1 }
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns sub
        coEvery { mockSubscriptionStatusDb.updateBillingExpiry(1, 1000L, any()) } returns 0 // failure

        val result = RpnProxyManager.updateBillingAndAccountExpiry(1000L, 0L)
        assertFalse(result)
    }

    // =========================================================================
    // 12. fetchAndConstructWinLocations
    // =========================================================================

    @Test
    fun `fetchAndConstructWinLocations null props returns empty`() = runTest {
        coEvery { VpnController.getRpnProps(RpnProxyManager.RpnType.WIN) } returns Pair(null, "")

        val (servers, _) = RpnProxyManager.fetchAndConstructWinLocations()

        assertTrue(servers.isEmpty())
    }

    // =========================================================================
    // 13. Update Subscription State (Cancelled / Revoked)
    // =========================================================================

    @Test
    fun `updateCancelledSubscription empty params returns false`() = runTest {
        assertFalse(RpnProxyManager.updateCancelledSubscription("", "tok-1"))
        assertFalse(RpnProxyManager.updateCancelledSubscription("acc-1", ""))
    }

    @Test
    fun `updateCancelledSubscription success handles cancellation`() = runTest {
        // updateCancelledSubscription verifies the DB row actually reflects the
        // cancellation (rather than assuming the state machine event was applied),
        // so the post-event row must reflect a terminal (cancelled) state.
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns SubscriptionStatus().apply {
            purchaseToken = "tok-1"
            status = SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
        }

        val result = RpnProxyManager.updateCancelledSubscription("acc-1", "tok-1")
        assertTrue(result)
    }

    @Test
    fun `updateCancelledSubscription returns false when db row not cancelled`() = runTest {
        // e.g. the state machine dropped the event because no transition matched
        // the current state - the caller must not falsely report success.
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns SubscriptionStatus().apply {
            purchaseToken = "tok-1"
            status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
        }

        val result = RpnProxyManager.updateCancelledSubscription("acc-1", "tok-1")
        assertFalse(result)
    }

    @Test
    fun `updateRevokedSubscription success handles revocation`() = runTest {
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns SubscriptionStatus().apply {
            purchaseToken = "tok-1"
            status = SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
        }

        val result = RpnProxyManager.updateRevokedSubscription("acc-1", "tok-1")
        assertTrue(result)
    }

    @Test
    fun `updateRevokedSubscription returns false when db row not revoked`() = runTest {
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-1") } returns SubscriptionStatus().apply {
            purchaseToken = "tok-1"
            status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
        }

        val result = RpnProxyManager.updateRevokedSubscription("acc-1", "tok-1")
        assertFalse(result)
    }

    // =========================================================================
    // 14. getEffectivePurchaseDetail
    // =========================================================================

    @Test
    fun `getEffectivePurchaseDetail returns null when no subscription data`() {
        every { mockStateMachine.getSubscriptionData() } returns null

        val result = RpnProxyManager.getEffectivePurchaseDetail()

        assertNull(result)
    }

    @Test
    fun `getEffectivePurchaseDetail returns purchase detail from data`() {
        val pDetail = makePurchaseDetail("prd-1")
        val subData = SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = pDetail,
            lastUpdated = System.currentTimeMillis()
        )
        every { mockStateMachine.getSubscriptionData() } returns subData

        val result = RpnProxyManager.getEffectivePurchaseDetail()

        assertNotNull(result)
        assertEquals("prd-1", result!!.productId)
    }

    @Test
    fun `getEffectivePurchaseDetail reconstructs from subscription status`() {
        val subStatus = SubscriptionStatus().apply {
            purchaseToken = "tok-1"
            productId = "prd-1"
        }
        val reconstructedPD = makePurchaseDetail("prd-1", purchaseToken = "tok-1")
        val subData = SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = subStatus,
            purchaseDetail = null,
            lastUpdated = System.currentTimeMillis()
        )
        every { mockStateMachine.getSubscriptionData() } returns subData
        every { mockStateMachine.createPurchaseDetailFromSubscription(subStatus) } returns reconstructedPD

        val result = RpnProxyManager.getEffectivePurchaseDetail()

        assertNotNull(result)
        assertEquals("tok-1", result!!.purchaseToken)
    }

    // =========================================================================
    // 15. consumePurchaseIfTest
    // =========================================================================

    @Test
    fun `consumePurchaseIfTest skips when no purchase data`() = runTest {
        every { mockStateMachine.getSubscriptionData() } returns null

        RpnProxyManager.consumePurchaseIfTest()
    }

    @Test
    fun `consumePurchaseIfTest skips when not test entitlement`() = runTest {
        val pDetail = makePurchaseDetail("prd-1")
        val subData = SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = pDetail,
            lastUpdated = System.currentTimeMillis()
        )
        every { mockStateMachine.getSubscriptionData() } returns subData
        coEvery { mockBillingBackendClient.storedIdentityDidForCurrentEnv() } returns "did-1"
        every { mockPersistentState.appTestMode } returns false

        RpnProxyManager.consumePurchaseIfTest()

        coVerify(exactly = 0) { mockBillingBackendClient.consumePurchase(any(), any(), any(), any()) }
    }

    // =========================================================================
    // 16. SSID matching
    // =========================================================================

    @Test
    fun `matchesSsidList empty list matches all`() {
        assertTrue(RpnProxyManager.matchesSsidList("", "MyWiFi"))
        assertTrue(RpnProxyManager.matchesSsidList("[]", ""))
    }

    @Test
    fun `matchesSsidList empty ssid returns false`() {
        assertFalse(RpnProxyManager.matchesSsidList("HomeWiFi", ""))
    }

    @Test
    fun `matchesWildcard handles empty params`() {
        val method = RpnProxyManager::class.java.getDeclaredMethod("matchesWildcard", String::class.java, String::class.java)
        method.isAccessible = true
        assertFalse(method.invoke(RpnProxyManager, "", "text") as Boolean)
        assertFalse(method.invoke(RpnProxyManager, "pattern", "") as Boolean)
    }

    // =========================================================================
    // 17. Rpn State Checks
    // =========================================================================

    @Test
    fun `isRpnActive returns true when enabled and mode not NONE`() {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.ENABLED.id
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.HIDE_IP.id

        assertTrue(RpnProxyManager.isRpnActive())
    }

    @Test
    fun `isRpnActive returns false when disabled`() {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.HIDE_IP.id

        assertFalse(RpnProxyManager.isRpnActive())
    }

    @Test
    fun `isRpnActive returns false when mode is NONE`() {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.ENABLED.id
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.NONE.id

        assertFalse(RpnProxyManager.isRpnActive())
    }

    @Test
    fun `setRpnMode skips when already set`() {
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.ANTI_CENSORSHIP.id

        RpnProxyManager.setRpnMode(RpnProxyManager.RpnMode.ANTI_CENSORSHIP)
        verify(exactly = 0) { mockPersistentState.rpnMode = any() }
    }

    @Test
    fun `setRpnState skips when already set`() {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.ENABLED.id

        RpnProxyManager.setRpnState(RpnProxyManager.RpnState.ENABLED)
        assertEquals(RpnProxyManager.RpnState.ENABLED.id, mockPersistentState.rpnState)
    }

    // =========================================================================
    // 18. getSubscriptionData / getSubscriptionState
    // =========================================================================

    @Test
    fun `getSubscriptionData returns from state machine`() {
        val subData = SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = null,
            lastUpdated = System.currentTimeMillis()
        )
        every { mockStateMachine.getSubscriptionData() } returns subData

        val result = RpnProxyManager.getSubscriptionData()
        assertNotNull(result)
    }

    @Test
    fun `getSubscriptionState returns current state`() {
        every { mockStateMachine.currentMachineState() } returns SubscriptionStateMachineV2.SubscriptionState.Active

        val state = RpnProxyManager.getSubscriptionState()
        assertEquals(SubscriptionStateMachineV2.SubscriptionState.Active, state)
    }

    @Test
    fun `hasValidSubscription delegates to state machine`() {
        every { mockStateMachine.hasValidSubscription() } returns true

        assertTrue(RpnProxyManager.hasValidSubscription())
    }

    @Test
    fun `getRpnProductId returns product id from subscription`() {
        val pDetail = makePurchaseDetail("prd-1")
        val subData = SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = pDetail,
            lastUpdated = System.currentTimeMillis()
        )
        every { mockStateMachine.getSubscriptionData() } returns subData

        val productId = RpnProxyManager.getRpnProductId()
        assertEquals("prd-1", productId)
    }

    // =========================================================================
    // 19. updateWinConfigState
    // =========================================================================

    @Test
    fun `updateWinConfigState null bytes returns false`() = runTest {
        assertFalse(RpnProxyManager.updateWinConfigState(null))
        assertFalse(RpnProxyManager.updateWinConfigState(byteArrayOf()))
    }

    @Test
    fun `updateWinConfigState success writes file and updates DB`() = runTest {
        val bytes = "test-config".toByteArray()
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { mockRpnProxyDb.getProxyById(4) } returns null
        coEvery { mockRpnProxyDb.insert(any()) } returns 1L

        val result = RpnProxyManager.updateWinConfigState(bytes)

        assertTrue(result)
        coVerify { mockRpnProxyDb.insert(any<RpnProxy>()) }
    }

    // =========================================================================
    // 20. DnsMode helpers
    // =========================================================================

    @Test
    fun `DnsMode setFromCsv parses correctly`() {
        val modes = RpnProxyManager.DnsMode.setFromCsv("privacy,family")
        assertTrue(modes.contains(RpnProxyManager.DnsMode.PRIVACY))
        assertTrue(modes.contains(RpnProxyManager.DnsMode.PARENTAL))
        assertFalse(modes.contains(RpnProxyManager.DnsMode.SECURITY))
    }

    @Test
    fun `DnsMode setFromCsv blank returns default`() {
        val modes = RpnProxyManager.DnsMode.setFromCsv("")
        assertEquals(setOf(RpnProxyManager.DnsMode.DEFAULT), modes)
    }

    @Test
    fun `DnsMode tunTypesFromSet builds csv`() {
        val csv = RpnProxyManager.DnsMode.tunTypesFromSet(setOf(RpnProxyManager.DnsMode.PRIVACY, RpnProxyManager.DnsMode.SECURITY))
        assertEquals("privacy,security", csv)
    }

    @Test
    fun `DnsMode tunTypesFromSet empty returns default`() {
        val csv = RpnProxyManager.DnsMode.tunTypesFromSet(emptySet())
        assertEquals("default", csv)
    }

    // =========================================================================
    // 21. Restore Defaults — identity recovery (resetAndRefetchRpn)
    // =========================================================================

    /** Active-looking subscription row with the identifiers resetAndRefetchRpn requires. */
    private fun makeResetSubRow() = SubscriptionStatus().apply {
        id = 1
        purchaseToken = "tok-reset"
        productId = "standard.tier"
        planId = "standard.tier"
        accountId = "acc-reset-1234"
        status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
        billingExpiry = System.currentTimeMillis() + 30 * 24 * 60 * 60 * 1000L
        lastUpdatedTs = System.currentTimeMillis()
    }

    /** A missing DID is reclaimed before the reset; failure skips POST and GET ack and alerts. */
    @Test
    fun `resetAndRefetchRpn missing bound DID reconciles then fails fast without entitlement query`() = runTest {
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns makeResetSubRow()
        coEvery { InAppBillingHandler.rebindDidForCid("acc-reset-1234", any()) } returns null

        val result = RpnProxyManager.resetAndRefetchRpn()

        assertTrue("expected failure, got $result", result is RpnProxyManager.ResetResult.Failure)
        val reason = (result as RpnProxyManager.ResetResult.Failure).reason
        assertTrue("reason should mention device registration: $reason", reason.contains("device registration", ignoreCase = true))
        coVerify(exactly = 1) { InAppBillingHandler.rebindDidForCid("acc-reset-1234", any()) }
        coVerify(exactly = 0) { mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any()) }
        coVerify(exactly = 0) { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) }
    }

    /** A freshly reclaimed DID is used for POST /g/ack and fallback GET /g/ack. */
    @Test
    fun `resetAndRefetchRpn mints missing DID and queries entitlement with it`() = runTest {
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns makeResetSubRow()
        coEvery { InAppBillingHandler.rebindDidForCid("acc-reset-1234", any()) } returns "did-fresh-123"
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-fresh-123", "tok-reset", "subs")
        } returns Pair(true, "")
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Success(makePurchaseDetail("standard.tier", payload = ""))

        val result = RpnProxyManager.resetAndRefetchRpn()

        assertTrue("expected failure, got $result", result is RpnProxyManager.ResetResult.Failure)
        coVerify(exactly = 1) {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-fresh-123", "tok-reset", "subs")
        }
        coVerify(exactly = 1) {
            mockBillingBackendClient.queryEntitlement("acc-reset-1234", "did-fresh-123", any(), any())
        }
    }

    /** A 401 from the entitlement query surfaces an authorization failure, not a stale fake success. */
    @Test
    fun `resetAndRefetchRpn entitlement 401 surfaces auth failure not fake success`() = runTest {
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns makeResetSubRow()
        coEvery { InAppBillingHandler.rebindDidForCid("acc-reset-1234", any()) } returns "did-fresh-123"
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-fresh-123", "tok-reset", "subs")
        } returns Pair(true, "")
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Unauthorized("acc-reset-1234", "did-fresh-123")

        val result = RpnProxyManager.resetAndRefetchRpn()

        assertTrue("expected failure, got $result", result is RpnProxyManager.ResetResult.Failure)
        val reason = (result as RpnProxyManager.ResetResult.Failure).reason
        assertTrue("reason should mention authorization: $reason", reason.contains("authorization", ignoreCase = true))
        // The wrapper that collapses 401 into "unchanged purchase" must not be used here
        coVerify(exactly = 0) {
            InAppBillingHandler.queryEntitlementFromServer(any(), any(), any())
        }
        // The 401 must reach the shared auth-error funnel (UI surfacing + identity recovery)
        coVerify(exactly = 1) {
            InAppBillingHandler.handleUnauthorized401(any(), any(), any())
        }
    }

    /** A successful entitlement query with an empty payload still fails the reset. */
    @Test
    fun `resetAndRefetchRpn empty payload fails explicitly`() = runTest {
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns makeResetSubRow()
        coEvery { InAppBillingHandler.rebindDidForCid("acc-reset-1234", any()) } returns "did-fresh-123"
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-fresh-123", "tok-reset", "subs")
        } returns Pair(true, "")
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Success(makePurchaseDetail("standard.tier", payload = ""))

        val result = RpnProxyManager.resetAndRefetchRpn()

        assertTrue("expected failure, got $result", result is RpnProxyManager.ResetResult.Failure)
        val reason = (result as RpnProxyManager.ResetResult.Failure).reason
        assertTrue("reason should mention empty entitlement: $reason", reason.contains("empty entitlement", ignoreCase = true))
    }

    @Test
    fun `resetAndRefetchRpn 5-step clean slate succeeds for SUBS when DB is empty`() = runTest {
        val playCid = "6ff0abbd63d2430b13c76cc6a9c32fe67dc1c0973a0e701bcdc656c4533e6d7a"
        val freshDid = "fresh-did-bound-to-6ff0abbd"
        val futureExpiry = System.currentTimeMillis() + 86_400_000L
        val validPayload = """{"ws":{"cid":"$playCid","sessiontoken":"tok-fresh","expiry":"${isoUtc(futureExpiry)}","status":"valid"}}"""
        val playSnap = com.celzero.bravedns.iab.PlayActiveSubscriptionSnapshot(
            purchaseToken = "tok-play-subs",
            productId = "standard.tier",
            productType = "subs",
            accountId = playCid,
            orderId = "GPA.CLEAN",
            purchaseTimeMillis = 1_700_000_000_000L,
            isAutoRenewing = true,
            isAcknowledged = true
        )
        val callOrder = mutableListOf<String>()

        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } coAnswers {
            callOrder.add("queryPlayActivePurchase")
            playSnap
        }
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns null
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-play-subs") } returns null
        coEvery { InAppBillingHandler.rebindDidForCid(playCid, any()) } coAnswers {
            callOrder.add("rebindDidForCid")
            freshDid
        }
        coEvery {
            mockBillingBackendClient.acknowledgePurchase(playCid, freshDid, "tok-play-subs", "subs")
        } coAnswers {
            callOrder.add("acknowledgePurchase")
            Pair(true, validPayload)
        }
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } answers {
            thirdArg<File>().apply {
                parentFile?.mkdirs()
                writeBytes(secondArg())
            }
            true
        }
        coEvery { mockRpnProxyDb.update(any()) } returns 1
        coEvery { mockStateMachine.recoverExpiredSubscription(any()) } returns true
        every { mockAppConfig.getBraveMode() } returns mockk { every { isDnsFirewallMode() } returns true }
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.unregisterWin() } returns true
        coEvery { VpnController.registerAndFetchWinConfig(any(), any(), any()) } returns "reg".toByteArray()
        coEvery { VpnController.getActiveEntitlement() } returns mockk {
            every { expiry() } returns futureExpiry
            every { status() } returns "valid"
        }
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)
        coEvery { VpnController.handleRpnProxies() } just Runs
        coEvery { mockCountryConfigRepo.resetUserSelections() } just Runs
        coEvery { VpnController.stopAllRemoteServices() } just Runs

        val result = RpnProxyManager.resetAndRefetchRpn()

        assertTrue("expected Success, got $result", result is RpnProxyManager.ResetResult.Success)
        assertEquals(
            listOf("queryPlayActivePurchase", "rebindDidForCid", "acknowledgePurchase"),
            callOrder
        )
        coVerify(exactly = 1) { mockStateMachine.recoverExpiredSubscription(any()) }
        coVerify(exactly = 1) { VpnController.registerAndFetchWinConfig(any(), any(), any()) }
        coVerify(exactly = 1) { mockCountryConfigRepo.resetUserSelections() }
        coVerify(exactly = 1) { VpnController.stopAllRemoteServices() }
        coVerify(atLeast = 1) { VpnController.handleRpnProxies() }
    }

    @Test
    fun `resetAndRefetchRpn 5-step clean slate succeeds for INAPP Active with no entitlement and falls back to GET ack`() = runTest {
        val playCid = "6ff0abbd63d2430b13c76cc6a9c32fe67dc1c0973a0e701bcdc656c4533e6d7a"
        val freshDid = "fresh-did-inapp"
        val futureExpiry = System.currentTimeMillis() + 86_400_000L * 365
        val wsNoExpiry = """{"ws":{"cid":"$playCid","sessiontoken":"tok-inapp","status":"valid"}}"""
        val fullPayload = """{"ws":{"cid":"$playCid","sessiontoken":"tok-inapp","expiry":"${isoUtc(futureExpiry)}","status":"valid"}}"""
        val activeInAppRow = makeResetSubRow().apply {
            productId = "onetime.tier"
            purchaseToken = "tok-inapp-clean"
            accountId = playCid
            developerPayload = ""
            status = SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
        }
        val playSnap = com.celzero.bravedns.iab.PlayActiveSubscriptionSnapshot(
            purchaseToken = "tok-inapp-clean",
            productId = "onetime.tier",
            productType = "inapp",
            accountId = playCid,
            orderId = "GPA.INAPP.CLEAN",
            purchaseTimeMillis = 1_700_000_000_000L,
            isAutoRenewing = false,
            isAcknowledged = true
        )
        every { mockStateMachine.currentMachineState() } returns SubscriptionStateMachineV2.SubscriptionState.Active
        every { mockStateMachine.hasValidSubscription() } returns true
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns playSnap
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns activeInAppRow
        coEvery { InAppBillingHandler.rebindDidForCid(playCid, any()) } returns freshDid
        coEvery {
            mockBillingBackendClient.acknowledgePurchase(playCid, freshDid, "tok-inapp-clean", "inapp")
        } returns Pair(true, wsNoExpiry)
        coEvery {
            mockBillingBackendClient.queryEntitlement(playCid, freshDid, any(), "tok-inapp-clean")
        } returns QueryEntitlementResult.Success(
            makePurchaseDetail("onetime.tier", purchaseToken = "tok-inapp-clean", payload = fullPayload)
                .copy(expiryTime = futureExpiry, windowDays = 730)
        )
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { mockRpnProxyDb.update(any()) } returns 1
        coEvery { mockStateMachine.refreshPayloadForToken("tok-inapp-clean", fullPayload, any()) } returns true
        coEvery { VpnController.isWinRegistered() } returns false
        coEvery { VpnController.registerAndFetchWinConfig(any(), any(), any()) } returns "reg".toByteArray()
        coEvery { VpnController.getActiveEntitlement() } returns mockk {
            every { expiry() } returns futureExpiry
            every { status() } returns "valid"
        }
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)
        coEvery { VpnController.handleRpnProxies() } just Runs
        coEvery { mockCountryConfigRepo.resetUserSelections() } just Runs
        coEvery { VpnController.stopAllRemoteServices() } just Runs

        val result = RpnProxyManager.resetAndRefetchRpn()

        assertTrue("expected Success, got $result", result is RpnProxyManager.ResetResult.Success)
        coVerify(exactly = 1) {
            mockBillingBackendClient.acknowledgePurchase(playCid, freshDid, "tok-inapp-clean", "inapp")
        }
        coVerify(exactly = 1) {
            mockBillingBackendClient.queryEntitlement(playCid, freshDid, any(), "tok-inapp-clean")
        }
        coVerify(exactly = 1) { mockStateMachine.refreshPayloadForToken("tok-inapp-clean", fullPayload, any()) }
        coVerify(atLeast = 1) { VpnController.handleRpnProxies() }
    }

    @Test
    fun `resetAndRefetchRpn does not reset identity when Play and DB have no order or blank CID`() = runTest {
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns null
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns null

        val noOrderResult = RpnProxyManager.resetAndRefetchRpn()
        assertTrue(noOrderResult is RpnProxyManager.ResetResult.Failure)

        val blankCidSnap = com.celzero.bravedns.iab.PlayActiveSubscriptionSnapshot(
            purchaseToken = "tok-blank-cid",
            productId = "standard.tier",
            productType = "subs",
            accountId = "",
            orderId = "GPA.BLANK",
            purchaseTimeMillis = 1_700_000_000_000L,
            isAutoRenewing = true,
            isAcknowledged = true
        )
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns blankCidSnap

        val blankCidResult = RpnProxyManager.resetAndRefetchRpn()
        assertTrue(blankCidResult is RpnProxyManager.ResetResult.Failure)
        coVerify(exactly = 0) { InAppBillingHandler.rebindDidForCid(any(), any()) }
    }

    private fun staleTunnelEntitlement(): RpnEntitlement = mockk {
        every { expiry() } returns System.currentTimeMillis() - 3_600_000L
        every { status() } returns "valid"
    }

    private fun freshServerPayload(): String {
        val future = System.currentTimeMillis() + 24 * 60 * 60 * 1000L
        return """{"ws":{"cid":"cid1","sessiontoken":"tok-fresh","expiry":"${isoUtc(future)}","status":"valid"}}"""
    }

    private fun stubLocalEntitlementFile(bytes: ByteArray) {
        val f = File(context.cacheDir, "win_ent_${System.nanoTime()}.json")
        f.writeBytes(bytes)
        coEvery { mockRpnProxyDb.getProxyById(4) } returns RpnProxy(
            id = 4, name = "WIN", configPath = "", serverResPath = f.absolutePath,
            isActive = true, isLockdown = false, createdTs = 0, modifiedTs = 0,
            misc = "", tunId = "", latency = 0, lastRefreshTime = 0
        )
        coEvery { EncryptedFileManager.readByteArray(any(), any<File>()) } returns bytes
    }

    private fun stubRpnEnabled() {
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.ENABLED.id
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.HIDE_IP.id
    }

    @Test
    fun `registerProxy live registration with local-only entitlement never unregisters`() = runTest {
        stubLocalEntitlementFile(wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L))
        coEvery { mockBillingBackendClient.peekStoredDid() } returns "did-1"
        coEvery { mockBillingBackendClient.didForCid(any(), any()) } returns DidResult("did-1")
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)

        val ok = RpnProxyManager.registerProxy(RpnProxyManager.RpnType.WIN)

        assertTrue(ok)
        coVerify(exactly = 0) { VpnController.unregisterWin() }
        coVerify(exactly = 0) { VpnController.registerAndFetchWinConfig(any(), any(), any()) }
        coVerify(exactly = 0) { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) }
    }

    @Test
    fun `updateWinProxy stale tunnel forces server query and registers fresh entitlement without state json`() = runTest {
        stubRpnEnabled()
        stubLocalEntitlementFile(wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L))
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        every { mockStateMachine.getSubscriptionData() } returns SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = makePurchaseDetail("standard.tier"),
            lastUpdated = System.currentTimeMillis()
        )
        coEvery { InAppBillingHandler.resolveDidForServerCalls(any(), any(), false) } returns "did-1"
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Success(makePurchaseDetail("standard.tier", payload = freshServerPayload()))
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { mockRpnProxyDb.update(any()) } returns 1
        coEvery { VpnController.unregisterWin() } returns true
        coEvery { VpnController.registerAndFetchWinConfig(any(), any(), any()) } returns "reg".toByteArray()
        coEvery { VpnController.updateWin() } returns WinUpdateResult.Updated("upd".toByteArray())
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)

        val result = RpnProxyManager.updateWinProxy()

        assertNotNull(result)
        coVerify(exactly = 1) { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) }
        coVerify(exactly = 1) { VpnController.unregisterWin() }
        coVerify(exactly = 1) { VpnController.registerAndFetchWinConfig(any(), null, any()) }
    }

    @Test
    fun `updateWinProxy stale tunnel with unverified server verdict keeps registration and updates`() = runTest {
        stubRpnEnabled()
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        every { mockStateMachine.getSubscriptionData() } returns SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = makePurchaseDetail("standard.tier"),
            lastUpdated = System.currentTimeMillis()
        )
        coEvery { InAppBillingHandler.resolveDidForServerCalls(any(), any(), false) } returns "did-1"
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Transient(makePurchaseDetail("standard.tier"))
        coEvery { VpnController.updateWin() } returns WinUpdateResult.Updated("upd".toByteArray())
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)

        val result = RpnProxyManager.updateWinProxy()

        assertNotNull(result)
        coVerify(exactly = 0) { VpnController.unregisterWin() }
        coVerify(exactly = 0) { VpnController.registerAndFetchWinConfig(any(), any(), any()) }
        coVerify(exactly = 1) { VpnController.updateWin() }
    }

    @Test
    fun `updateWinProxy stale tunnel treats HTTP 200 empty payload as Unverified rather than expiring subscription`() = runTest {
        stubRpnEnabled()
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        every { mockStateMachine.getSubscriptionData() } returns SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = makePurchaseDetail("standard.tier", purchaseToken = "tok-empty-200"),
            lastUpdated = System.currentTimeMillis()
        )
        coEvery { InAppBillingHandler.resolveDidForServerCalls(any(), any(), false) } returns "did-1"
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Success(makePurchaseDetail("standard.tier", payload = ""))
        coEvery { VpnController.updateWin() } returns WinUpdateResult.Updated("upd".toByteArray())
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)

        val result = RpnProxyManager.updateWinProxy()

        assertNotNull(result)
        coVerify(exactly = 0) { mockStateMachine.subscriptionExpired(any()) }
        coVerify(exactly = 1) { VpnController.updateWin() }
    }

    @Test
    fun `updateWinProxy stale tunnel expires queried token and aborts update on definitive server expiry`() = runTest {
        stubRpnEnabled()
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        every { mockStateMachine.getSubscriptionData() } returns SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = makePurchaseDetail("standard.tier", purchaseToken = "tok-queried-expired"),
            lastUpdated = System.currentTimeMillis()
        )
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns SubscriptionStatus().apply {
            purchaseToken = "tok-newer-concurrent"
        }
        coEvery { InAppBillingHandler.resolveDidForServerCalls(any(), any(), false) } returns "did-1"
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Expired(makePurchaseDetail("standard.tier", purchaseToken = "tok-queried-expired"))

        val result = RpnProxyManager.updateWinProxy()

        assertNull(result)
        coVerify(exactly = 1) { mockStateMachine.subscriptionExpired("tok-queried-expired") }
        coVerify(exactly = 0) { mockStateMachine.subscriptionExpired("tok-newer-concurrent") }
        coVerify(exactly = 0) { VpnController.updateWin() }
    }

    @Test
    fun `updateWinProxy skips persistence and continues when tunnel reports no change`() = runTest {
        stubRpnEnabled()
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        every { mockStateMachine.getSubscriptionData() } returns SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = makePurchaseDetail("standard.tier"),
            lastUpdated = System.currentTimeMillis()
        )
        coEvery { InAppBillingHandler.resolveDidForServerCalls(any(), any(), false) } returns "did-1"
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Transient(makePurchaseDetail("standard.tier"))
        coEvery { VpnController.updateWin() } returns WinUpdateResult.NoChange
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)

        val result = RpnProxyManager.updateWinProxy()

        assertNotNull(result)
        coVerify(exactly = 1) { VpnController.updateWin() }
        coVerify(exactly = 0) { EncryptedFileManager.write(any(), any<ByteArray>(), any()) }
    }

    @Test
    fun `updateWinProxy returns null when tunnel update fails`() = runTest {
        stubRpnEnabled()
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        every { mockStateMachine.getSubscriptionData() } returns SubscriptionStateMachineV2.SubscriptionData(
            subscriptionStatus = SubscriptionStatus(),
            purchaseDetail = makePurchaseDetail("standard.tier"),
            lastUpdated = System.currentTimeMillis()
        )
        coEvery { InAppBillingHandler.resolveDidForServerCalls(any(), any(), false) } returns "did-1"
        coEvery { mockBillingBackendClient.queryEntitlement(any(), any(), any(), any()) } returns
            QueryEntitlementResult.Transient(makePurchaseDetail("standard.tier"))
        coEvery { VpnController.updateWin() } returns WinUpdateResult.Failed("boom")
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true

        val result = RpnProxyManager.updateWinProxy()

        assertNull(result)
        coVerify(exactly = 1) { VpnController.updateWin() }
        coVerify(exactly = 0) { EncryptedFileManager.write(any(), any<ByteArray>(), any()) }
        coVerify(exactly = 0) { VpnController.getRpnLocations(any()) }
    }

    @Test
    fun `registerProxy prefers server entitlement bytes when disk read-back returns stale bytes`() = runTest {
        stubLocalEntitlementFile(wsJson(token = "tok-old", expiryMs = System.currentTimeMillis() - 3_600_000L))
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns makeResetSubRow()
        coEvery { InAppBillingHandler.resolveDidForServerCalls(any(), any(), false) } returns "did-1"
        coEvery { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) } returns
            makePurchaseDetail("standard.tier", payload = freshServerPayload())
        coEvery { mockBillingBackendClient.peekStoredDid() } returns "did-1"
        coEvery { mockBillingBackendClient.didForCid(any(), any()) } returns DidResult("did-1")
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { VpnController.isWinRegistered() } returns false
        coEvery { VpnController.registerAndFetchWinConfig(any(), any(), any()) } returns "reg".toByteArray()
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)

        val ok = RpnProxyManager.registerProxy(RpnProxyManager.RpnType.WIN)

        assertTrue(ok)
        val entSlot = slot<ByteArray>()
        coVerify { VpnController.registerAndFetchWinConfig(capture(entSlot), any(), any()) }
        assertTrue(
            "expected server entitlement bytes, got: ${String(entSlot.captured)}",
            String(entSlot.captured).contains("tok-fresh")
        )
    }

    @Test
    fun `registerProxy expired entitlement with no server refresh refuses registration`() = runTest {
        stubLocalEntitlementFile(wsJson(token = "tok-old", expiryMs = System.currentTimeMillis() - 3_600_000L))
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns makeResetSubRow()
        coEvery { InAppBillingHandler.resolveDidForServerCalls(any(), any(), false) } returns "did-1"
        coEvery { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) } returns
            makePurchaseDetail("standard.tier", payload = "")
        coEvery { mockBillingBackendClient.peekStoredDid() } returns "did-1"
        coEvery { mockBillingBackendClient.didForCid(any(), any()) } returns DidResult("did-1")
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null

        val ok = RpnProxyManager.registerProxy(RpnProxyManager.RpnType.WIN)

        assertFalse(ok)
        coVerify(exactly = 0) { VpnController.registerAndFetchWinConfig(any(), any(), any()) }
        coVerify(exactly = 0) { VpnController.unregisterWin() }
    }

    @Test
    fun `registerProxy recovery reconciles missing DID and queries server entitlement with it`() = runTest {
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns makeResetSubRow()
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), false) } returns "did-minted-2"
        coEvery { InAppBillingHandler.queryEntitlementFromServer(any(), any(), any()) } returns
            makePurchaseDetail("standard.tier", payload = "")

        val ok = RpnProxyManager.registerProxy(RpnProxyManager.RpnType.WIN)

        assertFalse(ok)
        coVerify(exactly = 1) { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), false) }
        coVerify(exactly = 1) {
            InAppBillingHandler.queryEntitlementFromServer("acc-reset-1234", "did-minted-2", any())
        }
    }

    /** A nonblank entitlement CID takes precedence over a stale subscription-row CID. */
    @Test
    fun `registerProxy blank stored DID recovers from entitlement cid first`() = runTest {
        stubLocalEntitlementFile(wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L, cid = "cid-entitlement"))
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns makeResetSubRow()
        coEvery { mockBillingBackendClient.peekStoredDid() } returns ""
        coEvery { InAppBillingHandler.resolveDidForServerCalls("cid-entitlement", any(), false) } returns "did-recovered-1"
        coEvery { mockBillingBackendClient.didForCid("cid-entitlement", true) } returns DidResult("did-recovered-1")
        coEvery { VpnController.getEntitlementDetails(any(), "did-recovered-1") } returns mockk {
            every { cid() } returns "cid-entitlement"
        }
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)

        val ok = RpnProxyManager.registerProxy(RpnProxyManager.RpnType.WIN)

        assertTrue(ok)
        coVerify(exactly = 1) { InAppBillingHandler.resolveDidForServerCalls("cid-entitlement", any(), false) }
        coVerify(exactly = 0) { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), false) }
        coVerify(exactly = 1) { mockBillingBackendClient.didForCid("cid-entitlement", true) }
    }

    @Test
    fun `registerProxy binds recovery cid when DID resolution returns null`() = runTest {
        stubLocalEntitlementFile(wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L, cid = "cid-entitlement"))
        coEvery { mockBillingBackendClient.peekStoredDid() } returns ""
        coEvery { InAppBillingHandler.resolveDidForServerCalls("cid-entitlement", any(), false) } returns null
        coEvery { mockBillingBackendClient.didForCid(any(), true) } returns DidResult.error(-1)
        coEvery { mockBillingBackendClient.didForCid("cid-entitlement", true) } returns DidResult("did-recovered-1")
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)

        val ok = RpnProxyManager.registerProxy(RpnProxyManager.RpnType.WIN)

        assertTrue(ok)
        coVerify(exactly = 1) { mockBillingBackendClient.didForCid("cid-entitlement", true) }
        coVerify(exactly = 0) { mockBillingBackendClient.didForCid("", true) }
    }

    /** The subscription CID is used only when the entitlement does not contain one. */
    @Test
    fun `registerProxy blank stored DID falls back to subscription cid when entitlement cid is blank`() = runTest {
        stubLocalEntitlementFile(wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L, cid = ""))
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns makeResetSubRow()
        coEvery { mockBillingBackendClient.peekStoredDid() } returns ""
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), false) } returns "did-recovered-1"
        coEvery { mockBillingBackendClient.didForCid("acc-reset-1234", true) } returns DidResult("did-recovered-1")
        coEvery { VpnController.getEntitlementDetails(any(), "did-recovered-1") } returns mockk {
            every { cid() } returns "acc-reset-1234"
        }
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.getActiveEntitlement() } returns staleTunnelEntitlement()
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)

        val ok = RpnProxyManager.registerProxy(RpnProxyManager.RpnType.WIN)

        assertTrue(ok)
        coVerify(exactly = 1) { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), false) }
        coVerify(exactly = 1) { mockBillingBackendClient.didForCid("acc-reset-1234", true) }
    }

    /** Unrecoverable DID (no subscription row): refusal path, no registration attempt. */
    @Test
    fun `registerProxy blank stored DID that cannot be recovered refuses registration`() = runTest {
        stubLocalEntitlementFile(wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L, cid = ""))
        coEvery { mockBillingBackendClient.peekStoredDid() } returns ""
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns null
        coEvery { mockBillingBackendClient.didForCid(any(), any()) } returns DidResult.error(-1)
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null

        val ok = RpnProxyManager.registerProxy(RpnProxyManager.RpnType.WIN)

        assertFalse(ok)
        coVerify(exactly = 0) { InAppBillingHandler.resolveDidForServerCalls(any(), any(), any()) }
        coVerify(exactly = 0) { VpnController.registerAndFetchWinConfig(any(), any(), any()) }
        verify(exactly = 1) { InAppBillingHandler.postDeviceNotRegisteredError(any(), any()) }
    }

    @Test
    fun `processRpnPurchase server confirmed expired deactivates RPN and skips DB fallback`() = runTest {
        val purchase = makePurchaseDetail("standard.tier", purchaseToken = "tok-exp", payload = "")
        val existingSub = SubscriptionStatus().apply {
            accountExpiry = 0L
            billingExpiry = System.currentTimeMillis() + 86_400_000L
            developerPayload = "{\"ws\":{\"sessiontoken\":\"stale-db-token\"}}"
        }
        val zeroedExpired = purchase.copy(expiryTime = 0L, payload = "")

        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.ENABLED.id
        every { mockStateMachine.hasValidSubscription() } returns false
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc", any(), false) } returns "did-1"
        coEvery { InAppBillingHandler.queryEntitlementFromServer("acc", "did-1", any()) } returns zeroedExpired

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub)

        assertFalse(result)
        verify(exactly = 1) { mockPersistentState.rpnState = RpnProxyManager.RpnState.DISABLED.id }
        coVerify { VpnController.unregisterWin() }
        coVerify(exactly = 0) { EncryptedFileManager.write(any(), any<ByteArray>(), any()) }
    }

    @Test
    fun `processRpnPurchase autoEnableRpn true activates RPN even when accountExpiry is positive and mode is NONE`() = runTest {
        val futureExpiry = System.currentTimeMillis() + 86_400_000L
        val validPayload = "{\"ws\":{\"sessiontoken\":\"sess-new-after-stop\"}}"
        val purchase = makePurchaseDetail(
            "standard.tier",
            purchaseToken = "tok-new-after-stop",
            payload = validPayload
        ).copy(expiryTime = futureExpiry)
        val existingSub = SubscriptionStatus().apply {
            accountExpiry = futureExpiry
            billingExpiry = futureExpiry
            developerPayload = validPayload
        }
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.NONE.id
        every { mockStateMachine.hasValidSubscription() } returns true
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns mockk {
            coEvery { token() } returns "sess-new-after-stop"
        }
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { VpnController.handleRpnProxies() } just Runs

        val result = RpnProxyManager.processRpnPurchase(purchase, existingSub)

        assertTrue(result)
        verify(exactly = 1) { mockPersistentState.rpnState = RpnProxyManager.RpnState.ENABLED.id }
        verify(exactly = 1) { mockPersistentState.rpnMode = RpnProxyManager.RpnMode.ANTI_CENSORSHIP.id }
        coVerify(atLeast = 1) { VpnController.handleRpnProxies() }
    }

    @Test
    fun `forceReRegisterWin leaves existing WIN registered when entitlement is unusable and force re-registers inside lock when valid`() = runTest {
        stubRpnEnabled()
        every { VpnController.hasTunnel() } returns true

        // Empty/missing entitlement must abort before touching live WIN registration.
        coEvery { mockRpnProxyDb.getProxyById(4) } returns null
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns null
        assertFalse(RpnProxyManager.forceReRegisterWin())
        coVerify(exactly = 0) { VpnController.unregisterWin() }

        // Valid current entitlement -> unregisterWin + registerAndFetchWinConfig run atomically via forceReRegister.
        stubLocalEntitlementFile(wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L))
        coEvery { mockBillingBackendClient.peekStoredDid() } returns "did-1"
        coEvery { mockBillingBackendClient.didForCid(any(), any()) } returns DidResult("did-1")
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.unregisterWin() } returns true
        coEvery { VpnController.registerAndFetchWinConfig(any(), any(), any()) } returns "reg".toByteArray()
        coEvery { VpnController.getActiveEntitlement() } returns mockk {
            every { expiry() } returns System.currentTimeMillis() + 86_400_000L
            every { status() } returns "valid"
        }
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)
        coEvery { VpnController.handleRpnProxies() } just Runs
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { mockRpnProxyDb.update(any()) } returns 1

        assertTrue(RpnProxyManager.forceReRegisterWin())
        coVerify(exactly = 1) { VpnController.unregisterWin() }
        coVerify(exactly = 1) { VpnController.registerAndFetchWinConfig(any(), any(), any()) }
        coVerify(exactly = 1) { VpnController.handleRpnProxies() }
    }

    @Test
    fun `resyncExpiredEntitlement calls POST ack recovers without clearing selections and registers WIN`() = runTest {
        val futureExpiry = System.currentTimeMillis() + 86_400_000L
        val validPayload = freshServerPayload()
        val expectedWsBytes = RpnProxyManager.extractWsObject(validPayload)!!
        val expiredSub = makeResetSubRow().apply {
            purchaseToken = "tok-reset-1234"
            status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            billingExpiry = System.currentTimeMillis() - 60_000L
        }
        val playSnap = com.celzero.bravedns.iab.PlayActiveSubscriptionSnapshot(
            purchaseToken = "tok-reset-1234",
            productId = "standard.tier",
            productType = "subs",
            accountId = "acc-reset-1234",
            orderId = "GPA.1",
            purchaseTimeMillis = 1_700_000_000_000L,
            isAutoRenewing = true,
            isAcknowledged = true
        )
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns playSnap
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns expiredSub
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-reset-1234") } returns expiredSub
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), true) } returns "did-1"
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-reset-1234", "subs")
        } returns Pair(true, validPayload)
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } answers {
            thirdArg<File>().apply {
                parentFile?.mkdirs()
                writeBytes(secondArg())
            }
            true
        }
        coEvery { mockRpnProxyDb.update(any()) } returns 1
        coEvery { mockStateMachine.recoverExpiredSubscription(any()) } returns true
        every { mockAppConfig.getBraveMode() } returns mockk { every { isDnsFirewallMode() } returns true }
        every { VpnController.hasTunnel() } returns true
        coEvery { mockBillingBackendClient.peekStoredDid() } returns "did-1"
        coEvery { mockBillingBackendClient.didForCid(any(), any()) } returns DidResult("did-1")
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.unregisterWin() } returns true
        coEvery { VpnController.registerAndFetchWinConfig(any(), any(), any()) } returns "reg".toByteArray()
        coEvery { VpnController.getActiveEntitlement() } returns mockk {
            every { expiry() } returns futureExpiry
            every { status() } returns "valid"
        }
        coEvery { mockCountryConfigRepo.getAllConfigs() } returns emptyList()
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)
        coEvery { VpnController.handleRpnProxies() } just Runs

        val result = RpnProxyManager.resyncExpiredEntitlement()

        assertTrue("expected Recovered, got $result", result is RpnProxyManager.EntitlementRecoveryResult.Recovered)
        assertTrue((result as RpnProxyManager.EntitlementRecoveryResult.Recovered).tunnelRegistered)
        coVerify(exactly = 1) {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-reset-1234", "subs")
        }
        coVerify(exactly = 1) {
            VpnController.registerAndFetchWinConfig(match { it.contentEquals(expectedWsBytes) }, any(), any())
        }
        coVerify(exactly = 1) { mockStateMachine.recoverExpiredSubscription(any()) }
        coVerify(exactly = 0) { mockCountryConfigRepo.resetUserSelections() }
        coVerify(atLeast = 1) { VpnController.handleRpnProxies() }
    }

    @Test
    fun `resyncExpiredEntitlement falls back to GET ack when POST ack returns empty payload`() = runTest {
        val futureExpiry = System.currentTimeMillis() + 86_400_000L
        val validPayload = freshServerPayload()
        val expiredSub = makeResetSubRow().apply {
            purchaseToken = "tok-reset-1234"
            status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
        }
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns null
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns expiredSub
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), true) } returns "did-1"
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-reset-1234", "subs")
        } returns Pair(true, "")
        coEvery {
            mockBillingBackendClient.queryEntitlement("acc-reset-1234", "did-1", any(), "tok-reset-1234")
        } returns QueryEntitlementResult.Success(
            makePurchaseDetail("standard.tier", purchaseToken = "tok-reset-1234", payload = validPayload)
                .copy(expiryTime = futureExpiry)
        )
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { mockRpnProxyDb.update(any()) } returns 1
        coEvery { mockStateMachine.recoverExpiredSubscription(any()) } returns true
        every { mockAppConfig.getBraveMode() } returns mockk { every { isDnsFirewallMode() } returns true }
        every { VpnController.hasTunnel() } returns false

        val result = RpnProxyManager.resyncExpiredEntitlement()

        assertTrue("expected Recovered, got $result", result is RpnProxyManager.EntitlementRecoveryResult.Recovered)
        assertFalse((result as RpnProxyManager.EntitlementRecoveryResult.Recovered).tunnelRegistered)
        coVerify(exactly = 1) {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-reset-1234", "subs")
        }
        coVerify(exactly = 1) {
            mockBillingBackendClient.queryEntitlement("acc-reset-1234", "did-1", any(), "tok-reset-1234")
        }
    }

    @Test
    fun `resyncExpiredEntitlement returns StillExpired on business error and Failed on network 401 409 and revoked`() = runTest {
        val expiredSub = makeResetSubRow().apply {
            status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
        }
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns null
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns expiredSub
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), true) } returns "did-1"

        // 400 / business error -> StillExpired
        coEvery {
            mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any())
        } returns Pair(false, "Client error: 400")
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.StillExpired)

        // Network error -> Failed
        coEvery {
            mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any())
        } returns Pair(false, "No internet: offline")
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)

        // 5xx, 403/404, device errors, and unexpected SSL error -> Failed (not StillExpired)
        coEvery {
            mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any())
        } returns Pair(false, "Server error: 503")
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)

        coEvery {
            mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any())
        } returns Pair(false, "Client error: 403")
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)

        coEvery {
            mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any())
        } returns Pair(false, "Client error: 404")
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)

        coEvery {
            mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any())
        } returns Pair(false, "Server error: invalid device")
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)

        coEvery {
            mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any())
        } returns Pair(false, "Error: SSL")
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)

        // 401 -> Failed + surfaces auth handler
        coEvery {
            mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any())
        } returns Pair(false, BillingBackendClient.ACK_MARKER_UNAUTHORIZED)
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)
        coVerify(exactly = 1) { InAppBillingHandler.handleUnauthorized401(any(), any(), any()) }

        // 409 -> Failed + surfaces conflict handler
        coEvery {
            mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any())
        } returns Pair(false, BillingBackendClient.ACK_MARKER_CONFLICT)
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)
        coVerify(exactly = 1) { InAppBillingHandler.handleConflict409(any(), any(), any(), any(), any(), any()) }

        // Revoked -> Failed without calling ack
        clearMocks(mockBillingBackendClient, answers = false)
        val revokedSub = makeResetSubRow().apply {
            status = SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
        }
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns revokedSub
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)
        coVerify(exactly = 0) { mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any()) }

        // Revoked row resolved via getByPurchaseToken (distinct from getCurrentSubscription) -> Failed without calling ack
        val differentCurrent = makeResetSubRow().apply {
            purchaseToken = "tok-old-expired"
            status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
        }
        val revokedByToken = makeResetSubRow().apply {
            purchaseToken = "tok-play-revoked"
            status = SubscriptionStatus.SubscriptionState.STATE_REVOKED.id
        }
        val revokedPlaySnap = com.celzero.bravedns.iab.PlayActiveSubscriptionSnapshot(
            purchaseToken = "tok-play-revoked",
            productId = "standard.tier",
            productType = "subs",
            accountId = "acc-reset-1234",
            orderId = "GPA.REV",
            purchaseTimeMillis = 1_700_000_000_000L,
            isAutoRenewing = true,
            isAcknowledged = true
        )
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns differentCurrent
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-play-revoked") } returns revokedByToken
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns revokedPlaySnap
        assertTrue(RpnProxyManager.resyncExpiredEntitlement() is RpnProxyManager.EntitlementRecoveryResult.Failed)
        coVerify(exactly = 0) { mockBillingBackendClient.acknowledgePurchase(any(), any(), any(), any()) }
    }

    @Test
    fun `resetAndRefetchRpn when expired calls POST ack recovers state machine and enables RPN`() = runTest {
        val futureExpiry = System.currentTimeMillis() + 86_400_000L
        val validBytes = wsJson(expiryMs = futureExpiry)
        val validPayload = freshServerPayload()
        val expiredSub = makeResetSubRow().apply {
            purchaseToken = "tok-reset-1234"
            status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
        }
        every { mockStateMachine.currentMachineState() } returns SubscriptionStateMachineV2.SubscriptionState.Expired
        every { mockPersistentState.rpnMode } returns RpnProxyManager.RpnMode.NONE.id
        every { mockPersistentState.rpnState } returns RpnProxyManager.RpnState.DISABLED.id
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns expiredSub
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns null
        coEvery { InAppBillingHandler.rebindDidForCid("acc-reset-1234", any()) } returns "did-1"
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-reset-1234", "subs")
        } returns Pair(true, validPayload)
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } answers {
            thirdArg<File>().apply {
                parentFile?.mkdirs()
                writeBytes(secondArg())
            }
            true
        }
        coEvery { mockRpnProxyDb.update(any()) } returns 1
        coEvery { mockStateMachine.recoverExpiredSubscription(any()) } returns true
        every { mockAppConfig.getBraveMode() } returns mockk { every { isDnsFirewallMode() } returns true }
        stubLocalEntitlementFile(validBytes)
        coEvery { VpnController.isWinRegistered() } returns true
        coEvery { VpnController.unregisterWin() } returns true
        coEvery { VpnController.registerAndFetchWinConfig(any(), any(), any()) } returns "reg".toByteArray()
        coEvery { VpnController.getActiveEntitlement() } returns mockk {
            every { expiry() } returns futureExpiry
            every { status() } returns "valid"
        }
        coEvery { VpnController.getRpnLocations(any()) } returns Pair(null, null)
        coEvery { VpnController.handleRpnProxies() } just Runs
        coEvery { mockCountryConfigRepo.resetUserSelections() } just Runs
        coEvery { VpnController.stopAllRemoteServices() } just Runs

        val result = RpnProxyManager.resetAndRefetchRpn()

        assertTrue("expected Success, got $result", result is RpnProxyManager.ResetResult.Success)
        coVerify(exactly = 1) {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-reset-1234", "subs")
        }
        coVerify(exactly = 1) { mockStateMachine.recoverExpiredSubscription(any()) }
        verify(atLeast = 1) { mockPersistentState.rpnState = RpnProxyManager.RpnState.ENABLED.id }
        verify(atLeast = 1) { mockPersistentState.rpnMode = RpnProxyManager.RpnMode.ANTI_CENSORSHIP.id }
        coVerify(atLeast = 1) { VpnController.handleRpnProxies() }
    }

    @Test
    fun `resetAndRefetchRpn when expired prefers Play token rejects expired payload and fails when recovery fails`() = runTest {
        val expiredDbSub = makeResetSubRow().apply {
            purchaseToken = "tok-db-old"
            status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
        }
        val playSnap = com.celzero.bravedns.iab.PlayActiveSubscriptionSnapshot(
            purchaseToken = "tok-play-new",
            productId = "standard.tier",
            productType = "subs",
            accountId = "acc-reset-1234",
            orderId = "GPA.PLAY",
            purchaseTimeMillis = 1_700_000_000_000L,
            isAutoRenewing = true,
            isAcknowledged = true
        )
        every { mockStateMachine.currentMachineState() } returns SubscriptionStateMachineV2.SubscriptionState.Expired
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns expiredDbSub
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-play-new") } returns null
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns playSnap
        coEvery { InAppBillingHandler.rebindDidForCid("acc-reset-1234", any()) } returns "did-1"

        // 1. Expired payload returned by server -> Failure without calling storeWinEntitlement
        val stalePayload = """{"ws":{"sessiontoken":"old","expiry":"2020-01-01T00:00:00Z","status":"expired"}}"""
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-play-new", "subs")
        } returns Pair(true, stalePayload)
        coEvery {
            mockBillingBackendClient.queryEntitlement("acc-reset-1234", "did-1", any(), "tok-play-new")
        } returns QueryEntitlementResult.Success(
            makePurchaseDetail("standard.tier", purchaseToken = "tok-play-new", payload = stalePayload)
        )
        val staleRes = RpnProxyManager.resetAndRefetchRpn()
        assertTrue("expected Failure, got $staleRes", staleRes is RpnProxyManager.ResetResult.Failure)
        coVerify(exactly = 1) {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-play-new", "subs")
        }
        coVerify(exactly = 0) { EncryptedFileManager.write(any(), any<ByteArray>(), any()) }

        // 2. Fresh payload but recoverExpiredSubscription returns false -> Failure (not Success)
        val validPayload = freshServerPayload()
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-play-new", "subs")
        } returns Pair(true, validPayload)
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { mockRpnProxyDb.update(any()) } returns 1
        coEvery { mockStateMachine.recoverExpiredSubscription(any()) } returns false

        val recFailRes = RpnProxyManager.resetAndRefetchRpn()
        assertTrue("expected Failure, got $recFailRes", recFailRes is RpnProxyManager.ResetResult.Failure)
    }

    @Test
    fun `resyncExpiredEntitlement queries authoritative expiry for INAPP when ack ws omits expiry`() = runTest {
        val futureExpiry = System.currentTimeMillis() + 86_400_000L * 365
        val wsNoExpiry = """{"ws":{"sessiontoken":"tok-inapp","status":"valid"}}"""
        val validPayload = freshServerPayload()
        val expiredInAppSub = makeResetSubRow().apply {
            productId = "onetime.tier"
            purchaseToken = "tok-inapp-1"
            status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
            billingExpiry = System.currentTimeMillis() - 60_000L
            windowDays = 30
        }
        val playSnap = com.celzero.bravedns.iab.PlayActiveSubscriptionSnapshot(
            purchaseToken = "tok-inapp-1",
            productId = "onetime.tier",
            productType = "inapp",
            accountId = "acc-reset-1234",
            orderId = "GPA.INAPP",
            purchaseTimeMillis = 1_700_000_000_000L,
            isAutoRenewing = false,
            isAcknowledged = true
        )
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns playSnap
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns expiredInAppSub
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-inapp-1") } returns expiredInAppSub
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), true) } returns "did-1"
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-inapp-1", "inapp")
        } returns Pair(true, wsNoExpiry)
        coEvery {
            mockBillingBackendClient.queryEntitlement("acc-reset-1234", "did-1", any(), "tok-inapp-1")
        } returns QueryEntitlementResult.Success(
            makePurchaseDetail("onetime.tier", purchaseToken = "tok-inapp-1", payload = validPayload)
                .copy(expiryTime = futureExpiry, windowDays = 730)
        )
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { mockRpnProxyDb.update(any()) } returns 1
        coEvery { mockStateMachine.recoverExpiredSubscription(any()) } returns true
        every { mockAppConfig.getBraveMode() } returns mockk { every { isDnsFirewallMode() } returns true }
        every { VpnController.hasTunnel() } returns false

        val result = RpnProxyManager.resyncExpiredEntitlement()

        assertTrue("expected Recovered, got $result", result is RpnProxyManager.EntitlementRecoveryResult.Recovered)
        coVerify(exactly = 1) {
            mockBillingBackendClient.queryEntitlement("acc-reset-1234", "did-1", any(), "tok-inapp-1")
        }
        coVerify(exactly = 1) {
            mockStateMachine.recoverExpiredSubscription(match {
                it.expiryTime == futureExpiry && it.windowDays == 730
            })
        }
    }

    @Test
    fun `resyncExpiredEntitlement does not copy metadata from unrelated expired DB row when Play returns different token`() = runTest {
        val validPayload = freshServerPayload()
        val oldDbSub = makeResetSubRow().apply {
            purchaseToken = "tok-old-db"
            planId = "old-plan"
            productTitle = "Old Title"
            windowDays = 99
            status = SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id
        }
        val playSnap = com.celzero.bravedns.iab.PlayActiveSubscriptionSnapshot(
            purchaseToken = "tok-new-play",
            productId = "standard.tier",
            productType = "subs",
            accountId = "acc-reset-1234",
            orderId = "GPA.NEW",
            purchaseTimeMillis = 1_700_000_000_000L,
            isAutoRenewing = true,
            isAcknowledged = true
        )
        coEvery { InAppBillingHandler.queryPlayActivePurchase(any()) } returns playSnap
        coEvery { mockSubscriptionStatusDb.getCurrentSubscription() } returns oldDbSub
        coEvery { mockSubscriptionStatusDb.getByPurchaseToken("tok-new-play") } returns null
        coEvery { InAppBillingHandler.resolveDidForServerCalls("acc-reset-1234", any(), true) } returns "did-1"
        coEvery {
            mockBillingBackendClient.acknowledgePurchase("acc-reset-1234", "did-1", "tok-new-play", "subs")
        } returns Pair(true, validPayload)
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        coEvery { EncryptedFileManager.write(any(), any<ByteArray>(), any()) } returns true
        coEvery { mockRpnProxyDb.update(any()) } returns 1
        coEvery { mockStateMachine.recoverExpiredSubscription(any()) } returns true
        every { mockAppConfig.getBraveMode() } returns mockk { every { isDnsFirewallMode() } returns true }
        every { VpnController.hasTunnel() } returns false

        val result = RpnProxyManager.resyncExpiredEntitlement()

        assertTrue("expected Recovered, got $result", result is RpnProxyManager.EntitlementRecoveryResult.Recovered)
        coVerify(exactly = 1) {
            mockStateMachine.recoverExpiredSubscription(match {
                it.purchaseToken == "tok-new-play" &&
                    it.planId.isEmpty() &&
                    it.productTitle.isEmpty() &&
                    it.windowDays == 0
            })
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    @Test
    fun `read-only entitlement helpers never call storedIdentityDidForCurrentEnv`() = runTest {
        val futurePayload = freshServerPayload()
        val futureBytes = wsJson(expiryMs = System.currentTimeMillis() + 86_400_000L)
        coEvery { mockBillingBackendClient.peekStoredDid() } returns ""
        coEvery { VpnController.getEntitlementDetails(any(), any()) } returns null
        stubLocalEntitlementFile(futureBytes)

        RpnProxyManager.getExpiryFromPayload(futurePayload)
        RpnProxyManager.getEntitlementDetails()
        RpnProxyManager.getIsTestEntitlement()

        val isPayloadUsableMethod = RpnProxyManager::class.java.getDeclaredMethod(
            "isPayloadUsable",
            String::class.java,
            kotlin.coroutines.Continuation::class.java
        ).apply { isAccessible = true }
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
            isPayloadUsableMethod.invoke(RpnProxyManager, futurePayload, cont)
        }

        // Also verify getIsTestEntitlement returns immediately when local entitlement is null.
        coEvery { mockRpnProxyDb.getProxyById(4) } returns null
        coEvery { EncryptedFileManager.readByteArray(any(), any<File>()) } returns ByteArray(0)
        RpnProxyManager.getIsTestEntitlement()

        coVerify(exactly = 0) { mockBillingBackendClient.storedIdentityDidForCurrentEnv() }
    }

    private fun makePurchaseDetail(id: String, purchaseToken: String = "tok", payload: String = "") = PurchaseDetail(
        productId = id, planId = id, productTitle = "", state = 1, planTitle = "",
        purchaseToken = purchaseToken, productType = "subs", purchaseTime = "", purchaseTimeMillis = 0,
        isAutoRenewing = true, accountId = "acc", deviceId = "", payload = payload, expiryTime = 0,
        status = 1, windowDays = 3, orderId = ""
    )
}
