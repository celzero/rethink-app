package com.celzero.bravedns.tv.ui.rpn

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.android.billingclient.api.BillingClient
import com.celzero.bravedns.R
import com.celzero.bravedns.iab.InAppBillingHandler
import com.celzero.bravedns.iab.PricingPhase
import com.celzero.bravedns.iab.ProductDetail
import com.celzero.bravedns.iab.ServerApiError
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.tv.ui.createTvComposeRule
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.viewmodel.RethinkPlusViewModel
import com.celzero.bravedns.viewmodel.SubscriptionUiState
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
class RpnTvComponentsTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    @After
    fun tearDown() {
        try { stopKoin() } catch (_: Exception) {}
        unmockkAll()
    }

    @Test
    fun rpnActionRowVerticallyCentersContentInsideFixed72DpSurface() {
        var clicked = 0
        composeRule.setContent {
            RethinkTvTheme {
                RpnActionRow(
                    label = "Manage subscription",
                    support = "Google Play Store",
                    trailing = "Active",
                    icon = Icons.AutoMirrored.Filled.ReceiptLong,
                    onClick = { clicked++ },
                )
            }
        }

        val surfaceBounds = composeRule.onNode(hasClickAction()).fetchSemanticsNode().boundsInRoot
        val labelBounds = composeRule.onNodeWithText("Manage subscription", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val supportBounds = composeRule.onNodeWithText("Google Play Store", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val trailingBounds = composeRule.onNodeWithText("Active", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        val rowCenterY = (surfaceBounds.top + surfaceBounds.bottom) / 2f
        val textColumnCenterY = (labelBounds.top + supportBounds.bottom) / 2f
        val trailingCenterY = (trailingBounds.top + trailingBounds.bottom) / 2f

        assertTrue(
            "Expected label+support column center ($textColumnCenterY) to match 72.dp row center ($rowCenterY)",
            abs(textColumnCenterY - rowCenterY) <= 3f,
        )
        assertTrue(
            "Expected trailing badge center ($trailingCenterY) to match 72.dp row center ($rowCenterY)",
            abs(trailingCenterY - rowCenterY) <= 3f,
        )

        composeRule.onNode(hasClickAction()).performClick()
        assertEquals(1, clicked)
    }

    @Test
    fun mapRpnServerApiErrorMapsActionableErrorsAndIgnoresTransient() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val conflict = mapRpnServerApiError(
            context,
            ServerApiError.Conflict409(
                endpoint = "/g/stop",
                operation = ServerApiError.Operation.CANCEL,
                serverMessage = null,
                accountId = "cid-1",
                purchaseToken = "tok-1",
                sku = "sku-1",
            ),
        )
        assertNotNull(conflict)
        assertEquals(context.getString(R.string.conflict_title_cancel), conflict?.title)

        val unauth = mapRpnServerApiError(
            context,
            ServerApiError.Unauthorized401(
                operation = ServerApiError.Operation.CUSTOMER,
                accountId = "cid-1",
                deviceIdPrefix = "did-1234",
            ),
        )
        assertNotNull(unauth)
        assertEquals(context.getString(R.string.device_auth_error_title), unauth?.title)

        val notReg = mapRpnServerApiError(
            context,
            ServerApiError.DeviceNotRegistered(
                entitlementCid = "cid-ent",
                storedCid = "cid-old",
                deviceIdPrefix = "did-5678",
            ),
        )
        assertNotNull(notReg)
        assertEquals(context.getString(R.string.device_not_registered_title), notReg?.title)

        assertNull(mapRpnServerApiError(context, ServerApiError.GenericError(500, "err")))
        assertNull(mapRpnServerApiError(context, ServerApiError.NetworkError("timeout")))
        assertNull(mapRpnServerApiError(context, ServerApiError.None))
    }

    @Test
    fun rpnServerDetailOptionsListOmitsMobileDataOnlyToggle() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
            RethinkTvTheme {
                RpnServerDetailOptionsList(
                    isAuto = false,
                    appsCount = 3,
                    catchAllOn = false,
                    hopOn = false,
                    lockdownOn = true,
                    onAppsClick = {},
                    onToggleCatchAll = {},
                    onToggleHop = {},
                    onToggleLockdown = {},
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.apps_info_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.catch_all_wg_dialog_title)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.cd_dns_crypt_relay_heading)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.firewall_rule_global_lockdown)).assertIsDisplayed()
        assertEquals(
            0,
            composeRule.onAllNodesWithText("Mobile", substring = true, ignoreCase = true)
                .fetchSemanticsNodes()
                .size,
        )
    }

    @Test
    fun rpnExcludeCountriesScreenDisablesSaveWhenServerListIsEmpty() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        try { stopKoin() } catch (_: Exception) {}
        startKoin {
            modules(
                module {
                    single { mockk<PersistentState>(relaxed = true) }
                },
            )
        }
        mockkObject(RpnProxyManager)
        coEvery { RpnProxyManager.getWinServers() } returns emptyList()

        composeRule.setContent {
            RethinkTvTheme {
                RpnExcludeCountriesScreen(navController = null)
            }
        }

        val noServersText = context.getString(R.string.auto_exclude_cc_no_servers)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText(noServersText).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(context.getString(R.string.lbl_save)).assertIsNotEnabled()
    }

    @Test
    fun checkoutReadyContentRendersPlansWithoutLicenseTesterCopy() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val product = ProductDetail(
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
                    discountPercent = 0,
                ),
            ),
        )
        composeRule.setContent {
            RethinkTvTheme {
                CheckoutReadyContent(
                    state = SubscriptionUiState.Ready(
                        products = listOf(product),
                        isResubscribe = false,
                        availabilityData = null,
                    ),
                    cachedProducts = listOf(product),
                    selectedProduct = product.productId to product.planId,
                    productType = RethinkPlusViewModel.ProductTypeFilter.ONE_TIME,
                    extendMode = false,
                    purchaseInFlight = false,
                    onToggleType = {},
                    onSelectProduct = { _, _ -> },
                    onRestore = {},
                    onSubscribe = {},
                )
            }
        }

        composeRule.onNodeWithText(context.getString(R.string.get_rpn)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.restore_purchases)).assertIsDisplayed()

        val subscribeBounds = composeRule.onNodeWithText(context.getString(R.string.subscribe_title))
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val oneTimeBounds = composeRule.onNodeWithText(context.getString(R.string.one_time_label))
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Expected Subscribe toggle (${subscribeBounds.left}) to appear before One-time toggle (${oneTimeBounds.left})",
            subscribeBounds.left < oneTimeBounds.left,
        )

        assertEquals(
            0,
            composeRule.onAllNodesWithText("tester", substring = true, ignoreCase = true)
                .fetchSemanticsNodes()
                .size,
        )
        assertEquals(
            0,
            composeRule.onAllNodesWithText("license", substring = true, ignoreCase = true)
                .fetchSemanticsNodes()
                .size,
        )
    }

    @Test
    fun `shouldForceResubscribe handles active and lapsed states cleanly`() {
        org.junit.Assert.assertTrue(
            shouldForceResubscribe(
                resubscribeMode = true,
                state = com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Active
            )
        )
        org.junit.Assert.assertTrue(
            shouldForceResubscribe(
                resubscribeMode = true,
                state = com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Grace
            )
        )
        org.junit.Assert.assertFalse(
            shouldForceResubscribe(
                resubscribeMode = true,
                state = com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Cancelled
            )
        )
        org.junit.Assert.assertFalse(
            shouldForceResubscribe(
                resubscribeMode = true,
                state = com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Expired
            )
        )
        org.junit.Assert.assertFalse(
            shouldForceResubscribe(
                resubscribeMode = false,
                state = com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Active
            )
        )
    }

    @Test
    fun `localDbMasterConsumedOneTimePurchaseShowsValidActiveUiOnTvDashboardManageAndHub`() = kotlinx.coroutines.test.runTest {
        val futureExpiry = System.currentTimeMillis() + 30L * 86_400_000L
        val dbRow = com.celzero.bravedns.database.SubscriptionStatus().apply {
            id = 77
            productId = "onetime.tier"
            planId = "proxy-yearly-2"
            productTitle = "Rethink+ 2 Years"
            purchaseToken = "tok-consumed-inapp-master"
            accountId = "cid-master"
            status = com.celzero.bravedns.database.SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id
            purchaseTime = 1_000L
            billingExpiry = futureExpiry
            accountExpiry = futureExpiry
        }
        val repo = io.mockk.mockk<com.celzero.bravedns.database.SubscriptionStatusRepository>(relaxed = true)
        io.mockk.coEvery { repo.getCurrentSubscription() } returns dbRow

        val subData = io.mockk.mockk<com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionData>(relaxed = true)
        io.mockk.every { subData.purchaseDetail } returns null
        io.mockk.every { subData.subscriptionStatus } returns dbRow

        io.mockk.mockkObject(com.celzero.bravedns.rpnproxy.RpnProxyManager)
        io.mockk.mockkObject(com.celzero.bravedns.iab.InAppBillingHandler)
        io.mockk.mockkObject(com.celzero.bravedns.service.VpnController)
        io.mockk.every { com.celzero.bravedns.rpnproxy.RpnProxyManager.getSubscriptionData() } returns subData
        io.mockk.every { com.celzero.bravedns.rpnproxy.RpnProxyManager.getSubscriptionState() } returns com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Active
        io.mockk.coEvery { com.celzero.bravedns.iab.InAppBillingHandler.getObfuscatedDeviceId() } returns "did-master"
        io.mockk.coEvery { com.celzero.bravedns.service.VpnController.getWinExpiryTs() } returns futureExpiry
        io.mockk.coEvery { com.celzero.bravedns.service.VpnController.getWinIdentifier() } returns "win-master"

        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val dashboardUi = buildDashboardUi(ctx, repo, com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Active)
        org.junit.Assert.assertTrue(dashboardUi.hasValidSubscription)
        org.junit.Assert.assertTrue(dashboardUi.isActiveEntitlement)
        org.junit.Assert.assertTrue(dashboardUi.isOneTime)
        org.junit.Assert.assertFalse(dashboardUi.resubscribeReady)

        val manageUi = buildManageUi(ctx, repo, com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Active)
        org.junit.Assert.assertTrue(manageUi.isActive)
        org.junit.Assert.assertTrue(manageUi.isOneTime)
        org.junit.Assert.assertTrue(manageUi.hasPurchaseRow)
        org.junit.Assert.assertFalse(manageUi.showRefund)
        org.junit.Assert.assertFalse(manageUi.showCancel)

        assertEquals(RPN_SERVERS_ROUTE, rpnHubDestination())
    }

    @Test
    fun `cancelledSubsShowsResubscribeReadyOnTvDashboard`() = kotlinx.coroutines.test.runTest {
        val dbRow = com.celzero.bravedns.database.SubscriptionStatus().apply {
            id = 78
            productId = "standard"
            planId = "monthly"
            productTitle = "Rethink+ Standard"
            purchaseToken = "tok-subs-cancelled"
            accountId = "cid-subs"
            status = com.celzero.bravedns.database.SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id
            purchaseTime = 1_000L
            billingExpiry = System.currentTimeMillis() + 5L * 86_400_000L
        }
        val repo = io.mockk.mockk<com.celzero.bravedns.database.SubscriptionStatusRepository>(relaxed = true)
        io.mockk.coEvery { repo.getCurrentSubscription() } returns dbRow

        val pd = io.mockk.mockk<com.celzero.bravedns.iab.PurchaseDetail>(relaxed = true)
        io.mockk.every { pd.isAutoRenewing } returns false
        io.mockk.every { pd.productId } returns "standard"
        io.mockk.every { pd.planId } returns "monthly"
        io.mockk.every { pd.purchaseToken } returns "tok-subs-cancelled"

        val subData = io.mockk.mockk<com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionData>(relaxed = true)
        io.mockk.every { subData.purchaseDetail } returns pd
        io.mockk.every { subData.subscriptionStatus } returns dbRow

        io.mockk.mockkObject(com.celzero.bravedns.rpnproxy.RpnProxyManager)
        io.mockk.mockkObject(com.celzero.bravedns.iab.InAppBillingHandler)
        io.mockk.mockkObject(com.celzero.bravedns.service.VpnController)
        io.mockk.every { com.celzero.bravedns.rpnproxy.RpnProxyManager.getSubscriptionData() } returns subData
        io.mockk.coEvery { com.celzero.bravedns.iab.InAppBillingHandler.getObfuscatedDeviceId() } returns "did-subs"
        io.mockk.coEvery { com.celzero.bravedns.service.VpnController.getWinExpiryTs() } returns 0L
        io.mockk.coEvery { com.celzero.bravedns.service.VpnController.getWinIdentifier() } returns ""

        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val dashboardUi = buildDashboardUi(ctx, repo, com.celzero.bravedns.rpnproxy.SubscriptionStateMachineV2.SubscriptionState.Cancelled)
        org.junit.Assert.assertTrue(dashboardUi.resubscribeReady)
        org.junit.Assert.assertFalse(dashboardUi.isOneTime)
        org.junit.Assert.assertFalse(dashboardUi.isActiveEntitlement)
    }
}
