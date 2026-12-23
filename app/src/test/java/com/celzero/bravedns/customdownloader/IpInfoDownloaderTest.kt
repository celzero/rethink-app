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
package com.celzero.bravedns.customdownloader

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celzero.bravedns.database.IpInfo
import com.celzero.bravedns.database.IpInfoDAO
import com.celzero.bravedns.database.IpInfoRepository
import com.celzero.bravedns.service.PersistentState
import com.google.gson.JsonObject
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(manifest = Config.NONE)
class IpInfoDownloaderTest {

    private class FakeIpInfoDao : IpInfoDAO {
        private val store = ConcurrentHashMap<String, IpInfo>()
        @Volatile var onInsertReplace: ((IpInfo) -> Unit)? = null

        override fun update(ipInfo: IpInfo) {
            if (store.containsKey(ipInfo.ip)) {
                store[ipInfo.ip] = ipInfo
            }
        }

        override fun insert(ipInfo: IpInfo) {
            store.putIfAbsent(ipInfo.ip, ipInfo)
        }

        override fun insertReplace(ipInfo: IpInfo) {
            store[ipInfo.ip] = ipInfo
            onInsertReplace?.invoke(ipInfo)
        }

        override fun delete(ipInfo: IpInfo) {
            store.remove(ipInfo.ip)
        }

        override fun getIpInfo(ipStr: String): IpInfo? = store[ipStr]

        fun seed(ipInfo: IpInfo) {
            store[ipInfo.ip] = ipInfo
        }

        fun clear() {
            store.clear()
            onInsertReplace = null
        }

        fun count(): Int = store.size
    }

