package com.celzero.bravedns.database

import androidx.lifecycle.MutableLiveData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class ProxyEndpointRepositoryTest {

    private lateinit var repository: ProxyEndpointRepository
    private val proxyEndpointDAO: ProxyEndpointDAO = mockk(relaxed = true)

    @Before
    fun setup() {
        repository = ProxyEndpointRepository(proxyEndpointDAO)
    }

    @Test
    fun `test insert calls DAO`() = runBlocking {
        val proxy = sampleProxy(id = 0)
        repository.insert(proxy)
        coVerify { proxyEndpointDAO.insert(proxy) }
    }

    @Test
    fun `test removeConnectionStatus calls DAO`() = runBlocking {
        repository.removeConnectionStatus()
        coVerify { proxyEndpointDAO.removeConnectionStatus() }
    }

    @Test
    fun `test insertAndReturnId delegates to DAO`() = runBlocking {
        val proxy = sampleProxy(id = 0)
        coEvery { proxyEndpointDAO.insertAndReturnId(proxy) } returns 42L

        val id = repository.insertAndReturnId(proxy)

        assertEquals(42L, id)
        coVerify { proxyEndpointDAO.insertAndReturnId(proxy) }
    }

    @Test
    fun `test deleteById and getById delegate to DAO`() = runBlocking {
        val proxy = sampleProxy(id = 7)
        coEvery { proxyEndpointDAO.getById(7) } returns proxy

        assertEquals(proxy, repository.getById(7))
        repository.deleteById(7)

        coVerify { proxyEndpointDAO.getById(7) }
        coVerify { proxyEndpointDAO.deleteById(7) }
    }

    @Test
    fun `test mode-scoped queries and selection delegate to DAO`() = runBlocking {
        val liveData = MutableLiveData<List<ProxyEndpoint>>(emptyList())
        val items = listOf(sampleProxy(id = 1), sampleProxy(id = 2))
        every { proxyEndpointDAO.getEndpointsByModeLiveData(0) } returns liveData
        coEvery { proxyEndpointDAO.getEndpointsByMode(0) } returns items

        assertSame(liveData, repository.getEndpointsByModeLiveData(0))
        assertEquals(items, repository.getEndpointsByMode(0))

        repository.selectEndpoint(2, 0)
        repository.clearSelectionForMode(0)

        coVerify { proxyEndpointDAO.selectEndpoint(2, 0) }
        coVerify { proxyEndpointDAO.clearSelectionForMode(0) }
    }

    private fun sampleProxy(id: Int) =
        ProxyEndpoint(
            id = id,
            proxyName = "test",
            proxyMode = 0,
            proxyType = "NONE",
            proxyAppName = null,
            proxyIP = "1.2.3.4",
            proxyPort = 8080,
            userName = null,
            password = null,
            isSelected = true,
            isCustom = true,
            isUDP = false,
            modifiedDataTime = 0L,
            latency = 0
        )
}
