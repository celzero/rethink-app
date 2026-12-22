package com.celzero.bravedns.viewmodel

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.celzero.bravedns.database.ConnectionTrackerDAO
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionTrackerViewModelTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val testDispatcher = UnconfinedTestDispatcher()
    private val connectionTrackerDAO: ConnectionTrackerDAO = mockk(relaxed = true)
    private lateinit var viewModelStore: ViewModelStore
    private lateinit var viewModel: ConnectionTrackerViewModel

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        viewModelStore = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ConnectionTrackerViewModel(connectionTrackerDAO) as T
        }
        viewModel = ViewModelProvider(viewModelStore, factory)[ConnectionTrackerViewModel::class.java]
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun `test setFilter updates filterString`() {
        viewModel.setFilter("test", emptySet(), ConnectionTrackerViewModel.TopLevelFilter.ALL)
        viewModel.connectionTrackerList.observeForever {}

        verify(timeout = 5000) { connectionTrackerDAO.getConnectionTrackerByName("%test%") }
    }

    @Test
    fun `setProxyFilter HTTP queries exact proxy ID without matching domains or ORBOT_HTTP`() {
        viewModel.connectionTrackerList.observeForever {}
        viewModel.connectionTrackerListMerged.observeForever {}

        viewModel.setProxyFilter("HTTP")

        verify(timeout = 5000) { connectionTrackerDAO.getConnectionsByProxyId("HTTP", "%,HTTP,%") }
        verify(timeout = 5000) { connectionTrackerDAO.getMergedConnectionsByProxyId("HTTP", "%,HTTP,%") }
    }

    @Test
    fun `setProxyFilter S5 queries exact proxy ID and setFilter clears proxy-ID mode`() {
        viewModel.connectionTrackerList.observeForever {}
        viewModel.connectionTrackerListMerged.observeForever {}

        viewModel.setProxyFilter("S5")

        verify(timeout = 5000) { connectionTrackerDAO.getConnectionsByProxyId("S5", "%,S5,%") }
        verify(timeout = 5000) { connectionTrackerDAO.getMergedConnectionsByProxyId("S5", "%,S5,%") }

        viewModel.setFilter("example", emptySet(), ConnectionTrackerViewModel.TopLevelFilter.ALL)

        verify(timeout = 5000) { connectionTrackerDAO.getConnectionTrackerByName("%example%") }
        verify(timeout = 5000) { connectionTrackerDAO.getMergedConnectionTrackerByName("%example%") }
    }
}