    companion object {
        private val fakeDao = FakeIpInfoDao()
        private val repository = IpInfoRepository(fakeDao)
        private val mockPersistentState: PersistentState = mockk(relaxed = true)
        @Volatile private var interceptorHandler: (Interceptor.Chain) -> Response = { chain ->
            jsonResponse(chain, 200, makeJson(ip = chain.request().url.pathSegments.last()))
        }
        private val testHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain -> interceptorHandler(chain) }
            .build()

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            stopKoin()
            startKoin {
                modules(
                    module {
                        single { mockPersistentState }
                        single { repository }
                    }
                )
            }
            mockkObject(RetrofitManager.Companion)
            every { RetrofitManager.okHttpClient(any()) } returns testHttpClient
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            unmockkObject(RetrofitManager.Companion)
            stopKoin()
        }

        private fun makeJson(
            ip: String? = "1.1.1.1",
            asName: String = "Cloudflare, Inc.",
            countryCode: String = "US"
        ): JsonObject = JsonObject().apply {
            if (ip != null) addProperty("ip", ip)
            addProperty("asn", "AS13335")
            addProperty("as_name", asName)
            addProperty("as_domain", "cloudflare.com")
            addProperty("country_code", countryCode)
            addProperty("country", "United States")
            addProperty("continent_code", "NA")
            addProperty("continent", "North America")
        }

        private fun jsonResponse(chain: Interceptor.Chain, code: Int, body: JsonObject): Response =
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code in 200..299) "OK" else "Error")
                .body(body.toString().toResponseBody("application/json".toMediaType()))
                .build()
    }

    @Before
    fun setUp() {
        fakeDao.clear()
        every { mockPersistentState.downloadIpInfo } returns true
        every { mockPersistentState.routeRethinkInRethink } returns false
        interceptorHandler = { chain ->
            jsonResponse(chain, 200, makeJson(ip = chain.request().url.pathSegments.last()))
        }
    }

    private fun makeIpInfo(
        ip: String,
        asName: String,
        countryCode: String,
        createdTs: Long
    ): IpInfo = IpInfo().apply {
        this.ip = ip
        this.asn = "AS13335"
        this.asName = asName
        this.asDomain = "example.com"
        this.countryCode = countryCode
        this.country = "Country"
        this.continentCode = "NA"
        this.continent = "North America"
        this.createdTs = createdTs
    }

    @Test
    fun `missing ip downloads and stores via insertReplace with createdTs`() = runBlocking {
        val apiCalls = AtomicInteger(0)
        interceptorHandler = { chain ->
            apiCalls.incrementAndGet()
            val ip = chain.request().url.pathSegments.last()
            jsonResponse(chain, 200, makeJson(ip = ip, asName = "Cloudflare", countryCode = "US"))
        }

        val beforeTs = System.currentTimeMillis()
        IpInfoDownloader.fetchIpInfoIfRequired("1.1.1.1")
        val afterTs = System.currentTimeMillis()

        assertEquals(1, apiCalls.get())
        val saved = fakeDao.getIpInfo("1.1.1.1")
        assertNotNull(saved)
        assertEquals("Cloudflare", saved?.asName)
        assertEquals("US", saved?.countryCode)
        assertTrue((saved?.createdTs ?: 0L) in beforeTs..afterTs)
    }

    @Test
    fun `fresh ip under 15 days skips download`() = runBlocking {
        val seedTs = System.currentTimeMillis() - (TimeUnit.DAYS.toMillis(15) - TimeUnit.MINUTES.toMillis(1))
        fakeDao.seed(makeIpInfo("1.1.1.1", "Cached ASN", "US", seedTs))

        val apiCalls = AtomicInteger(0)
        interceptorHandler = { chain ->
            apiCalls.incrementAndGet()
            jsonResponse(chain, 200, makeJson(asName = "New ASN"))
        }

        IpInfoDownloader.fetchIpInfoIfRequired("1.1.1.1")

        assertEquals(0, apiCalls.get())
        assertEquals("Cached ASN", fakeDao.getIpInfo("1.1.1.1")?.asName)
        assertEquals(seedTs, fakeDao.getIpInfo("1.1.1.1")?.createdTs)
    }

    @Test
    fun `stale ip at or past 15 days redownloads and replaces existing row`() = runBlocking {
        val now = System.currentTimeMillis()
        fakeDao.seed(makeIpInfo("8.8.8.8", "Old Google", "DE", now - TimeUnit.DAYS.toMillis(15)))
        fakeDao.seed(makeIpInfo("9.9.9.9", "Old Quad9", "CH", now - TimeUnit.DAYS.toMillis(16)))

        val apiCalls = AtomicInteger(0)
        interceptorHandler = { chain ->
            apiCalls.incrementAndGet()
            val ip = chain.request().url.pathSegments.last()
            val name = if (ip == "8.8.8.8") "Google LLC" else "Quad9"
            jsonResponse(chain, 200, makeJson(ip = ip, asName = name, countryCode = "US"))
        }

        IpInfoDownloader.fetchIpInfoIfRequired("8.8.8.8")
        IpInfoDownloader.fetchIpInfoIfRequired("9.9.9.9")

        assertEquals(2, apiCalls.get())
        val updatedExact = fakeDao.getIpInfo("8.8.8.8")
        assertEquals("Google LLC", updatedExact?.asName)
        assertEquals("US", updatedExact?.countryCode)
        assertTrue((updatedExact?.createdTs ?: 0L) >= now)

        val updatedPast = fakeDao.getIpInfo("9.9.9.9")
        assertEquals("Quad9", updatedPast?.asName)
        assertEquals("US", updatedPast?.countryCode)
        assertTrue((updatedPast?.createdTs ?: 0L) >= now)
    }

    @Test
    fun `legacy zero and negative createdTs are treated as stale and refreshed`() = runBlocking {
        fakeDao.seed(makeIpInfo("1.1.1.1", "Legacy Zero", "US", 0L))
        fakeDao.seed(makeIpInfo("8.8.4.4", "Legacy Negative", "US", -500L))

        val apiCalls = AtomicInteger(0)
        interceptorHandler = { chain ->
            apiCalls.incrementAndGet()
            val ip = chain.request().url.pathSegments.last()
            jsonResponse(chain, 200, makeJson(ip = ip, asName = "Refreshed"))
        }

        val beforeTs = System.currentTimeMillis()
        IpInfoDownloader.fetchIpInfoIfRequired("1.1.1.1")
        IpInfoDownloader.fetchIpInfoIfRequired("8.8.4.4")

        assertEquals(2, apiCalls.get())
        assertEquals("Refreshed", fakeDao.getIpInfo("1.1.1.1")?.asName)
        assertTrue((fakeDao.getIpInfo("1.1.1.1")?.createdTs ?: 0L) >= beforeTs)
        assertEquals("Refreshed", fakeDao.getIpInfo("8.8.4.4")?.asName)
        assertTrue((fakeDao.getIpInfo("8.8.4.4")?.createdTs ?: 0L) >= beforeTs)
    }

    @Test
    fun `backward clock skew is treated as not stale`() = runBlocking {
        val futureCreatedTs = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(2)
        fakeDao.seed(makeIpInfo("1.1.1.1", "Future Skew", "US", futureCreatedTs))

        val apiCalls = AtomicInteger(0)
        interceptorHandler = { chain ->
            apiCalls.incrementAndGet()
            jsonResponse(chain, 200, makeJson(asName = "Should Not Replace"))
        }

        IpInfoDownloader.fetchIpInfoIfRequired("1.1.1.1")

        assertEquals(0, apiCalls.get())
        assertEquals("Future Skew", fakeDao.getIpInfo("1.1.1.1")?.asName)
        assertEquals(futureCreatedTs, fakeDao.getIpInfo("1.1.1.1")?.createdTs)
    }

    @Test
    fun `failed stale refresh preserves existing stale row in db`() = runBlocking {
        val oldTs = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(20)
        fakeDao.seed(makeIpInfo("1.1.1.1", "Old ISP", "GB", oldTs))
        fakeDao.seed(makeIpInfo("8.8.8.8", "Old DNS", "DE", oldTs))

        val apiCalls = AtomicInteger(0)
        interceptorHandler = { chain ->
            apiCalls.incrementAndGet()
            val ip = chain.request().url.pathSegments.last()
            if (ip == "1.1.1.1") {
                jsonResponse(chain, 500, JsonObject().apply { addProperty("error", "server") })
            } else {
                throw IOException("network down")
            }
        }

        IpInfoDownloader.fetchIpInfoIfRequired("1.1.1.1")
        IpInfoDownloader.fetchIpInfoIfRequired("8.8.8.8")

        assertEquals(2, apiCalls.get())
        assertEquals("Old ISP", fakeDao.getIpInfo("1.1.1.1")?.asName)
        assertEquals(oldTs, fakeDao.getIpInfo("1.1.1.1")?.createdTs)
        assertEquals("Old DNS", fakeDao.getIpInfo("8.8.8.8")?.asName)
        assertEquals(oldTs, fakeDao.getIpInfo("8.8.8.8")?.createdTs)
    }

    @Test
    fun `getIpInfo with stale row returns stale row immediately and refreshes in background`() = runBlocking {
        val oldTs = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(16)
        fakeDao.seed(makeIpInfo("1.1.1.1", "Stale Co", "DE", oldTs))

        val apiStarted = CountDownLatch(1)
        val allowApiFinish = CountDownLatch(1)
        val dbUpdated = CountDownLatch(1)
        fakeDao.onInsertReplace = { if (it.ip == "1.1.1.1") dbUpdated.countDown() }

        interceptorHandler = { chain ->
            apiStarted.countDown()
            assertTrue(allowApiFinish.await(5, TimeUnit.SECONDS))
            jsonResponse(chain, 200, makeJson(ip = "1.1.1.1", asName = "Fresh Co", countryCode = "NL"))
        }

        val returned = IpInfoDownloader.getIpInfo("1.1.1.1")

        // Returned immediately before background refresh finished
        assertNotNull(returned)
        assertEquals("Stale Co", returned?.asName)
        assertEquals("DE", returned?.countryCode)
        assertTrue(apiStarted.await(5, TimeUnit.SECONDS))
        assertEquals("Stale Co", fakeDao.getIpInfo("1.1.1.1")?.asName)

        // Unblock background refresh and verify replacement
        allowApiFinish.countDown()
        assertTrue(dbUpdated.await(5, TimeUnit.SECONDS))

        val updated = fakeDao.getIpInfo("1.1.1.1")
        assertEquals("Fresh Co", updated?.asName)
        assertEquals("NL", updated?.countryCode)
        assertTrue((updated?.createdTs ?: 0L) > oldTs)
    }

    @Test
    fun `getIpInfo with fresh row returns immediately without triggering http request`() = runBlocking {
        val seedTs = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(10)
        fakeDao.seed(makeIpInfo("1.1.1.1", "Fresh Cached", "US", seedTs))

        val apiCalls = AtomicInteger(0)
        interceptorHandler = { chain ->
            apiCalls.incrementAndGet()
            jsonResponse(chain, 200, makeJson())
        }

        val returned = IpInfoDownloader.getIpInfo("1.1.1.1")

        assertNotNull(returned)
        assertEquals("Fresh Cached", returned?.asName)
        assertEquals(0, apiCalls.get())
    }

    @Test
    fun `getIpInfo with missing row downloads and returns null`() = runBlocking {
        val apiCalls = AtomicInteger(0)
        interceptorHandler = { chain ->
            apiCalls.incrementAndGet()
            jsonResponse(chain, 200, makeJson(ip = "1.1.1.1", asName = "Downloaded", countryCode = "SG"))
        }

        val returned = IpInfoDownloader.getIpInfo("1.1.1.1")

        assertNull(returned)
        assertEquals(1, apiCalls.get())
        val stored = fakeDao.getIpInfo("1.1.1.1")
        assertNotNull(stored)
        assertEquals("Downloaded", stored?.asName)
        assertEquals("SG", stored?.countryCode)
    }

    @Test
    fun `parseIpInfoFromJson normalizes primary key to queried ip on insert and replace`() = runBlocking {
        val queriedIpv6 = "2606:4700:4700::1111"
        val expandedIpv6 = "2606:4700:4700:0:0:0:0:1111"
        var version = 1
        interceptorHandler = { chain ->
            val jsonIp = if (version == 1) expandedIpv6 else null
            jsonResponse(chain, 200, makeJson(ip = jsonIp, asName = "Cloudflare v$version"))
        }

        // Initial download with expanded IPv6 in JSON body
        IpInfoDownloader.fetchIpInfoIfRequired(queriedIpv6)
        assertEquals(1, fakeDao.count())
        assertEquals("Cloudflare v1", fakeDao.getIpInfo(queriedIpv6)?.asName)
        assertNull(fakeDao.getIpInfo(expandedIpv6))

        // Age existing row past 15 days and omit "ip" in server JSON -> replaces queriedIpv6 row
        fakeDao.seed(
            makeIpInfo(
                queriedIpv6,
                "Cloudflare v1",
                "US",
                System.currentTimeMillis() - TimeUnit.DAYS.toMillis(16)
            )
        )
        version = 2
        IpInfoDownloader.fetchIpInfoIfRequired(queriedIpv6)
        assertEquals(1, fakeDao.count())
        assertEquals("Cloudflare v2", fakeDao.getIpInfo(queriedIpv6)?.asName)
    }
}
