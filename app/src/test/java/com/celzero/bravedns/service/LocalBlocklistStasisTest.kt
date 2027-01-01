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
package com.celzero.bravedns.service

import android.content.Context
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.celzero.bravedns.R
import com.celzero.bravedns.backup.BackupHelper
import com.celzero.bravedns.customdownloader.LocalBlocklistCoordinator
import com.celzero.bravedns.data.AppConfig
import com.celzero.bravedns.database.ConnectionTrackerRepository
import com.celzero.bravedns.database.LocalBlocklistPacksMapRepository
import com.celzero.bravedns.database.RethinkLocalFileTagRepository
import com.celzero.bravedns.download.AppDownloadManager
import com.celzero.bravedns.download.BlocklistDownloadHelper
import com.celzero.bravedns.net.go.GoVpnAdapter
import com.celzero.bravedns.service.RethinkBlocklistManager.DownloadType
import com.celzero.bravedns.service.RethinkBlocklistManager.RethinkBlocklistType.LOCAL
import com.celzero.bravedns.ui.HomeScreenActivity
import com.celzero.bravedns.ui.fragment.RethinkBlocklistFragment
import com.celzero.bravedns.util.Constants
import com.celzero.bravedns.util.Utilities
import com.celzero.bravedns.viewmodel.RethinkBlocklistViewModel
import com.celzero.firestack.backend.Backend
import com.celzero.firestack.backend.DNSResolver
import com.celzero.firestack.backend.RDNS
import com.celzero.firestack.intra.Tunnel
import io.mockk.Runs
import io.mockk.clearAllMocks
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.objenesis.ObjenesisStd
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalBlocklistStasisTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private lateinit var persistentState: PersistentState
    private lateinit var appConfig: AppConfig

    @Before
    fun setUp() {
        BackupHelper.isRestoreDbSwapInProgress = false
        BackupHelper.isRestoreRestartPending = false
        Dispatchers.setMain(mainDispatcher)
        context = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        persistentState = mockk(relaxed = true)
        appConfig = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
        clearAllMocks()
        BackupHelper.isRestoreDbSwapInProgress = false
        BackupHelper.isRestoreRestartPending = false
        HomeScreenActivity.stasisAutoDownloadState.set(HomeScreenActivity.Companion.StasisAutoDownloadState.IDLE)
    }

    private fun awaitCondition(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var met = predicate()
        while (!met && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
            met = predicate()
        }
        assertTrue("Timed out waiting for condition", met)
    }

    private fun newGoVpnAdapter(tunnel: Tunnel): GoVpnAdapter {
        val adapter = ObjenesisStd().newInstance(GoVpnAdapter::class.java)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val connTracker = mockk<ConnectionTrackerRepository>(relaxed = true)
        val eventLogger = mockk<EventLogger>(relaxed = true)

        GoVpnAdapter::class.java.getDeclaredField("persistentState\$delegate").apply {
            isAccessible = true
            set(adapter, lazy { persistentState })
        }
        GoVpnAdapter::class.java.getDeclaredField("appConfig\$delegate").apply {
            isAccessible = true
            set(adapter, lazy { appConfig })
        }
        GoVpnAdapter::class.java.getDeclaredField("connTrackerDb\$delegate").apply {
            isAccessible = true
            set(adapter, lazy { connTracker })
        }
        GoVpnAdapter::class.java.getDeclaredField("eventLogger\$delegate").apply {
            isAccessible = true
            set(adapter, lazy { eventLogger })
        }
        GoVpnAdapter::class.java.getDeclaredField("context").apply {
            isAccessible = true
            set(adapter, context)
        }
        GoVpnAdapter::class.java.getDeclaredField("externalScope").apply {
            isAccessible = true
            set(adapter, scope)
        }
        GoVpnAdapter::class.java.getDeclaredField("tunnel").apply {
            isAccessible = true
            set(adapter, tunnel)
        }
        return adapter
    }

    // ------------------------------------------------------------------------
    // RethinkBlocklistViewModel stasis
    // ------------------------------------------------------------------------

    @Test
    fun `RethinkBlocklistViewModel preserves stamp and selections in stasis when RDNS is null and decodes on reconfigure`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        every { persistentState.blocklistEnabled } returns true
        every { persistentState.localBlocklistStamp } returns "1:teststamp"
        every { persistentState.numberOfLocalBlocklists } returns 5
        coEvery { VpnController.getRDNS(LOCAL) } returns null
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(1, 2, 3, 4, 5)

        val vm = RethinkBlocklistViewModel(persistentState, appConfig)
        vm.configure(LOCAL, "", "")

        awaitCondition { vm.selectedFileTags.value == setOf(1, 2, 3, 4, 5) }
        assertEquals("1:teststamp", vm.modifiedStamp)
        assertFalse(vm.isStampChanged())

        val applied = vm.applyStamp()
        assertFalse(applied)
        verify(exactly = 0) { persistentState.localBlocklistStamp = any() }
        verify(exactly = 0) { persistentState.numberOfLocalBlocklists = any() }

        vm.revertStamp()
        coVerify(exactly = 0) { RethinkBlocklistManager.clearTagsSelectionLocal() }
        verify(exactly = 0) { persistentState.numberOfLocalBlocklists = any() }

        // Now RDNS becomes available; reconfigure should decode tags and update _selectedFileTags
        val rdns = mockk<RDNS>(relaxed = true)
        val stampEncodedLatch = CountDownLatch(1)
        coEvery { VpnController.getRDNS(LOCAL) } returns rdns
        coEvery { RethinkBlocklistManager.getTagsFromStamp("1:teststamp", LOCAL) } returns setOf(10, 20)
        coEvery { RethinkBlocklistManager.getStamp(setOf(10, 20), LOCAL) } answers {
            stampEncodedLatch.countDown()
            "1:teststamp"
        }

        vm.reconfigure(LOCAL, "", "")

        awaitCondition { vm.selectedFileTags.value == setOf(10, 20) }
        assertTrue(stampEncodedLatch.await(2, TimeUnit.SECONDS))
        assertEquals("1:teststamp", vm.modifiedStamp)
    }

    // ------------------------------------------------------------------------
    // GoVpnAdapter.setRDNSLocal stasis
    // ------------------------------------------------------------------------

    @Test
    fun `GoVpnAdapter setRDNSLocal keeps blocklistEnabled true and preserves timestamp and stamp when local files missing`() = runBlocking {
        val tunnel = mockk<Tunnel>(relaxed = true)
        val resolver = mockk<DNSResolver>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.resolver } returns resolver
        every {
            resolver.setRdnsLocal(any(), any(), any(), any())
        } throws RuntimeException("missing local blocklist files")

        var blocklistEnabled = true
        every { persistentState.blocklistEnabled } answers { blocklistEnabled }
        every { persistentState.blocklistEnabled = any() } answers { blocklistEnabled = firstArg() }
        every { persistentState.localBlocklistTimestamp } returns 1700000000000L
        every { persistentState.localBlocklistStamp } returns "1:teststamp"

        val adapter = newGoVpnAdapter(tunnel)
        adapter.setRDNSLocal()

        assertTrue(persistentState.blocklistEnabled)
        verify(exactly = 0) { persistentState.blocklistEnabled = false }
        verify(exactly = 0) { persistentState.localBlocklistTimestamp = any() }
        verify(exactly = 0) { persistentState.localBlocklistStamp = any() }
    }

    // ------------------------------------------------------------------------
    // AppDownloadManager
    // ------------------------------------------------------------------------

    @Test
    fun `AppDownloadManager isDownloadRequired treats missing local files as SUCCESS even when localBlocklistTimestamp equals serverTs`() = runBlocking {
        val serverTs = 1700000000000L
        every { persistentState.localBlocklistTimestamp } returns serverTs
        every { persistentState.appVersion } returns 100
        every { persistentState.routeRethinkInRethink } returns false
        every { persistentState.newestLocalBlocklistTimestamp = any() } just Runs

        mockkObject(BlocklistDownloadHelper.Companion)
        val response = BlocklistDownloadHelper.BlocklistUpdateServerResponse(
            version = 1,
            update = true,
            timestamp = serverTs
        )
        coEvery {
            BlocklistDownloadHelper.checkBlocklistUpdate(Constants.INIT_TIME_MS, 100, 0, false)
        } returns response
        every { BlocklistDownloadHelper.getDownloadableTimestamp(response) } returns serverTs

        val manager = AppDownloadManager(context, persistentState)
        manager.isDownloadRequired(DownloadType.LOCAL)

        assertEquals(AppDownloadManager.DownloadManagerStatus.SUCCESS, manager.downloadRequired.value)
        verify(exactly = 1) { persistentState.newestLocalBlocklistTimestamp = serverTs }
    }

    @Test
    fun `AppDownloadManager downloadLocalBlocklist rejects updatableTs equal to INIT_TIME_MS with FAILURE`() = runBlocking {
        mockkObject(Utilities)
        every { Utilities.isWebsiteFlavour() } returns true
        every { Utilities.isFdroidFlavour() } returns false
        every { Utilities.isPlayStoreFlavour() } returns false
        every { Utilities.isTvFlavour() } returns false

        every { persistentState.appVersion } returns 100
        every { persistentState.routeRethinkInRethink } returns false

        mockkObject(BlocklistDownloadHelper.Companion)
        val response = BlocklistDownloadHelper.BlocklistUpdateServerResponse(
            version = 1,
            update = false,
            timestamp = Constants.INIT_TIME_MS
        )
        coEvery {
            BlocklistDownloadHelper.checkBlocklistUpdate(any(), 100, 0, false)
        } returns response
        every { BlocklistDownloadHelper.getDownloadableTimestamp(response) } returns Constants.INIT_TIME_MS

        val spiedContext = spyk(context)
        every { spiedContext.getString(R.string.download_err_internal) } returns "Internal error"

        val manager = AppDownloadManager(spiedContext, persistentState)
        val status = manager.downloadLocalBlocklist(1700000000000L, isRedownload = false)

        assertEquals(AppDownloadManager.DownloadManagerStatus.FAILURE, status)
        assertTrue(manager.getDownloadState(DownloadType.LOCAL).value is AppDownloadManager.DownloadState.Error)
    }

    @Test
    fun `RethinkBlocklistViewModel revertStamp restores initial snapshot when RDNS becomes null without overwriting stamp`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        val rdns = mockk<RDNS>(relaxed = true)
        var currentDbTags = listOf(1, 2)
        every { persistentState.localBlocklistStamp } returns "1:orig"
        coEvery { VpnController.getRDNS(LOCAL) } returns rdns
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } answers { currentDbTags }
        coEvery { RethinkBlocklistManager.getTagsFromStamp("1:orig", LOCAL) } returns setOf(1, 2)
        coEvery { RethinkBlocklistManager.getStamp(any(), LOCAL) } returns "1:orig"
        coEvery { RethinkBlocklistManager.clearTagsSelectionLocal() } answers { currentDbTags = emptyList() }
        coEvery { RethinkBlocklistManager.updateFiletagsLocal(any(), 1) } answers {
            currentDbTags = firstArg<Set<Int>>().toList()
        }

        val vm = RethinkBlocklistViewModel(persistentState, appConfig)
        vm.configure(LOCAL, "", "")
        awaitCondition { vm.selectedFileTags.value == setOf(1, 2) }

        // Simulate immediate adapter DB write, then VPN stop (RDNS becomes null)
        currentDbTags = listOf(1, 2, 99)
        coEvery { VpnController.getRDNS(LOCAL) } returns null

        vm.revertStamp()

        assertEquals(listOf(1, 2), currentDbTags)
        coVerify(exactly = 1) { RethinkBlocklistManager.clearTagsSelectionLocal() }
        coVerify(exactly = 1) { RethinkBlocklistManager.updateFiletagsLocal(setOf(1, 2), 1) }
        verify(exactly = 0) { persistentState.localBlocklistStamp = any() }
    }

    @Test
    fun `RethinkBlocklistViewModel reconfigure cancels earlier initJob so stale DB tags are not posted`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        val oldInitEntered = CountDownLatch(1)
        val releaseOldInit = CountDownLatch(1)
        every { persistentState.localBlocklistStamp } returns "1:teststamp"
        coEvery { VpnController.getRDNS(LOCAL) } returns null
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } answers {
            oldInitEntered.countDown()
            releaseOldInit.await(2, TimeUnit.SECONDS)
            listOf(99)
        }

        val vm = RethinkBlocklistViewModel(persistentState, appConfig)
        vm.configure(LOCAL, "", "")
        assertTrue(oldInitEntered.await(2, TimeUnit.SECONDS))

        val rdns = mockk<RDNS>(relaxed = true)
        coEvery { VpnController.getRDNS(LOCAL) } returns rdns
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(10, 20)
        coEvery { RethinkBlocklistManager.getTagsFromStamp("1:teststamp", LOCAL) } returns setOf(10, 20)
        coEvery { RethinkBlocklistManager.getStamp(setOf(10, 20), LOCAL) } returns "1:teststamp"

        vm.reconfigure(LOCAL, "", "")
        releaseOldInit.countDown()

        awaitCondition { vm.selectedFileTags.value == setOf(10, 20) }
        Thread.sleep(100)
        assertEquals(setOf(10, 20), vm.selectedFileTags.value)
        assertTrue(vm.applyStamp())
    }

    @Test
    fun `AppDownloadManager autoDownloadLocalBlocklistIfMissing passes enableOnSuccess false`() = runBlocking {
        mockkObject(Utilities)
        every { Utilities.isWebsiteFlavour() } returns true
        every { Utilities.isFdroidFlavour() } returns false
        every { Utilities.isPlayStoreFlavour() } returns false
        every { Utilities.isTvFlavour() } returns false

        every { persistentState.blocklistEnabled } returns false
        every { persistentState.localBlocklistStamp } returns "1:saved"
        every { persistentState.localBlocklistTimestamp } returns 1700000000000L

        val manager = spyk(AppDownloadManager(context, persistentState))
        coEvery {
            manager.downloadLocalBlocklist(
                Constants.INIT_TIME_MS,
                isRedownload = true,
                forceInApp = true,
                enableOnSuccess = false
            )
        } returns AppDownloadManager.DownloadManagerStatus.STARTED

        val result = manager.autoDownloadLocalBlocklistIfMissing()

        assertEquals(AppDownloadManager.AutoDownloadResult.STARTED, result)
        coVerify(exactly = 1) {
            manager.downloadLocalBlocklist(
                Constants.INIT_TIME_MS,
                isRedownload = true,
                forceInApp = true,
                enableOnSuccess = false
            )
        }
    }

    @Test
    fun `AppDownloadManager autoDownloadLocalBlocklistIfMissing returns DEFERRED when backup active and FAILURE on download failure`() = runBlocking {
        mockkObject(Utilities)
        every { Utilities.isWebsiteFlavour() } returns true
        every { Utilities.isFdroidFlavour() } returns false
        every { Utilities.isPlayStoreFlavour() } returns false
        every { Utilities.isTvFlavour() } returns false

        every { persistentState.blocklistEnabled } returns true
        every { persistentState.localBlocklistStamp } returns "1:saved"
        every { persistentState.localBlocklistTimestamp } returns 1700000000000L

        val manager = spyk(AppDownloadManager(context, persistentState))
        BackupHelper.isRestoreDbSwapInProgress = true
        try {
            assertEquals(
                AppDownloadManager.AutoDownloadResult.DEFERRED,
                manager.autoDownloadLocalBlocklistIfMissing()
            )
        } finally {
            BackupHelper.isRestoreDbSwapInProgress = false
        }

        coEvery {
            manager.downloadLocalBlocklist(
                Constants.INIT_TIME_MS,
                isRedownload = true,
                forceInApp = true,
                enableOnSuccess = false
            )
        } returns AppDownloadManager.DownloadManagerStatus.FAILURE
        assertEquals(
            AppDownloadManager.AutoDownloadResult.FAILURE,
            manager.autoDownloadLocalBlocklistIfMissing()
        )
    }

    @Test
    fun `AppDownloadManager downloadLocalBlocklist sets pendingEnableLocalBlocklistOnDownload when joining active local download`() = runBlocking {
        mockkObject(Utilities)
        every { Utilities.isWebsiteFlavour() } returns true
        every { Utilities.isFdroidFlavour() } returns false
        every { Utilities.isPlayStoreFlavour() } returns false
        every { Utilities.isTvFlavour() } returns false

        var pendingEnable = false
        every { persistentState.pendingEnableLocalBlocklistOnDownload } answers { pendingEnable }
        every { persistentState.pendingEnableLocalBlocklistOnDownload = any() } answers {
            pendingEnable = firstArg()
        }

        val manager = spyk(AppDownloadManager(context, persistentState))
        every { manager.isDownloadWorkActive(DownloadType.LOCAL) } returns true

        assertEquals(
            AppDownloadManager.DownloadManagerStatus.IN_PROGRESS,
            manager.downloadLocalBlocklist(
                Constants.INIT_TIME_MS,
                isRedownload = true,
                forceInApp = true,
                enableOnSuccess = false
            )
        )
        assertFalse(pendingEnable)

        assertEquals(
            AppDownloadManager.DownloadManagerStatus.IN_PROGRESS,
            manager.downloadLocalBlocklist(
                Constants.INIT_TIME_MS,
                isRedownload = false,
                forceInApp = true,
                enableOnSuccess = true
            )
        )
        assertTrue(pendingEnable)
    }

    @Test
    fun `AppDownloadManager cancelDownload cancels CUSTOM_DOWNLOAD even when useCustomDownloadManager is false`() {
        every { persistentState.useCustomDownloadManager } returns false
        every { persistentState.androidDownloadManagerIds } returns ""

        val wm = WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<LocalBlocklistCoordinator>()
            .addTag(LocalBlocklistCoordinator.CUSTOM_DOWNLOAD)
            .setInitialDelay(1, TimeUnit.HOURS)
            .build()
        wm.enqueue(request).result.get()

        val manager = AppDownloadManager(context, persistentState)
        manager.cancelDownload(DownloadType.LOCAL)

        awaitCondition {
            wm.getWorkInfoById(request.id).get()?.state == WorkInfo.State.CANCELLED
        }
        assertEquals(
            AppDownloadManager.DownloadState.Success(DownloadType.LOCAL),
            AppDownloadManager.DownloadState.Success(DownloadType.LOCAL)
        )
        assertFalse(
            AppDownloadManager.DownloadState.Success(DownloadType.LOCAL) ==
                AppDownloadManager.DownloadState.Success(DownloadType.REMOTE)
        )
        assertFalse(
            AppDownloadManager.DownloadState.Starting(DownloadType.LOCAL) ==
                AppDownloadManager.DownloadState.Starting(DownloadType.REMOTE)
        )
        assertFalse(
            AppDownloadManager.DownloadState.Downloading(40, DownloadType.LOCAL) ==
                AppDownloadManager.DownloadState.Downloading(40, DownloadType.REMOTE)
        )
        assertFalse(
            AppDownloadManager.DownloadState.Processing(DownloadType.LOCAL) ==
                AppDownloadManager.DownloadState.Processing(DownloadType.REMOTE)
        )
    }

    @Test
    fun `RethinkBlocklistViewModel applyStamp recomputes from selectedFileTags after VPN restart instead of reusing stale modifiedStamp`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        val rdns = mockk<RDNS>(relaxed = true)
        every { persistentState.localBlocklistStamp } returns "1:initial"
        coEvery { VpnController.getRDNS(LOCAL) } returns rdns
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(1, 2)
        coEvery { RethinkBlocklistManager.getTagsFromStamp("1:initial", LOCAL) } returns setOf(1, 2)
        coEvery { RethinkBlocklistManager.getTagsFromStamp("", LOCAL) } returns emptySet()
        coEvery { RethinkBlocklistManager.getStamp(setOf(1, 2), LOCAL) } returns "1:initial"
        coEvery { RethinkBlocklistManager.getStamp(emptySet(), LOCAL) } returns ""

        val vm = RethinkBlocklistViewModel(persistentState, appConfig)
        vm.configure(LOCAL, "", "")
        awaitCondition { vm.selectedFileTags.value == setOf(1, 2) }
        assertEquals("1:initial", vm.modifiedStamp)

        // VPN stops: user clears tags while local RDNS is unavailable (modifiedStamp clears to empty)
        coEvery { VpnController.getRDNS(LOCAL) } returns null
        vm.updateSelectedFileTags(emptySet())
        awaitCondition { vm.selectedFileTags.value == emptySet<Int>() && vm.modifiedStamp == "" }
        assertEquals("", vm.modifiedStamp)
        assertTrue(vm.isStampChanged())

        // VPN restarts: Apply must recompute from authoritative selectedFileTags (emptySet)
        coEvery { VpnController.getRDNS(LOCAL) } returns rdns
        assertTrue(vm.applyStamp())
        assertEquals("", vm.modifiedStamp)
        verify { persistentState.localBlocklistStamp = "" }
        verify { persistentState.numberOfLocalBlocklists = 0 }
    }

    @Test
    fun `RethinkBlocklistViewModel restores initial stamp when re-selecting initial tags while RDNS unavailable`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        every { persistentState.localBlocklistStamp } returns "1:initial"
        coEvery { VpnController.getRDNS(LOCAL) } returns null
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(1, 2)

        val vm = RethinkBlocklistViewModel(persistentState, appConfig)
        vm.configure(LOCAL, "", "")
        awaitCondition { vm.selectedFileTags.value == setOf(1, 2) }
        assertEquals("1:initial", vm.modifiedStamp)
        assertFalse(vm.isStampChanged())

        vm.updateSelectedFileTags(emptySet())
        awaitCondition { vm.selectedFileTags.value == emptySet<Int>() && vm.modifiedStamp == "" }
        assertTrue(vm.isStampChanged())

        vm.updateSelectedFileTags(setOf(1, 2))
        awaitCondition { vm.selectedFileTags.value == setOf(1, 2) && vm.modifiedStamp == "1:initial" }
        assertFalse(vm.isStampChanged())
    }

    @Test
    fun `RethinkBlocklistViewModel applyStamp saves empty remote stamp when VPN stopped but blocks non-empty remote selection`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        val remote = RethinkBlocklistManager.RethinkBlocklistType.REMOTE
        val remoteUrl = Constants.RETHINK_BASE_URL_MAX + "1:initial"
        coEvery { VpnController.getRDNS(remote) } returns null
        coEvery { RethinkBlocklistManager.getSelectedFileTagsRemote() } returns listOf(1, 2)
        coEvery { RethinkBlocklistManager.getTagsFromStamp(any(), remote) } returns emptySet()
        coEvery { RethinkBlocklistManager.getStamp(emptySet(), remote) } returns ""
        coEvery { RethinkBlocklistManager.getStamp(setOf(1, 2), remote) } returns ""

        val vm = RethinkBlocklistViewModel(persistentState, appConfig)
        vm.configure(remote, "Custom", remoteUrl)
        awaitCondition { vm.selectedFileTags.value == setOf(1, 2) }

        // Non-empty selection while VPN stopped (RDNS unavailable) must stay blocked
        assertFalse(vm.applyStamp())
        coVerify(exactly = 0) { appConfig.updateRethinkEndpoint(any(), any(), any()) }

        // Clearing all remote selections does not need an encoder and must save ""
        vm.updateSelectedFileTags(emptySet())
        awaitCondition { vm.selectedFileTags.value == emptySet<Int>() }
        assertTrue(vm.isStampChanged())
        assertTrue(vm.applyStamp())
        assertEquals("", vm.modifiedStamp)
        coVerify(exactly = 1) {
            appConfig.updateRethinkEndpoint(
                Constants.RETHINK_DNS_PLUS,
                Constants.RETHINK_BASE_URL_MAX,
                0
            )
        }
    }

    @Test
    fun `RethinkBlocklistViewModel applyStamp enables local blocklists when blocklistEnabled is false and RDNS is null`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        every { persistentState.blocklistEnabled } returns false
        every { persistentState.localBlocklistStamp } returns ""
        coEvery { VpnController.getRDNS(LOCAL) } returns null
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(1, 2, 3)
        coEvery { RethinkBlocklistManager.getStamp(any(), LOCAL) } returns ""
        coEvery { RethinkBlocklistManager.getTagsFromStamp(any(), LOCAL) } returns emptySet()

        val vm = RethinkBlocklistViewModel(persistentState, appConfig)
        vm.configure(LOCAL, "", "")
        awaitCondition { vm.selectedFileTags.value == setOf(1, 2, 3) }

        assertTrue(vm.applyStamp())
        verify(exactly = 1) { persistentState.blocklistEnabled = true }
        verify(exactly = 1) { persistentState.numberOfLocalBlocklists = 3 }

        // Disabled state with a previous non-empty stamp must reject Apply while RDNS is null
        // so the older stamp cannot overwrite edited selections.
        every { persistentState.localBlocklistStamp } returns "1:old"
        val vmWithStamp = RethinkBlocklistViewModel(persistentState, appConfig)
        vmWithStamp.configure(LOCAL, "", "")
        awaitCondition { vmWithStamp.selectedFileTags.value == setOf(1, 2, 3) }
        vmWithStamp.updateSelectedFileTags(setOf(4))
        awaitCondition { vmWithStamp.selectedFileTags.value == setOf(4) }
        assertFalse(vmWithStamp.applyStamp())
        verify(exactly = 0) { persistentState.localBlocklistStamp = "1:old" }
    }

    @Test
    fun `RethinkBlocklistViewModel applyStamp returns false when getStamp returns empty for non-empty tags`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        val rdns = mockk<RDNS>(relaxed = true)
        every { persistentState.blocklistEnabled } returns true
        every { persistentState.localBlocklistStamp } returns "1:initial"
        coEvery { VpnController.getRDNS(LOCAL) } returns rdns
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(1, 2)
        coEvery { RethinkBlocklistManager.getTagsFromStamp("1:initial", LOCAL) } returns setOf(1, 2)
        coEvery { RethinkBlocklistManager.getStamp(setOf(1, 2), LOCAL) } returns "1:initial"

        val vm = RethinkBlocklistViewModel(persistentState, appConfig)
        vm.configure(LOCAL, "", "")
        awaitCondition { vm.selectedFileTags.value == setOf(1, 2) }
        assertEquals("1:initial", vm.modifiedStamp)

        // Simulate RDNS failing to encode mid-Apply while modifiedStamp still holds stale value
        coEvery { RethinkBlocklistManager.getStamp(setOf(1, 2), LOCAL) } returns ""
        assertFalse(vm.applyStamp())
        verify(exactly = 0) { persistentState.localBlocklistStamp = any() }
    }

    @Test
    fun `BackupHelper runRestoreDbCriticalSection excludes concurrent blocklist DB writes and blocks after restart pending`() = runBlocking {
        val writeEntered = CountDownLatch(1)
        val allowWriteFinish = CountDownLatch(1)
        val restoreStarted = java.util.concurrent.atomic.AtomicBoolean(false)

        com.celzero.bravedns.backup.BackupHelper.isRestoreDbSwapInProgress = false
        com.celzero.bravedns.backup.BackupHelper.isRestoreRestartPending = false
        try {
            val writeJob = async(Dispatchers.IO) {
                com.celzero.bravedns.backup.BackupHelper.runWithBlocklistWriteExclusion {
                    writeEntered.countDown()
                    allowWriteFinish.await(2, TimeUnit.SECONDS)
                    true
                }
            }
            assertTrue(writeEntered.await(2, TimeUnit.SECONDS))

            val restoreJob = async(Dispatchers.IO) {
                com.celzero.bravedns.backup.BackupHelper.runRestoreDbCriticalSection {
                    restoreStarted.set(true)
                    com.celzero.bravedns.backup.BackupHelper.isRestoreRestartPending = true
                    true
                }
            }
            awaitCondition { com.celzero.bravedns.backup.BackupHelper.isRestoreDbSwapInProgress }
            assertFalse("Restore must wait for in-progress blocklist write", restoreStarted.get())

            allowWriteFinish.countDown()
            assertEquals(true, writeJob.await())
            assertEquals(true, restoreJob.await())
            assertTrue(restoreStarted.get())

            val postRestoreWrite = com.celzero.bravedns.backup.BackupHelper.runWithBlocklistWriteExclusion { true }
            assertEquals(null, postRestoreWrite)
        } finally {
            com.celzero.bravedns.backup.BackupHelper.isRestoreDbSwapInProgress = false
            com.celzero.bravedns.backup.BackupHelper.isRestoreRestartPending = false
        }
    }

    @Test
    fun `RethinkBlocklistManager defers reconciliation when RDNS is null and converges on setRDNSLocal`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        var currentDbTags = listOf(1)
        every { persistentState.localBlocklistTimestamp } returns 1700000000000L
        every { persistentState.localBlocklistStamp } returns "1:teststamp"
        coEvery { VpnController.getRDNS(LOCAL) } returns null
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } answers { currentDbTags }
        coEvery { RethinkBlocklistManager.clearTagsSelectionLocal() } answers { currentDbTags = emptyList() }
        coEvery { RethinkBlocklistManager.updateFiletagsLocal(any(), 1) } answers {
            currentDbTags = firstArg<Set<Int>>().toList()
        }

        // First call with LOCAL RDNS null must return false (no in-memory flag required).
        assertFalse(RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState))

        val localRdns = mockk<RDNS>(relaxed = true)
        every { localRdns.stampToFlags("1:teststamp") } returns "2,3"
        val resolver = mockk<DNSResolver>(relaxed = true)
        every { resolver.rdnsLocal } returns localRdns
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.resolver } returns resolver

        val adapter = newGoVpnAdapter(tunnel)
        adapter.setRDNSLocal()

        assertEquals(listOf(2, 3), currentDbTags)
        verify(exactly = 1) { persistentState.numberOfLocalBlocklists = 2 }
        verify(exactly = 1) { localRdns.stamp = "1:teststamp" }
        assertTrue(RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState, localRdns))
    }

    @Test
    fun `RethinkBlocklistManager reconcileLocalBlocklistState releases mutex before applying stamp and handles empty durable state`() = runBlocking {
        mockkObject(RethinkBlocklistManager)

        var storedStamp = ""
        val localRdns = mockk<RDNS>(relaxed = true)
        every { persistentState.localBlocklistStamp } answers { storedStamp }
        every { persistentState.localBlocklistStamp = any() } answers { storedStamp = firstArg() }
        every {
            localRdns.flagsToStamp("2,3", Backend.EB32)
        } returns "1:computed"
        every { localRdns.stampToFlags("1:computed") } returns "2,3"
        var mutexAvailableDuringStampApply = false
        every { localRdns.stamp = "1:computed" } answers {
            mutexAvailableDuringStampApply = runBlocking {
                kotlinx.coroutines.withTimeout(2_000L) {
                    BackupHelper.runWithBlocklistWriteExclusion { true } == true
                }
            }
        }
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(2, 3)

        assertTrue(RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState, localRdns))
        assertEquals("1:computed", storedStamp)
        assertTrue(mutexAvailableDuringStampApply)

        // Empty saved stamp and empty DB tags is already converged.
        storedStamp = ""
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns emptyList()
        assertTrue(RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState, localRdns = null))
    }

    @Test
    fun `RethinkBlocklistManager reconcileLocalBlocklistState returns false on stamp apply failure and recovers on setRDNSLocal`() = runBlocking {
        mockkObject(RethinkBlocklistManager)

        var storedStamp = ""
        val localRdns = mockk<RDNS>(relaxed = true)
        every { persistentState.localBlocklistStamp } answers { storedStamp }
        every { persistentState.localBlocklistStamp = any() } answers { storedStamp = firstArg() }
        every {
            localRdns.flagsToStamp("2,3", Backend.EB32)
        } returns "1:computed"
        every { localRdns.stampToFlags("1:computed") } returns "2,3"
        every { localRdns.stamp = any() } throws RuntimeException("boom")
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(2, 3)

        assertFalse(RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState, localRdns))
        assertEquals("1:computed", storedStamp)

        // Retry with a healthy RDNS through GoVpnAdapter.setRDNSLocal() applies the saved stamp.
        val healthyRdns = mockk<RDNS>(relaxed = true)
        every { healthyRdns.stampToFlags("1:computed") } returns "2,3"
        val resolver = mockk<DNSResolver>(relaxed = true)
        every { resolver.rdnsLocal } returns healthyRdns
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.resolver } returns resolver
        val adapter = newGoVpnAdapter(tunnel)

        adapter.setRDNSLocal()

        verify(exactly = 1) { healthyRdns.stamp = "1:computed" }
        assertTrue(RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState, healthyRdns))
    }

    @Test
    fun `RethinkBlocklistManager readJson skips persistence commit when restore flag turns true before commit`() = runBlocking {
        val ts = 1700000001234L
        val dir = File(
            Utilities.blocklistDownloadBasePath(
                context,
                Constants.LOCAL_BLOCKLIST_DOWNLOAD_FOLDER_NAME,
                ts
            )
        )
        dir.mkdirs()
        File(dir, Constants.ONDEVICE_BLOCKLIST_FILE_TAG).writeText("{}")

        val mockLocalRepo = mockk<RethinkLocalFileTagRepository>(relaxed = true)
        val mockPacksRepo = mockk<LocalBlocklistPacksMapRepository>(relaxed = true)
        coEvery { mockLocalRepo.getSelectedTags() } returns emptyList()
        coEvery { mockPacksRepo.insertAll(any()) } answers {
            BackupHelper.isRestoreDbSwapInProgress = true
        }

        BackupHelper.isRestoreDbSwapInProgress = false
        BackupHelper.isRestoreRestartPending = false
        var committed = false
        stopKoin()
        startKoin {
            modules(
                module {
                    single<RethinkLocalFileTagRepository> { mockLocalRepo }
                    single<LocalBlocklistPacksMapRepository> { mockPacksRepo }
                    single<PersistentState> { persistentState }
                }
            )
        }
        try {
            val ok = RethinkBlocklistManager.readJson(context, DownloadType.LOCAL, ts) {
                committed = true
                persistentState.localBlocklistTimestamp = ts
            }

            assertFalse(ok)
            assertFalse(committed)
            verify(exactly = 0) { persistentState.localBlocklistTimestamp = any() }
        } finally {
            BackupHelper.isRestoreDbSwapInProgress = false
            BackupHelper.isRestoreRestartPending = false
            stopKoin()
            Utilities.deleteRecursive(dir)
        }
    }

    @Test
    fun `GoVpnAdapter setRDNSLocal recovers from empty stamp and durable DB tags with no in-memory flag`() = runBlocking {
        mockkObject(RethinkBlocklistManager)

        var storedStamp = ""
        every { persistentState.blocklistEnabled } returns true
        every { persistentState.localBlocklistTimestamp } returns 1700000000000L
        every { persistentState.localBlocklistStamp } answers { storedStamp }
        every { persistentState.localBlocklistStamp = any() } answers { storedStamp = firstArg() }
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(2, 3)

        val localRdns = mockk<RDNS>(relaxed = true)
        every { localRdns.flagsToStamp("2,3", Backend.EB32) } returns "1:computed"
        every { localRdns.stampToFlags("1:computed") } returns "2,3"
        val resolver = mockk<DNSResolver>(relaxed = true)
        every { resolver.rdnsLocal } returns localRdns
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.resolver } returns resolver

        val adapter = newGoVpnAdapter(tunnel)
        adapter.setRDNSLocal()

        assertEquals("1:computed", storedStamp)
        verify(exactly = 1) { persistentState.numberOfLocalBlocklists = 2 }
        verify(exactly = 1) { localRdns.stamp = "1:computed" }
    }

    @Test
    fun `RethinkBlocklistManager reconcileLocalBlocklistState leaves stamp empty on encode failure and retries via setRDNSLocal`() = runBlocking {
        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)

        var storedStamp = ""
        every { persistentState.localBlocklistStamp } answers { storedStamp }
        every { persistentState.localBlocklistStamp = any() } answers { storedStamp = firstArg() }
        coEvery { VpnController.getRDNS(LOCAL) } returns null
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(2, 3)

        // With empty stamp, non-empty DB tags, and null RDNS, reconciliation returns false.
        assertFalse(RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState))
        assertEquals("", storedStamp)

        // When flagsToStamp throws, stamp stays empty and reconciliation returns false.
        val flakyRdns = mockk<RDNS>(relaxed = true)
        every { flakyRdns.flagsToStamp("2,3", Backend.EB32) } throws RuntimeException("encode boom")
        assertFalse(RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState, flakyRdns))
        assertEquals("", storedStamp)

        // Empty encoded stamp also leaves durable stamp empty and returns false.
        val emptyRdns = mockk<RDNS>(relaxed = true)
        every { emptyRdns.flagsToStamp("2,3", Backend.EB32) } returns ""
        assertFalse(RethinkBlocklistManager.reconcileLocalBlocklistState(persistentState, emptyRdns))
        assertEquals("", storedStamp)

        // Subsequent attach through GoVpnAdapter.setRDNSLocal() retries and converges.
        val healthyRdns = mockk<RDNS>(relaxed = true)
        every { healthyRdns.flagsToStamp("2,3", Backend.EB32) } returns "1:computed"
        val resolver = mockk<DNSResolver>(relaxed = true)
        every { resolver.rdnsLocal } returns healthyRdns
        val tunnel = mockk<Tunnel>(relaxed = true)
        every { tunnel.isConnected } returns true
        every { tunnel.resolver } returns resolver
        val adapter = newGoVpnAdapter(tunnel)

        adapter.setRDNSLocal()

        assertEquals("1:computed", storedStamp)
        verify(exactly = 1) { persistentState.numberOfLocalBlocklists = 2 }
        verify(exactly = 1) { healthyRdns.stamp = "1:computed" }
    }

    @Test
    fun `HomeScreenActivity tryRunStasisAutoDownload transitions atomically across all outcomes and exceptions`() = runBlocking {
        HomeScreenActivity.stasisAutoDownloadState.set(HomeScreenActivity.Companion.StasisAutoDownloadState.IDLE)

        // Concurrent caller rejected while IN_FLIGHT.
        val started = CountDownLatch(1)
        val release = CompletableDeferred<AppDownloadManager.AutoDownloadResult>()
        val firstJob = async(Dispatchers.IO) {
            HomeScreenActivity.tryRunStasisAutoDownload {
                started.countDown()
                release.await()
            }
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertEquals(
            HomeScreenActivity.Companion.StasisAutoDownloadState.IN_FLIGHT,
            HomeScreenActivity.stasisAutoDownloadState.get()
        )
        assertFalse(
            HomeScreenActivity.tryRunStasisAutoDownload {
                AppDownloadManager.AutoDownloadResult.STARTED
            }
        )

        // DEFERRED returns state to IDLE.
        release.complete(AppDownloadManager.AutoDownloadResult.DEFERRED)
        assertTrue(firstJob.await())
        assertEquals(
            HomeScreenActivity.Companion.StasisAutoDownloadState.IDLE,
            HomeScreenActivity.stasisAutoDownloadState.get()
        )

        // FAILURE returns state to IDLE.
        assertTrue(
            HomeScreenActivity.tryRunStasisAutoDownload {
                AppDownloadManager.AutoDownloadResult.FAILURE
            }
        )
        assertEquals(
            HomeScreenActivity.Companion.StasisAutoDownloadState.IDLE,
            HomeScreenActivity.stasisAutoDownloadState.get()
        )

        // Exception resets state back to IDLE and propagates.
        var caught = false
        try {
            HomeScreenActivity.tryRunStasisAutoDownload {
                throw IllegalStateException("boom")
            }
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertEquals(
            HomeScreenActivity.Companion.StasisAutoDownloadState.IDLE,
            HomeScreenActivity.stasisAutoDownloadState.get()
        )

        // STARTED, NOT_REQUIRED, and IN_PROGRESS all transition to DONE and block re-runs.
        for (terminal in listOf(
            AppDownloadManager.AutoDownloadResult.STARTED,
            AppDownloadManager.AutoDownloadResult.NOT_REQUIRED,
            AppDownloadManager.AutoDownloadResult.IN_PROGRESS
        )) {
            HomeScreenActivity.stasisAutoDownloadState.set(HomeScreenActivity.Companion.StasisAutoDownloadState.IDLE)
            assertTrue(HomeScreenActivity.tryRunStasisAutoDownload { terminal })
            assertEquals(
                HomeScreenActivity.Companion.StasisAutoDownloadState.DONE,
                HomeScreenActivity.stasisAutoDownloadState.get()
            )
            var called = false
            assertFalse(
                HomeScreenActivity.tryRunStasisAutoDownload {
                    called = true
                    AppDownloadManager.AutoDownloadResult.STARTED
                }
            )
            assertFalse(called)
        }
    }

    @Test
    fun `RethinkBlocklistFragment helpers select type-specific toast and preserve dirty selection on download success`() = runBlocking {
        assertEquals(
            R.string.local_blocklist_apply_unavailable,
            RethinkBlocklistFragment.applyUnavailableStringRes(isLocal = true)
        )
        assertEquals(
            R.string.remote_blocklist_apply_unavailable,
            RethinkBlocklistFragment.applyUnavailableStringRes(isLocal = false)
        )

        mockkObject(VpnController)
        mockkObject(RethinkBlocklistManager)
        every { persistentState.localBlocklistStamp } returns "1:initial"
        coEvery { VpnController.getRDNS(LOCAL) } returns null
        coEvery { RethinkBlocklistManager.getSelectedFileTagsLocal() } returns listOf(1, 2)

        val vm = RethinkBlocklistViewModel(persistentState, appConfig)
        vm.configure(LOCAL, "", "")
        awaitCondition { vm.selectedFileTags.value == setOf(1, 2) }
        assertTrue(RethinkBlocklistFragment.shouldReconfigureOnDownloadSuccess(vm))

        vm.updateSelectedFileTags(setOf(1, 2, 3))
        awaitCondition { vm.selectedFileTags.value == setOf(1, 2, 3) }
        assertFalse(RethinkBlocklistFragment.shouldReconfigureOnDownloadSuccess(vm))
    }

    @Test
    fun `HomeScreenActivity tryLaunchPostRestoreRecovery enforces single-flight guard and releases after completion`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val executions = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val first = HomeScreenActivity.tryLaunchPostRestoreRecovery(scope, Dispatchers.IO) {
            executions.incrementAndGet()
            started.countDown()
            release.await()
        }
        assertNotNull(first)
        assertTrue(started.await(2, TimeUnit.SECONDS))

        val duplicate = HomeScreenActivity.tryLaunchPostRestoreRecovery(scope, Dispatchers.IO) {
            executions.incrementAndGet()
        }
        assertNull(duplicate)
        assertEquals(1, executions.get())

        release.complete(Unit)
        first?.join()

        awaitCondition {
            val next = HomeScreenActivity.tryLaunchPostRestoreRecovery(scope, Dispatchers.IO) {
                executions.incrementAndGet()
            }
            if (next != null) {
                runBlocking { next.join() }
                true
            } else {
                false
            }
        }
        assertEquals(2, executions.get())
    }

    @Test
    fun `AppDownloadManager isolates LOCAL and REMOTE download states and preserves sibling error reason`() = runBlocking {
        mockkObject(Utilities)
        every { Utilities.isWebsiteFlavour() } returns true
        every { Utilities.isFdroidFlavour() } returns false
        every { Utilities.isPlayStoreFlavour() } returns false
        every { Utilities.isTvFlavour() } returns false

        var failureReason = "local fail"
        every { persistentState.lastDownloadFailureReason } answers { failureReason }
        every { persistentState.lastDownloadFailureReason = any() } answers {
            failureReason = firstArg()
        }
        every { persistentState.appVersion } returns 100
        every { persistentState.routeRethinkInRethink } returns false

        mockkObject(BlocklistDownloadHelper.Companion)
        val badResponse = BlocklistDownloadHelper.BlocklistUpdateServerResponse(
            version = 1,
            update = false,
            timestamp = Constants.INIT_TIME_MS
        )
        coEvery {
            BlocklistDownloadHelper.checkBlocklistUpdate(any(), 100, 0, false)
        } returns badResponse
        every { BlocklistDownloadHelper.getDownloadableTimestamp(badResponse) } returns Constants.INIT_TIME_MS

        val spiedContext = spyk(context)
        every { spiedContext.getString(R.string.download_err_internal) } returns "Internal error"

        val manager = AppDownloadManager(spiedContext, persistentState)
        assertEquals(
            AppDownloadManager.DownloadManagerStatus.FAILURE,
            manager.downloadLocalBlocklist(1700000000000L, isRedownload = false)
        )
        assertTrue(manager.getDownloadState(DownloadType.LOCAL).value is AppDownloadManager.DownloadState.Error)
        assertEquals(AppDownloadManager.DownloadState.Idle, manager.getDownloadState(DownloadType.REMOTE).value)

        // Resetting REMOTE must not clear LOCAL's Error state or the shared failure reason.
        assertFalse(manager.downloadRemoteBlocklist(1700000000000L, isRedownload = false))
        assertTrue(manager.getDownloadState(DownloadType.REMOTE).value is AppDownloadManager.DownloadState.Error)
        manager.resetDownloadState(DownloadType.REMOTE)
        assertEquals(AppDownloadManager.DownloadState.Idle, manager.getDownloadState(DownloadType.REMOTE).value)
        assertTrue(manager.getDownloadState(DownloadType.LOCAL).value is AppDownloadManager.DownloadState.Error)
        assertEquals("local fail", failureReason)

        // Resetting LOCAL once REMOTE is Idle clears both LOCAL state and the failure reason.
        manager.resetDownloadState(DownloadType.LOCAL)
        assertEquals(AppDownloadManager.DownloadState.Idle, manager.getDownloadState(DownloadType.LOCAL).value)
        assertEquals("", failureReason)
    }
}
