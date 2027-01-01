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
package com.celzero.bravedns.database

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.preference.PreferenceManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.celzero.bravedns.backup.BackupHelper
import com.celzero.bravedns.rpnproxy.RpnProxyManager
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.service.DomainRulesManager
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.service.FirewallManager
import com.celzero.bravedns.service.IpRulesManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.service.ProxyManager
import com.celzero.bravedns.service.WireguardManager
import com.celzero.bravedns.shadows.ShadowBackend
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.InstalledAppsPermission
import com.celzero.bravedns.wireguard.WgHopManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ShadowBackend::class])
class RestoreUidRemappingTest {

    private lateinit var context: Context
    private lateinit var appDatabase: AppDatabase
    private lateinit var appInfoRepo: AppInfoRepository
    private lateinit var customDomainRepo: CustomDomainRepository
    private lateinit var customIpRepo: CustomIpRepository
    private lateinit var proxyMappingRepo: ProxyAppMappingRepository
    private lateinit var wgConfigFilesRepo: WgConfigFilesRepository
    private lateinit var persistentState: PersistentState
    private lateinit var appConfig: AppConfig
    private lateinit var eventLogger: EventLogger

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        File(context.filesDir, BackupHelper.TEMP_WG_DIR).deleteRecursively()
        File(context.filesDir, BackupHelper.BACKUP_WG_DIR).deleteRecursively()

        appDatabase =
            Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        appInfoRepo = appDatabase.appInfoRepository()
        customDomainRepo = appDatabase.customDomainRepository()
        customIpRepo = appDatabase.customIpRepository()
        proxyMappingRepo = appDatabase.wgApplicationMappingRepository()
        wgConfigFilesRepo = spyk(appDatabase.wgConfigFilesRepository())
        persistentState = PersistentState(context)
        appConfig = mockk(relaxed = true)
        eventLogger = mockk(relaxed = true)

