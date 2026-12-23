package com.celzero.bravedns.tv.ui

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lan
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.celzero.bravedns.R
import com.celzero.bravedns.RethinkDnsApplication
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.RemoteBlocklistPacksMapDao
import com.celzero.bravedns.database.RethinkDnsEndpoint
import com.celzero.bravedns.database.RethinkRemoteFileTagDao
import com.celzero.bravedns.database.SmartDnsEndpoint
import com.celzero.bravedns.database.SmartDnsMode
import com.celzero.bravedns.download.AppDownloadManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.RethinkBlocklistManager
import com.celzero.bravedns.service.RethinkBlocklistManager.RethinkBlocklistType
import com.celzero.bravedns.tv.ui.dns.RdnsPlusBlocklistStore
import com.celzero.bravedns.tv.ui.dns.normalizeDotEndpointUrl
import com.celzero.bravedns.tv.ui.logs.normalizeLogSearchQuery
import com.celzero.bravedns.tv.ui.proxy.ProxyStatusCard
import com.celzero.bravedns.tv.ui.theme.RethinkTvTheme
import com.celzero.bravedns.tv.ui.theme.TvColors
import com.celzero.bravedns.util.Constants
import com.celzero.firestack.settings.Settings
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.test.runTest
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
import org.robolectric.annotation.Config
import java.lang.reflect.Field
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TvProductionReadinessTest {

    @get:Rule
    val composeRule = createTvComposeRule()

    @After
    fun tearDown() {
        try {
            stopKoin()
        } catch (_: Exception) {
        }
        unmockkAll()
    }

    @Test
    fun constantsRethinkDnsPlusRemainsInvariantUnderTurkishLocale() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val endpointName = Constants.RETHINK_DNS_PLUS
            assertEquals("RDNS Plus", endpointName)
            assertTrue(endpointName == Constants.RETHINK_DNS_PLUS)
            assertTrue(endpointName.equals("rdns plus", ignoreCase = true))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun normalizeLogSearchQueryStripsRpnAndWireGuardPrefixesSafely() {
        assertEquals("us-east", normalizeLogSearchQuery("  RPN:us-east  "))
        assertEquals("12", normalizeLogSearchQuery("W:12"))
        assertEquals("W:nested", normalizeLogSearchQuery("RPN: W:nested "))
        assertEquals("example.com", normalizeLogSearchQuery("  example.com "))
    }

    @Test
    fun normalizeDotEndpointUrlHandlesSchemesIpv6AndRejectsInvalidInputs() {
        assertEquals("tls://dns.quad9.net", normalizeDotEndpointUrl("TLS://DNS.QUAD9.NET"))
        assertEquals("dns.google:853", normalizeDotEndpointUrl("  dns.google:853 "))
        assertEquals("[2606:4700:4700::1111]", normalizeDotEndpointUrl("2606:4700:4700::1111"))
        assertEquals("tls://[2606:4700:4700::1111]:853", normalizeDotEndpointUrl("tls://[2606:4700:4700::1111]:853"))

        assertNull(normalizeDotEndpointUrl(""))
        assertNull(normalizeDotEndpointUrl("https://dns.google"))
        assertNull(normalizeDotEndpointUrl("tls://https://dns.google"))
        assertNull(normalizeDotEndpointUrl("dns.google/dns-query"))
        assertNull(normalizeDotEndpointUrl("dns.google:70000"))
    }

    @Test
    fun maybeForceTvDebugTestModeSetsAppTestModeFromDebugFlag() {
        val mockPersistentState = mockk<PersistentState>(relaxed = true)
        try {
            stopKoin()
        } catch (_: Exception) {
        }
        startKoin {
            modules(module {
                single { mockPersistentState }
            })
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val originalDebug = RethinkDnsApplication.DEBUG
        try {
            RethinkDnsApplication.DEBUG = true
            RethinkDnsApplication.maybeForceTvDebugTestMode(app)
            verify { mockPersistentState.appTestMode = true }

            RethinkDnsApplication.DEBUG = false
            RethinkDnsApplication.maybeForceTvDebugTestMode(app)
            verify { mockPersistentState.appTestMode = false }
        } finally {
            RethinkDnsApplication.DEBUG = originalDebug
        }
    }

    @Test
    fun rdnsPlusBlocklistStoreApplyUpdatesEndpointAndActivatesRdnsPlus() = runTest {
        val mockAppConfig = mockk<AppConfig>(relaxed = true)
        val mockPersistentState = mockk<PersistentState>(relaxed = true)
        val mockDownloadManager = mockk<AppDownloadManager>(relaxed = true)
        val mockPacksDao = mockk<RemoteBlocklistPacksMapDao>(relaxed = true)
        val mockFileTagDao = mockk<RethinkRemoteFileTagDao>(relaxed = true)
        val ctx = ApplicationProvider.getApplicationContext<Context>()

        val endpoint = RethinkDnsEndpoint(
            name = Constants.RETHINK_DNS_PLUS,
            url = Constants.RETHINK_BASE_URL_MAX,
            uid = Constants.MISSING_UID,
            desc = "",
            isActive = false,
            isCustom = false,
            latency = 0,
            blocklistCount = 0,
            modifiedDataTime = 0L,
        )
        coEvery { mockAppConfig.isRethinkDnsPlusConnected() } returns false
        coEvery { mockAppConfig.enableRethinkDnsPlus() } just Runs
        coEvery { mockAppConfig.getRethinkPlusEndpoint() } returns endpoint
        coEvery { mockAppConfig.updateRethinkEndpoint(any(), any(), any()) } just Runs

        mockkObject(RethinkBlocklistManager)
        coEvery { RethinkBlocklistManager.getStamp(setOf(1, 2), RethinkBlocklistType.REMOTE) } returns "1:Ag=="
        coEvery { RethinkBlocklistManager.getTagsFromStamp("1:Ag==", RethinkBlocklistType.REMOTE) } returns setOf(1, 2)

        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        fun swapStoreDelegate(fieldName: String, replacement: Any?): Any? {
            val field = RdnsPlusBlocklistStore::class.java.getDeclaredField(fieldName)
            field.isAccessible = true
            val offset = unsafeClass.getMethod("staticFieldOffset", Field::class.java).invoke(theUnsafe, field)
            val base = unsafeClass.getMethod("staticFieldBase", Field::class.java).invoke(theUnsafe, field)
            val prev = field.get(null)
            unsafeClass
                .getMethod("putObject", Any::class.java, Long::class.javaPrimitiveType, Any::class.java)
                .invoke(theUnsafe, base, offset, replacement)
            return prev
        }

        val prevAppConfig = swapStoreDelegate("appConfig\$delegate", lazyOf(mockAppConfig))
        val prevPersistent = swapStoreDelegate("persistentState\$delegate", lazyOf(mockPersistentState))
        val prevDownload = swapStoreDelegate("appDownloadManager\$delegate", lazyOf(mockDownloadManager))
        val prevPacks = swapStoreDelegate("remoteBlocklistPacksMapDao\$delegate", lazyOf(mockPacksDao))
        val prevTags = swapStoreDelegate("remoteFileTagDao\$delegate", lazyOf(mockFileTagDao))
        val prevCtx = swapStoreDelegate("applicationContext\$delegate", lazyOf(ctx))
        try {
            val applied = RdnsPlusBlocklistStore.apply(setOf(1, 2), activateEndpoint = true)
            assertTrue(applied)
            coVerify {
                mockAppConfig.updateRethinkEndpoint(
                    Constants.RETHINK_DNS_PLUS,
                    Constants.RETHINK_BASE_URL_MAX + "1:Ag==",
                    2,
                )
            }
            coVerify(atLeast = 1) { mockAppConfig.enableRethinkDnsPlus() }
        } finally {
            swapStoreDelegate("appConfig\$delegate", prevAppConfig)
            swapStoreDelegate("persistentState\$delegate", prevPersistent)
            swapStoreDelegate("appDownloadManager\$delegate", prevDownload)
            swapStoreDelegate("remoteBlocklistPacksMapDao\$delegate", prevPacks)
            swapStoreDelegate("remoteFileTagDao\$delegate", prevTags)
            swapStoreDelegate("applicationContext\$delegate", prevCtx)
        }
    }

    @Test
    fun smartDnsNoFilterModeRemainsAvailableAndMapsToPlusFilterNone() {
        assertTrue(SmartDnsEndpoint.isNoFilterMode(SmartDnsMode.NO_FILTER.mode))
        assertEquals(Settings.PlusFilterNone, SmartDnsMode.getTunMode(SmartDnsMode.NO_FILTER.mode))
    }

    @Test
    fun tvBannerAssetHasStandardLeanbackDimensions() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val opts = BitmapFactory.Options().apply { inScaled = false }
        val bitmap = BitmapFactory.decodeResource(ctx.resources, R.drawable.tv_banner, opts)
        assertNotNull(bitmap)
        assertEquals(320, bitmap!!.width)
        assertEquals(180, bitmap.height)
    }

    @Test
    fun proxyStatusCardUsesExplicitIsActiveForNonEnglishStatus() {
        composeRule.setContent {
            RethinkTvTheme {
                ProxyStatusCard(
                    icon = Icons.Filled.Lan,
                    accent = TvColors.OnTertiaryContainer,
                    accentContainer = TvColors.TertiaryContainer,
                    label = "SOCKS5",
                    value = "Aktif · 1.2.3.4:1080",
                    isActive = true,
                    onClick = {},
                )
            }
        }

        composeRule.onNodeWithText("SOCKS5").assertIsDisplayed()
        composeRule.onNodeWithText("Aktif · 1.2.3.4:1080").assertIsDisplayed()
    }
}