        if (GlobalContext.getOrNull() != null) {
            stopKoin()
        }
        startKoin {
            modules(
                module {
                    single { context }
                    single { appDatabase }
                    single { appInfoRepo }
                    single { customDomainRepo }
                    single { customIpRepo }
                    single { proxyMappingRepo }
                    single { wgConfigFilesRepo }
                    single { persistentState }
                    single { appConfig }
                    single { eventLogger }
                }
            )
        }
        resetLazyKoinInjections()
    }

    @After
    fun tearDown() {
        unmockkAll()
        runCatching { appDatabase.close() }
        if (GlobalContext.getOrNull() != null) {
            stopKoin()
        }
        resetLazyKoinInjections()
        File(context.filesDir, BackupHelper.TEMP_WG_DIR).deleteRecursively()
        File(context.filesDir, BackupHelper.BACKUP_WG_DIR).deleteRecursively()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    private fun resetLazyKoinInjections() {
        overrideLazyDelegate(DomainRulesManager, "db\$delegate") {
            GlobalContext.get().get<CustomDomainRepository>()
        }
        overrideLazyDelegate(IpRulesManager, "db\$delegate") {
            GlobalContext.get().get<CustomIpRepository>()
        }
        overrideLazyDelegate(FirewallManager, "db\$delegate") {
            GlobalContext.get().get<AppInfoRepository>()
        }
        overrideLazyDelegate(FirewallManager, "persistentState\$delegate") {
            GlobalContext.get().get<PersistentState>()
        }
        overrideLazyDelegate(ProxyManager, "db\$delegate") {
            GlobalContext.get().get<ProxyAppMappingRepository>()
        }
        overrideLazyDelegate(ProxyManager, "appConfig\$delegate") {
            GlobalContext.get().get<AppConfig>()
        }
        overrideLazyDelegate(WireguardManager, "db\$delegate") {
            GlobalContext.get().get<WgConfigFilesRepository>()
        }
        overrideLazyDelegate(WireguardManager, "applicationContext\$delegate") {
            GlobalContext.get().get<Context>()
        }
        overrideLazyDelegate(WireguardManager, "appConfig\$delegate") {
            GlobalContext.get().get<AppConfig>()
        }
        overrideLazyDelegate(WireguardManager, "persistentState\$delegate") {
            GlobalContext.get().get<PersistentState>()
        }
    }

    private fun overrideLazyDelegate(owner: Any, delegateFieldName: String, supplier: () -> Any) {
        val delegateField = owner.javaClass.getDeclaredField(delegateFieldName)
        delegateField.isAccessible = true
        val lazyObj = delegateField.get(owner)
        val initField = lazyObj.javaClass.getDeclaredField("initializer")
        initField.isAccessible = true
        val valueField = lazyObj.javaClass.getDeclaredField("_value")
        valueField.isAccessible = true
        val uninitialized =
            Class.forName("kotlin.UNINITIALIZED_VALUE")
                .getDeclaredField("INSTANCE")
                .apply { isAccessible = true }
                .get(null)
        initField.set(lazyObj, supplier)
        valueField.set(lazyObj, uninitialized)
    }

    // --- DomainRulesManager UID remapping tests ---

    @Test
    fun `DomainRulesManager updateUids preserves all rules across 2-app swap and 3-app chain`() =
        runBlocking {
            // 2-app swap: 10100 <-> 10101, including overlapping domain with distinct status
            customDomainRepo.insert(customDomain("shared.example", 10100, DomainRulesManager.Status.BLOCK.id))
            customDomainRepo.insert(customDomain("only100.example", 10100, DomainRulesManager.Status.BLOCK.id))
            customDomainRepo.insert(customDomain("shared.example", 10101, DomainRulesManager.Status.TRUST.id))
            customDomainRepo.insert(customDomain("only101.example", 10101, DomainRulesManager.Status.TRUST.id))

            // 3-app chain: 10200 -> 10201 -> 10202 -> 10203
            customDomainRepo.insert(customDomain("chain.example", 10200, DomainRulesManager.Status.BLOCK.id))
            customDomainRepo.insert(customDomain("chain.example", 10201, DomainRulesManager.Status.TRUST.id))
            customDomainRepo.insert(customDomain("chain.example", 10202, DomainRulesManager.Status.NONE.id))
            customDomainRepo.insert(customDomain("step0.example", 10200, DomainRulesManager.Status.BLOCK.id))
            customDomainRepo.insert(customDomain("step1.example", 10201, DomainRulesManager.Status.TRUST.id))
            customDomainRepo.insert(customDomain("step2.example", 10202, DomainRulesManager.Status.BLOCK.id))

            DomainRulesManager.load()

            DomainRulesManager.updateUids(
                uids = listOf(10100, 10101, 10200, 10201, 10202),
                newUids = listOf(10101, 10100, 10201, 10202, 10203)
            )

            // Verify 2-app swap landed cleanly with zero clobbering
            assertEquals(
                DomainRulesManager.Status.TRUST.id,
                customDomainRepo.getCustomDomain(10100, "shared.example")?.status
            )
            assertNotNull(customDomainRepo.getCustomDomain(10100, "only101.example"))
            assertNull(customDomainRepo.getCustomDomain(10100, "only100.example"))

            assertEquals(
                DomainRulesManager.Status.BLOCK.id,
                customDomainRepo.getCustomDomain(10101, "shared.example")?.status
            )
            assertNotNull(customDomainRepo.getCustomDomain(10101, "only100.example"))
            assertNull(customDomainRepo.getCustomDomain(10101, "only101.example"))

            // Verify 3-app chain landed cleanly on 10201, 10202, 10203 and vacated 10200
            assertTrue(customDomainRepo.getDomainsByUID(10200).isEmpty())
            assertEquals(
                DomainRulesManager.Status.BLOCK.id,
                customDomainRepo.getCustomDomain(10201, "chain.example")?.status
            )
            assertNotNull(customDomainRepo.getCustomDomain(10201, "step0.example"))
            assertEquals(
                DomainRulesManager.Status.TRUST.id,
                customDomainRepo.getCustomDomain(10202, "chain.example")?.status
            )
            assertNotNull(customDomainRepo.getCustomDomain(10202, "step1.example"))
            assertEquals(
                DomainRulesManager.Status.NONE.id,
                customDomainRepo.getCustomDomain(10203, "chain.example")?.status
            )
            assertNotNull(customDomainRepo.getCustomDomain(10203, "step2.example"))
        }

    // --- IpRulesManager UID remapping tests ---

    @Test
    fun `IpRulesManager updateUids preserves all rules across 2-app swap and 3-app chain`() =
        runBlocking {
            // 2-app swap: 10100 <-> 10101
            customIpRepo.insert(customIp("1.1.1.1", 10100, IpRulesManager.IpRuleStatus.BLOCK.id))
            customIpRepo.insert(customIp("2.2.2.2", 10100, IpRulesManager.IpRuleStatus.BLOCK.id))
            customIpRepo.insert(customIp("1.1.1.1", 10101, IpRulesManager.IpRuleStatus.TRUST.id))
            customIpRepo.insert(customIp("3.3.3.3", 10101, IpRulesManager.IpRuleStatus.TRUST.id))

            // 3-app chain: 10200 -> 10201 -> 10202 -> 10203
            customIpRepo.insert(customIp("8.8.8.8", 10200, IpRulesManager.IpRuleStatus.BLOCK.id))
            customIpRepo.insert(customIp("8.8.8.8", 10201, IpRulesManager.IpRuleStatus.TRUST.id))
            customIpRepo.insert(customIp("8.8.8.8", 10202, IpRulesManager.IpRuleStatus.NONE.id))
            customIpRepo.insert(customIp("9.9.9.0", 10200, IpRulesManager.IpRuleStatus.BLOCK.id))
            customIpRepo.insert(customIp("9.9.9.1", 10201, IpRulesManager.IpRuleStatus.TRUST.id))
            customIpRepo.insert(customIp("9.9.9.2", 10202, IpRulesManager.IpRuleStatus.BLOCK.id))

            IpRulesManager.load()

            IpRulesManager.updateUids(
                uids = listOf(10100, 10101, 10200, 10201, 10202),
                newUids = listOf(10101, 10100, 10201, 10202, 10203)
            )

            assertEquals(
                IpRulesManager.IpRuleStatus.TRUST.id,
                customIpRepo.getCustomIpDetail(10100, "1.1.1.1", Constants.UNSPECIFIED_PORT)?.status
            )
            assertNotNull(customIpRepo.getCustomIpDetail(10100, "3.3.3.3", Constants.UNSPECIFIED_PORT))
            assertNull(customIpRepo.getCustomIpDetail(10100, "2.2.2.2", Constants.UNSPECIFIED_PORT))

            assertEquals(
                IpRulesManager.IpRuleStatus.BLOCK.id,
                customIpRepo.getCustomIpDetail(10101, "1.1.1.1", Constants.UNSPECIFIED_PORT)?.status
            )
            assertNotNull(customIpRepo.getCustomIpDetail(10101, "2.2.2.2", Constants.UNSPECIFIED_PORT))
            assertNull(customIpRepo.getCustomIpDetail(10101, "3.3.3.3", Constants.UNSPECIFIED_PORT))

            assertTrue(customIpRepo.getRulesByUid(10200).isEmpty())
            assertEquals(
                IpRulesManager.IpRuleStatus.BLOCK.id,
                customIpRepo.getCustomIpDetail(10201, "8.8.8.8", Constants.UNSPECIFIED_PORT)?.status
            )
            assertNotNull(customIpRepo.getCustomIpDetail(10201, "9.9.9.0", Constants.UNSPECIFIED_PORT))
            assertEquals(
                IpRulesManager.IpRuleStatus.TRUST.id,
                customIpRepo.getCustomIpDetail(10202, "8.8.8.8", Constants.UNSPECIFIED_PORT)?.status
            )
            assertNotNull(customIpRepo.getCustomIpDetail(10202, "9.9.9.1", Constants.UNSPECIFIED_PORT))
            assertEquals(
                IpRulesManager.IpRuleStatus.NONE.id,
                customIpRepo.getCustomIpDetail(10203, "8.8.8.8", Constants.UNSPECIFIED_PORT)?.status
            )
            assertNotNull(customIpRepo.getCustomIpDetail(10203, "9.9.9.2", Constants.UNSPECIFIED_PORT))
        }

    // --- Suffix-safe UID rule deletion test ---

    @Test
    fun `DomainRulesManager deleteRulesByUid deletes only target uid and preserves UID_EVERYBODY`() =
        runBlocking {
            customDomainRepo.insert(
                customDomain("target.example", 1000, DomainRulesManager.Status.BLOCK.id)
            )
            customDomainRepo.insert(
                customDomain(
                    "universal.example",
                    Constants.UID_EVERYBODY,
                    DomainRulesManager.Status.BLOCK.id
                )
            )
            DomainRulesManager.load()

            DomainRulesManager.deleteRulesByUid(1000)

            assertTrue(customDomainRepo.getDomainsByUID(1000).isEmpty())
            assertNotNull(
                customDomainRepo.getCustomDomain(Constants.UID_EVERYBODY, "universal.example")
            )
        }

    // --- RefreshDatabase shared-UID protection and ordering test ---

    @Test
    fun `RefreshDatabase ACTION_REFRESH_RESTORE preserves shared-UID rules and updates before adding`() =
        runBlocking {
            // Seed restored AppDatabase state:
            // - UID 10100 shared by kept + removed packages
            // - com.example.moved at old UID 10200, while new app took UID 10200
            appDatabase.appInfoDAO().insert(appInfo("com.example.shared.keep", 10100))
            appDatabase.appInfoDAO().insert(appInfo("com.example.shared.removed", 10100))
            appDatabase.appInfoDAO().insert(appInfo("com.example.moved", 10200))

            customDomainRepo.insert(
                customDomain("shared.uid.example", 10100, DomainRulesManager.Status.BLOCK.id)
            )
            customIpRepo.insert(
                customIp("1.2.3.4", 10100, IpRulesManager.IpRuleStatus.BLOCK.id)
            )
            customDomainRepo.insert(
                customDomain("moved.app.example", 10200, DomainRulesManager.Status.TRUST.id)
            )
            customIpRepo.insert(
                customIp("5.6.7.8", 10200, IpRulesManager.IpRuleStatus.TRUST.id)
            )

            // Register device-installed packages on PackageManager shadow
            val shadowPm = Shadows.shadowOf(context.packageManager)
            shadowPm.installPackage(packageInfo("com.example.shared.keep", 10100))
            shadowPm.installPackage(packageInfo("com.example.moved", 10300))
            shadowPm.installPackage(packageInfo("com.example.newcomer", 10200))

            mockkObject(InstalledAppsPermission)
            every { InstalledAppsPermission.isPackageQueryRestricted(any(), any()) } returns false

            mockkObject(FirewallManager)
            mockkObject(IpRulesManager)
            mockkObject(DomainRulesManager)
            mockkObject(WireguardManager)
            mockkObject(WgHopManager)
            mockkObject(RpnProxyManager)
            coEvery { WireguardManager.restoreProcessRetrieveWireGuardConfigs() } returns true
            coEvery { WireguardManager.load(any()) } returns 0
            coEvery { WgHopManager.load(any()) } returns 0
            coEvery { RpnProxyManager.load() } returns 0

            val refreshDb =
                RefreshDatabase(
                    ctx = context,
                    connTrackerRepository = mockk(relaxed = true),
                    dnsLogRepository = mockk(relaxed = true),
                    rethinkLogRepository = mockk(relaxed = true),
                    remoteServiceLogRepository = mockk(relaxed = true),
                    persistentState = persistentState,
                    eventLogger = eventLogger
                )

            refreshDb.process(RefreshDatabase.Action(RefreshDatabase.ACTION_REFRESH_RESTORE))

            // Shared UID 10100 rules must NOT be wiped when only one of the shared packages left
            coVerify(exactly = 0) { IpRulesManager.deleteRulesByUid(10100) }
            coVerify(exactly = 0) { DomainRulesManager.deleteRulesByUid(10100) }
            assertNotNull(customDomainRepo.getCustomDomain(10100, "shared.uid.example"))
            assertNotNull(
                customIpRepo.getCustomIpDetail(10100, "1.2.3.4", Constants.UNSPECIFIED_PORT)
            )

            // Moved package updated before newcomer package added
            coVerifyOrder {
                FirewallManager.updateUidAndResetTombstone(10200, 10300, "com.example.moved")
                FirewallManager.persistAppInfo(match { it.packageName == "com.example.newcomer" })
            }

            // Moved package now owns 10300 along with its remapped rules, newcomer owns 10200
            assertEquals(10300, appInfoRepo.getAppInfoUidForPackageName("com.example.moved"))
            assertEquals(10200, appInfoRepo.getAppInfoUidForPackageName("com.example.newcomer"))
            assertNotNull(customDomainRepo.getCustomDomain(10300, "moved.app.example"))
            assertNotNull(
                customIpRepo.getCustomIpDetail(10300, "5.6.7.8", Constants.UNSPECIFIED_PORT)
            )
        }

    // --- WireGuard configPath rebasing test ---

    @Test
    fun `WireguardManager performRestore rebases foreign configPath and updates db`() =
        runBlocking {
            val tempDir = File(context.filesDir, BackupHelper.TEMP_WG_DIR).apply { mkdirs() }
            val expectedConf = "[Interface]\nPrivateKey = testkey\n"
            File(tempDir, "1.conf").writeText(expectedConf)

            val wg =
                WgConfigFiles(
                    id = 1,
                    name = "wg1",
                    configPath = "/data/user/10/other.pkg/files/wireguard/1.conf",
                    serverResponse = "",
                    isActive = false,
                    isCatchAll = false,
                    isLockdown = false,
                    oneWireGuard = false,
                    useOnlyOnMetered = false,
                    isDeletable = true
                )
            appDatabase.wgConfigFilesDAO().insert(wg)

            WireguardManager.performRestore()

            val restoredFile = File(context.filesDir, "${BackupHelper.BACKUP_WG_DIR}/wg1.conf")
            assertTrue(restoredFile.exists())
            assertEquals(expectedConf, restoredFile.readText())

            val updatedRow = wgConfigFilesRepo.getWgConfigs().first { it.id == 1 }
            assertEquals(restoredFile.absolutePath, updatedRow.configPath)
            coVerify {
                wgConfigFilesRepo.update(
                    match { it.id == 1 && it.configPath == restoredFile.absolutePath }
                )
            }
        }

    // --- Helpers ---

    private fun customDomain(domain: String, uid: Int, status: Int): CustomDomain =
        CustomDomain(
            domain = domain,
            uid = uid,
            ips = "",
            type = DomainRulesManager.DomainType.DOMAIN.id,
            status = status,
            proxyId = "",
            proxyCC = "",
            modifiedTs = 100L,
            deletedTs = 0L,
            version = CustomDomain.getCurrentVersion()
        )

    private fun customIp(ip: String, uid: Int, status: Int): CustomIp =
        CustomIp().apply {
            this.uid = uid
            this.ipAddress = ip
            this.port = Constants.UNSPECIFIED_PORT
            this.protocol = ""
            this.isActive = true
            this.status = status
            this.ruleType = IpRulesManager.IPRuleType.IPV4.id
            this.wildcard = false
            this.modifiedDateTime = 100L
        }

    private fun appInfo(pkg: String, uid: Int): AppInfo =
        AppInfo(null).apply {
            this.packageName = pkg
            this.appName = pkg
            this.uid = uid
            this.isSystemApp = false
        }

    private fun packageInfo(pkg: String, uid: Int): PackageInfo =
        PackageInfo().apply {
            packageName = pkg
            applicationInfo =
                ApplicationInfo().apply {
                    packageName = pkg
                    this.uid = uid
                    name = pkg
                }
        }
}
