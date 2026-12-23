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
package com.celzero.bravedns.iab

import android.os.Build
import com.celzero.bravedns.customdownloader.RetrofitManager
import com.celzero.bravedns.service.PersistentState
import com.celzero.bravedns.util.Utilities
import com.google.gson.JsonParser
import okio.Buffer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Identity tests for the device re-registration 401 loop:
 * - R1: when the purchase cid (recvCid) differs from the stored cid, the stored pair is
 *   discarded and a fresh DID is minted under recvCid (single /d/reg, blank did header).
 * - R2: when the mint fails, reconcileDidForCid returns a failed result with a blank did
 *   (never the stale stored DID bound to the old cid) and the store is untouched.
 * - R3: reconcileDidForCid mints under the new cid and persists the new pair.
 * - R4: refreshIdentity never sends the stale stored DID when the cid was freshly
 *   minted (blank did header on the first /d/reg).
 *
 * HTTP is faked by mocking [RetrofitManager.okHttpClient] to return a client whose
 * interceptor records request headers and answers with a canned script.
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BillingBackendClientTest : KoinTest {

    private data class CapturedRequest(
        val path: String,
        val cidHeader: String?,
        val didHeader: String?,
        val testParameterPresent: Boolean,
        val bodyJson: String? = null,
        val clientKindParam: String? = null,
        val deviceKindParam: String? = null
    )

    private val capturedRequests = mutableListOf<CapturedRequest>()

    /** Script: invoked for every request; returns the canned okhttp Response. */
    private var script: (Request) -> Response = { _ ->
        error("no script configured")
    }

    private val mockPersistentState: PersistentState = mockk(relaxed = true)
    private val mockIdentityStore: SecureIdentityStore = mockk(relaxed = true)

    /** In-memory backing for the mocked SecureIdentityStore. */
    private var storedCid: String? = null
    private var storedDid: String? = null
    private var testStoredCid: String? = null
    private var testStoredDid: String? = null
    private var testMode = false
    private var identitySaveSucceeds = true

    private lateinit var client: BillingBackendClient

    @Before
    fun setUp() {
        try { stopKoin() } catch (_: Exception) {}

        capturedRequests.clear()
        storedCid = null
        storedDid = null
        testStoredCid = null
        testStoredDid = null
        testMode = false
        identitySaveSucceeds = true

        every { mockPersistentState.appTestMode } answers { testMode }
        every { mockPersistentState.routeRethinkInRethink } returns false
        every { mockPersistentState.appVersion } returns 69

        coEvery { mockIdentityStore.get(any()) } coAnswers {
            when (firstArg<SecureIdentityStore.Env>()) {
                SecureIdentityStore.Env.PROD -> Pair(storedCid, storedDid)
                SecureIdentityStore.Env.TEST -> Pair(testStoredCid, testStoredDid)
            }
        }
        coEvery { mockIdentityStore.save(any(), any(), any()) } coAnswers {
            if (!identitySaveSucceeds) return@coAnswers false
            val env: SecureIdentityStore.Env = firstArg()
            val cid: String = secondArg()
            val did: String = thirdArg()
            if (cid.isNotBlank() && did.isNotBlank()) {
                if (env == SecureIdentityStore.Env.TEST) {
                    testStoredCid = cid
                    testStoredDid = did
                } else {
                    storedCid = cid
                    storedDid = did
                }
                true
            } else {
                false
            }
        }
        every { mockIdentityStore.hasLegacyIdentity() } returns false

        val recordingClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val request = chain.request()
                val bodyJson = request.body?.let { body ->
                    val buffer = Buffer()
                    body.writeTo(buffer)
                    buffer.readUtf8()
                }
                capturedRequests.add(
                    CapturedRequest(
                        path = request.url.encodedPath,
                        cidHeader = request.header("x-rethink-app-cid"),
                        didHeader = request.header("x-rethink-app-did"),
                        testParameterPresent = request.url.queryParameterNames.contains("test"),
                        bodyJson = bodyJson,
                        clientKindParam = request.url.queryParameter("clientkind"),
                        deviceKindParam = request.url.queryParameter("devicekind")
                    )
                )
                script(request)
            })
            .build()

        mockkObject(RetrofitManager)
        every { RetrofitManager.okHttpClient(any()) } returns recordingClient

        startKoin {
            modules(module {
                single { mockPersistentState }
                single { mockIdentityStore }
            })
        }

        client = BillingBackendClient(mockIdentityStore)
    }

    @After
    fun tearDown() {
        stopKoin()
        unmockkAll()
    }

    private fun okResponse(request: Request, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun unauthorizedResponse(request: Request): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .body("""{"error":"did verification failed"}""".toResponseBody("application/json".toMediaType()))
            .build()

    /**
     * Builds an [OkHttpClient] spy whose [OkHttpClient.newBuilder] preserves interceptors added by
     * [BillingBackendClient] (fallback and session interceptors) and appends [onRequest] as the
     * terminal transport interceptor so session/token headers are observable without network I/O.
     */
    private fun fakeTransportClient(onRequest: (Request) -> Response): OkHttpClient {
        val baseClient = spyk(OkHttpClient())
        every { baseClient.newBuilder() } answers {
            val interceptors = mutableListOf<Interceptor>()
            val builder = spyk(OkHttpClient.Builder())
            every { builder.addInterceptor(any<Interceptor>()) } answers {
                interceptors.add(firstArg())
                builder
            }
            every { builder.build() } answers {
                OkHttpClient.Builder().apply {
                    interceptors.forEach { addInterceptor(it) }
                    addInterceptor(Interceptor { chain -> onRequest(chain.request()) })
                }.build()
            }
            builder
        }
        return baseClient
    }

    /**
     * R1: recvCid differs from stored cid; the stored did is never sent, a single
     * blank-did /d/reg mints the new did, and the store is replaced.
     */
    @Test
    fun `R1 reconcileDidForCid refuses to rebind the stored identity to a foreign cid`() = runTest {
        storedCid = "cid-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        storedDid = "did-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        val recvCid = "cid-new-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val result = client.reconcileDidForCid(recvCid)

        check(!result.isSuccess && result.deviceId.isEmpty()) {
            "expected a refused rebind (blank did), got errorCode=${result.errorCode}"
        }
        check(result.errorCode == BillingBackendClient.DID_REBIND_REFUSED) {
            "refusal must carry DID_REBIND_REFUSED, got errorCode=${result.errorCode}"
        }
        check(storedCid == "cid-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa") { "store cid must be untouched" }
        check(storedDid == "did-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa") { "store did must be untouched" }
        check(capturedRequests.isEmpty()) { "no network call may be made for a refused rebind: ${capturedRequests.map { it.path }}" }
    }

    /**
     * R2: a failed mint for the STORED cid (did missing) must not leak a stale did;
     * the result carries a blank did and the store is untouched.
     */
    @Test
    fun `R2 reconcileDidForCid mint 401 returns blank not stale did`() = runTest {
        storedCid = "cid-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        storedDid = null

        script = { request -> unauthorizedResponse(request) }

        val result = client.reconcileDidForCid("cid-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

        check(!result.isSuccess && result.deviceId.isEmpty()) {
            "expected blank did on mint failure, got len=${result.deviceId.length} (stale did leak)"
        }
        check(result.errorCode == 401) { "expected 401 errorCode, got ${result.errorCode}" }
        check(storedCid == "cid-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa") { "store must be untouched" }
        check(storedDid == null) { "store must be untouched" }
        check(capturedRequests.size == 1) { "mint must be attempted once, got ${capturedRequests.size}" }
    }

    @Test
    fun `DID mint is not returned when secure identity persistence fails`() = runTest {
        identitySaveSucceeds = false
        script = { request ->
            when (request.url.encodedPath) {
                "/d/acc" -> okResponse(request, """{"cid":"cid-created-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"}""")
                "/d/reg" -> okResponse(request, """{"did":"did-ephemeral-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"}""")
                else -> error("unexpected request ${request.url.encodedPath}")
            }
        }

        val result = client.resolveIdentity()

        check(result == RefreshIdentityResult.Failure) {
            "an unpersisted DID must not be reported as a usable identity: $result"
        }
        check(storedDid == null) { "failed persistence must not populate the local DID" }
        check(capturedRequests.map { it.path } == listOf("/d/acc", "/d/reg")) {
            "expected one CID and one DID request, got ${capturedRequests.map { it.path }}"
        }
    }

    /** R3: reconcileDidForCid under a mismatched cid is refused in BOTH environments. */
    @Test
    fun `R3 reconcileDidForCid mismatch is refused without touching either store`() = runTest {
        testMode = true
        storedCid = "cid-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        storedDid = "did-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        testStoredCid = "cid-test-old-rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr"
        testStoredDid = "did-test-old-ssssssssssssssssssssssssssssssssssss"

        val targetCid = "cid-new-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val result = client.reconcileDidForCid(targetCid)

        check(!result.isSuccess && result.errorCode == BillingBackendClient.DID_REBIND_REFUSED) {
            "expected refusal, got errorCode=${result.errorCode}"
        }
        check(storedCid == "cid-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" &&
            storedDid == "did-old-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa") { "production store must be untouched" }
        check(testStoredCid == "cid-test-old-rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr" &&
            testStoredDid == "did-test-old-ssssssssssssssssssssssssssssssssssss") { "test store must be untouched" }
        check(capturedRequests.isEmpty()) { "no network call may be made for a refused rebind" }
    }

    /**
     * R4: refreshIdentity with a blank stored cid must NOT send the stale stored
     * did on the first /d/reg (blank did header = legitimate first mint).
     */
    @Test
    fun `R4 refreshIdentity with blank cid does not send stale did on first reg`() = runTest {
        storedCid = null
        storedDid = "did-orphan-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        script = { request ->
            when (request.url.encodedPath) {
                "/d/acc" -> okResponse(request, """{"cid":"cid-fresh-cccccccccccccccccccccccccccccccccccc"}""")
                "/d/reg" -> okResponse(request, """{"did":"did-fresh-dddddddddddddddddddddddddddddddddddd"}""")
                else     -> unauthorizedResponse(request)
            }
        }

        val result = client.refreshIdentity()

        check(result is RefreshIdentityResult.Success) { "expected success, got $result" }
        val regRequests = capturedRequests.filter { it.path == "/d/reg" }
        check(regRequests.isNotEmpty()) { "/d/reg must have been called" }
        check(regRequests.none { it.didHeader != null }) {
            "first /d/reg under a fresh cid must omit the did header (sent: ${regRequests.map { it.didHeader }})"
        }
    }

    /**
     * B1: with an empty store and a preferredCid (the purchase's authoritative cid),
     * the purchase-cid adoption path must mint the DID under that cid on /d/reg
     * (blank did header, no new account from /d/acc) and persist the pair.
     */
    @Test
    fun `B1 reconcileDidForCid adopts preferredCid and mints did under it`() = runTest {
        storedCid = null
        storedDid = null

        val preferredCid = "cid-purchase-eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"

        script = { request ->
            when (request.url.encodedPath) {
                "/d/reg" -> okResponse(request, """{"did":"did-adopted-ffffffffffffffffffffffffffffffffff"}""")
                else     -> unauthorizedResponse(request)
            }
        }

        val result = client.reconcileDidForCid(preferredCid)

        check(result.isSuccess && result.deviceId == "did-adopted-ffffffffffffffffffffffffffffffffff") {
            "expected adoption to mint a did under the preferred cid, got $result"
        }
        check(capturedRequests.none { it.path == "/d/acc" }) {
            "cid adoption must not create a new account: ${capturedRequests.map { it.path }}"
        }
        val regRequests = capturedRequests.filter { it.path == "/d/reg" }
        check(regRequests.isNotEmpty()) { "/d/reg must have been called" }
        check(regRequests.all { it.cidHeader == preferredCid }) {
            "/d/reg must carry the preferred cid header (sent: ${regRequests.map { it.cidHeader }})"
        }
        check(regRequests.none { it.didHeader != null }) {
            "first /d/reg under the adopted cid must omit the did header"
        }
        check(storedCid == preferredCid && storedDid == result.deviceId) {
            "adopted pair must be persisted (stored=($storedCid, ${storedDid?.take(8)}))"
        }
    }

    @Test
    fun `B1 reconcileDidForCid does not adopt a rejected preferred cid in test mode`() = runTest {
        testMode = true
        storedCid = null
        storedDid = null
        val preferredCid = "cid-purchase-llllllllllllllllllllllllllllllllllll"

        script = { request -> unauthorizedResponse(request) }

        val result = client.reconcileDidForCid(preferredCid)

        check(!result.isSuccess && result.deviceId.isEmpty()) { "expected rejection, got $result" }
        check(capturedRequests.map { it.path } == listOf("/d/reg")) {
            "only the adoption attempt may reach the server: ${capturedRequests.map { it.path }}"
        }
        check(capturedRequests.single().cidHeader == preferredCid) {
            "rejection must be reported against the preferred cid (sent: ${capturedRequests.single().cidHeader})"
        }
        check(storedCid == null && storedDid == null && testStoredCid == null && testStoredDid == null) {
            "unconfirmed identity must not be stored in either environment"
        }
    }

    @Test
    fun `B1 refreshIdentity ignores production purchase cid in test mode`() = runTest {
        testMode = true
        storedCid = "cid-prod-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        storedDid = "did-prod-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val testCid = "cid-test-cccccccccccccccccccccccccccccccccccc"
        val testDid = "did-test-dddddddddddddddddddddddddddddddddddd"

        script = { request ->
            when (request.url.encodedPath) {
                "/d/acc" -> {
                    check(request.header("x-rethink-app-cid") == null) {
                        "test backend must not receive the production CID"
                    }
                    okResponse(request, """{"cid":"$testCid"}""")
                }
                "/d/reg" -> {
                    check(request.header("x-rethink-app-cid") == testCid) {
                        "DID must be registered under the test CID"
                    }
                    okResponse(request, """{"did":"$testDid"}""")
                }
                else -> unauthorizedResponse(request)
            }
        }

        val result = client.refreshIdentity()

        check(result == RefreshIdentityResult.Success(testCid, testDid)) {
            "expected a test-environment identity, got $result"
        }
        check(storedCid == "cid-prod-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa") {
            "test identity resolution must not overwrite production CID"
        }
        check(storedDid == "did-prod-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb") {
            "test identity resolution must not overwrite production DID"
        }
        check(testStoredCid == testCid && testStoredDid == testDid) {
            "test identity must be saved separately"
        }
    }

    @Test
    fun `identity methods resolve a cid from its stored environment`() = runTest {
        testMode = true
        storedCid = "cid-prod-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        storedDid = "did-prod-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

        val deviceId = client.getDeviceIdForCid(storedCid!!)
        val didResult = client.reconcileDidForCid(storedCid!!)

        check(deviceId == "did-prod-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb") {
            "production CID must use its production DID"
        }
        check(didResult.isSuccess && didResult.deviceId == deviceId) {
            "reconciliation must read the DID from the matching environment"
        }
        check(capturedRequests.isEmpty()) { "cross-environment CIDs must not be sent to /d/reg" }
        check(testStoredCid == null && testStoredDid == null) {
            "refusing a production CID must not write the test identity store"
        }
    }

    @Test
    fun `server calls use the backend that issued the cid`() = runTest {
        // A stored pair is only valid on the backend that issued it; the other backend
        // rejects the cid as unknown. Routing follows the issuing store's environment,
        // falling back to the app's active environment for unknown cids.
        testMode = false
        testStoredCid = "cid-test-cccccccccccccccccccccccccccccccccccc"
        testStoredDid = "did-test-dddddddddddddddddddddddddddddddddddd"
        script = { request -> okResponse(request, """{}""") }

        check(client.registerDevice(testStoredCid!!, testStoredDid!!).isSuccess) {
            "a test-store cid must go through the test backend even with testMode off"
        }

        testMode = true
        storedCid = "cid-prod-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        storedDid = "did-prod-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        check(client.registerDevice(storedCid!!, storedDid!!).isSuccess) {
            "a prod-store cid must go through the production backend even with testMode on"
        }

        val unknownCid = "cid-unknown-zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"
        check(client.registerDevice(unknownCid, "did-unknown-yyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyy").isSuccess) {
            "an unknown cid falls back to the active environment's backend"
        }

        check(capturedRequests.map { it.testParameterPresent } == listOf(true, false, true)) {
            "backend routing must follow the issuing environment, then appTestMode: " +
                capturedRequests.map { it.testParameterPresent }
        }
    }

    /** An initial blank-DID mint is attempted once without a re-bind retry. */
    @Test
    fun `A1 refreshIdentity does not retry a rejected initial did mint`() = runTest {
        storedCid = "cid-stored-jjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjj"
        storedDid = null

        script = { request ->
            when (request.url.encodedPath) {
                "/d/reg" -> unauthorizedResponse(request)
                else     -> okResponse(request, """{"cid":"$storedCid"}""")
            }
        }

        val first = client.refreshIdentity()
        check(first is RefreshIdentityResult.Unauthorized) { "expected Unauthorized, got $first" }
        check(first.accountId == storedCid) {
            "the rejected cid must ride along so 401 handling can run recovery"
        }
        check(storedCid == "cid-stored-jjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjjj" && storedDid == null) {
            "store must be untouched on failure"
        }
        val firstPassRegs = capturedRequests.filter { it.path == "/d/reg" }
        check(firstPassRegs.size == 1) {
            "initial DID mint must be attempted once, got ${firstPassRegs.size}"
        }
        check(firstPassRegs.all { it.didHeader == null }) { "mint attempts must omit the did header" }

        capturedRequests.clear()
        val second = client.refreshIdentity()
        check(second is RefreshIdentityResult.Unauthorized) { "expected Unauthorized, got $second" }
        val secondPassRegs = capturedRequests.filter { it.path == "/d/reg" }
        check(secondPassRegs.size == 1) {
            "a repeated initial mint must still make only one /d/reg call"
        }
    }

    /** A refused rebind in one environment must not touch the other environment's identity. */
    @Test
    fun `rebind refusal in test mode leaves production identity untouched`() = runTest {
        testMode = true
        storedCid = "cid-prod-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        storedDid = "did-prod-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        testStoredCid = "cid-test-old-rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr"
        testStoredDid = "did-test-old-ssssssssssssssssssssssssssssssssssss"

        val newCid = "cid-test-new-tttttttttttttttttttttttttttttttttttt"
        val mintResult = client.reconcileDidForCid(newCid)
        check(!mintResult.isSuccess && mintResult.errorCode == BillingBackendClient.DID_REBIND_REFUSED) {
            "expected refusal, got errorCode=${mintResult.errorCode}"
        }
        check(testStoredCid == "cid-test-old-rrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrr" &&
            testStoredDid == "did-test-old-ssssssssssssssssssssssssssssssssssss") { "test store must be untouched" }
        check(storedCid == "cid-prod-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" &&
            storedDid == "did-prod-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb") { "production store must be untouched" }
        check(capturedRequests.isEmpty()) { "no network call may be made for a refused rebind" }
    }

    /** RC1: a server-rejected stored pair is re-minted under the same cid, exactly once. */
    @Test
    fun `RC1 recoverIdentityAfterAuthFailure re-mints the stored did`() = runTest {
        storedCid = "cid-stored-kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk"
        storedDid = "did-stale-llllllllllllllllllllllllllllllllllllllll"

        script = { request ->
            when (request.url.encodedPath) {
                "/d/reg" -> okResponse(request, """{"did":"did-fresh-mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm"}""")
                else     -> unauthorizedResponse(request)
            }
        }

        val recovered = client.recoverIdentityAfterAuthFailure(storedCid!!)

        check(recovered == IdentityRecoveryOutcome.RECOVERED) { "expected recovery to mint a fresh did, got $recovered" }
        val regs = capturedRequests.filter { it.path == "/d/reg" }
        check(regs.size == 1) { "exactly one /d/reg mint, got ${regs.size}" }
        check(regs.single().cidHeader == storedCid) { "mint must carry the stored cid" }
        check(regs.single().didHeader == null) { "mint must omit the stale did header" }
        check(storedDid == "did-fresh-mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm") { "fresh pair must be persisted" }
    }

    /** RC2: a failing foreign cid never wipes or re-mints the stored identity. */
    @Test
    fun `RC2 recoverIdentityAfterAuthFailure keeps the store for a foreign cid`() = runTest {
        storedCid = "cid-stored-kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk"
        storedDid = "did-stored-llllllllllllllllllllllllllllllllllllllll"
        script = { request -> okResponse(request, """{"did":"did-never-pppppppppppppppppppppppppppppppp"}""") }

        val recovered = client.recoverIdentityAfterAuthFailure("cid-foreign-zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz")

        check(recovered == IdentityRecoveryOutcome.SKIPPED) { "a foreign cid must not trigger recovery, got $recovered" }
        check(capturedRequests.isEmpty()) { "no network call may be made for a foreign cid" }
        check(storedDid == "did-stored-llllllllllllllllllllllllllllllllllllllll") { "store must be untouched" }
    }

    /** RC3: the backoff window collapses the 401 burst; a later retry always recovers. */
    @Test
    fun `RC3 recoverIdentityAfterAuthFailure respects the backoff window`() = runTest {
        storedCid = "cid-stored-kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk"
        storedDid = "did-stale-llllllllllllllllllllllllllllllllllllllll"
        script = { request ->
            when (request.url.encodedPath) {
                "/d/reg" -> okResponse(request, """{"did":"did-fresh-mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm"}""")
                else     -> unauthorizedResponse(request)
            }
        }

        // Inside the window: the burst of 401s from one failure is collapsed.
        every { mockPersistentState.identityRecoveryAttemptTs } returns System.currentTimeMillis()
        val suppressed = client.recoverIdentityAfterAuthFailure(storedCid!!)
        check(suppressed == IdentityRecoveryOutcome.BACKOFF) { "backoff window must suppress recovery, got $suppressed" }
        check(capturedRequests.isEmpty()) { "backoff must prevent any /d/reg call" }

        // After the window: the user's next retry always gets a fresh recovery attempt.
        every { mockPersistentState.identityRecoveryAttemptTs } returns
            System.currentTimeMillis() - BillingBackendClient.IDENTITY_RECOVERY_BACKOFF_MS - 1
        val recovered = client.recoverIdentityAfterAuthFailure(storedCid!!)
        check(recovered == IdentityRecoveryOutcome.RECOVERED) { "a retry past the window must recover, got $recovered" }
        check(capturedRequests.map { it.path } == listOf("/d/reg")) {
            "exactly one mint after the window: ${capturedRequests.map { it.path }}"
        }
        check(storedDid == "did-fresh-mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm") { "fresh pair must be persisted" }
    }

    /** RC4: a failed mint keeps the old pair, so the store never degrades to empty. */
    @Test
    fun `RC4 recoverIdentityAfterAuthFailure keeps the old pair when the mint fails`() = runTest {
        storedCid = "cid-stored-kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk"
        storedDid = "did-old-llllllllllllllllllllllllllllllllllllllll"
        script = { request -> unauthorizedResponse(request) }

        val recovered = client.recoverIdentityAfterAuthFailure(storedCid!!)

        check(recovered == IdentityRecoveryOutcome.CID_REJECTED) {
            "a mint 401 means the cid itself was rejected, got $recovered"
        }
        check(capturedRequests.map { it.path } == listOf("/d/reg")) {
            "only one mint attempt may reach the server: ${capturedRequests.map { it.path }}"
        }
        check(storedCid == "cid-stored-kkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkkk" &&
            storedDid == "did-old-llllllllllllllllllllllllllllllllllllllll") {
            "old pair must survive a failed mint so resolution never restarts from scratch"
        }
    }

    /**
     * RESET: clearing the store must immediately re-claim it for the entitlement cid.
     * An empty store left behind would be claimed by the next arbitrary resolveIdentity
     * caller with a fresh anonymous cid, re-blocking the entitlement cid forever.
     */
    @Test
    fun `RESET resetAndClaimIdentity re-claims the cleared store for the entitlement cid`() = runTest {
        storedCid = "cid-foreign-uuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuu"
        storedDid = "did-foreign-vvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvv"
        val entitlementCid = "cid-entitlement-wwwwwwwwwwwwwwwwwwwwwwwwwwwwww"

        script = { request ->
            when (request.url.encodedPath) {
                "/d/reg" -> okResponse(request, """{"did":"did-entitlement-xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"}""")
                else     -> error("unexpected path ${request.url.encodedPath}")
            }
        }

        val claimed = client.resetAndClaimIdentity(entitlementCid)

        check(claimed) { "reset must succeed when the claim mint succeeds" }
        check(storedCid == entitlementCid &&
            storedDid == "did-entitlement-xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx") {
            "store must hold the entitlement pair after reset, got ($storedCid, $storedDid)"
        }
        val regs = capturedRequests.filter { it.path == "/d/reg" }
        check(regs.size == 1) { "exactly one /d/reg claim mint, got ${regs.size}" }
        check(regs.single().cidHeader == entitlementCid) { "claim must mint under the entitlement cid" }
        check(regs.single().didHeader == null) { "claim must not echo the foreign did" }
    }

    /** RESET: a failed claim restores the previous pair instead of leaving the store empty. */
    @Test
    fun `RESET resetAndClaimIdentity restores the previous identity when the claim fails`() = runTest {
        storedCid = "cid-foreign-uuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuu"
        storedDid = "did-foreign-vvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvv"

        script = { request ->
            when (request.url.encodedPath) {
                "/d/reg" -> unauthorizedResponse(request)
                else     -> error("unexpected path ${request.url.encodedPath}")
            }
        }

        val claimed = client.resetAndClaimIdentity("cid-entitlement-wwwwwwwwwwwwwwwwwwwwwwwwwwwwww")

        check(!claimed) { "reset must fail when the claim mint fails" }
        check(storedCid == "cid-foreign-uuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuuu" &&
            storedDid == "did-foreign-vvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvvv") {
            "a failed claim must restore the prior pair, got ($storedCid, $storedDid)"
        }
    }

    @Test
    fun `API cache reuses instance across repeated calls in the same mode`() = runTest {
        val directBuilds = AtomicInteger(0)
        val rinrBuilds = AtomicInteger(0)
        every { RetrofitManager.okHttpClient(false) } answers {
            directBuilds.incrementAndGet()
            fakeTransportClient { request -> okResponse(request, """{"cid":"cid-reuse"}""") }
        }
        every { RetrofitManager.okHttpClient(true) } answers {
            rinrBuilds.incrementAndGet()
            fakeTransportClient { request -> okResponse(request, """{"cid":"cid-rinr"}""") }
        }

        repeat(3) {
            val res = client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD)
            check(res.isSuccess && res.accountId == "cid-reuse") {
                "expected cached direct cid on call #$it, got $res"
            }
        }

        check(directBuilds.get() == 1) { "expected direct API to build once, got ${directBuilds.get()}" }
        check(rinrBuilds.get() == 0) { "unused RinR API must never be built, got ${rinrBuilds.get()}" }
    }

    @Test
    fun `API cache switches cleanly when routeRethinkInRethink toggles`() = runTest {
        var rinrActive = false
        every { mockPersistentState.routeRethinkInRethink } answers { rinrActive }

        val directBuilds = AtomicInteger(0)
        val rinrBuilds = AtomicInteger(0)
        val observedTransports = CopyOnWriteArrayList<String>()

        every { RetrofitManager.okHttpClient(false) } answers {
            directBuilds.incrementAndGet()
            fakeTransportClient { request ->
                observedTransports.add("direct")
                okResponse(request, """{"cid":"cid-direct"}""")
            }
        }
        every { RetrofitManager.okHttpClient(true) } answers {
            rinrBuilds.incrementAndGet()
            fakeTransportClient { request ->
                observedTransports.add("rinr")
                okResponse(request, """{"cid":"cid-rinr"}""")
            }
        }

        rinrActive = false
        val r1 = client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD)
        rinrActive = true
        val r2 = client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD)
        rinrActive = true
        val r3 = client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD)
        rinrActive = false
        val r4 = client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD)

        check(r1.accountId == "cid-direct" && r2.accountId == "cid-rinr" &&
            r3.accountId == "cid-rinr" && r4.accountId == "cid-direct") {
            "unexpected CIDs across toggle: $r1, $r2, $r3, $r4"
        }
        check(observedTransports == listOf("direct", "rinr", "rinr", "direct")) {
            "unexpected transport sequence: $observedTransports"
        }
        check(directBuilds.get() == 1) { "expected 1 direct build across toggles, got ${directBuilds.get()}" }
        check(rinrBuilds.get() == 1) { "expected 1 RinR build across toggles, got ${rinrBuilds.get()}" }
    }

    @Test
    fun `API cache isolates prod and test environments and session state`() = runTest {
        val directBuilds = AtomicInteger(0)
        val rinrBuilds = AtomicInteger(0)
        val prodRequests = CopyOnWriteArrayList<Request>()
        val testRequests = CopyOnWriteArrayList<Request>()

        storedCid = "cid-prod-isolated-11111111111111111111111111111111"
        storedDid = "did-prod-isolated-11111111111111111111111111111111"
        testStoredCid = "cid-test-isolated-22222222222222222222222222222222"
        testStoredDid = "did-test-isolated-22222222222222222222222222222222"

        every { RetrofitManager.okHttpClient(false) } answers {
            directBuilds.incrementAndGet()
            fakeTransportClient { request ->
                if (request.url.queryParameterNames.contains("test")) {
                    testRequests.add(request)
                    okResponse(request, """{"orderId":"ord-test"}""")
                        .newBuilder()
                        .header("x-db-rpn-test-session", "test-bm-1")
                        .header("x-rethink-app-did-token", "test-tok-1")
                        .build()
                } else {
                    prodRequests.add(request)
                    okResponse(request, """{"orderId":"ord-prod"}""")
                        .newBuilder()
                        .header("x-db-rpn-session", "prod-bm-1")
                        .header("x-rethink-app-did-token", "prod-tok-1")
                        .build()
                }
            }
        }
        every { RetrofitManager.okHttpClient(true) } answers {
            rinrBuilds.incrementAndGet()
            fakeTransportClient { request -> okResponse(request, "{}") }
        }

        val p1 = client.fetchPurchaseHistory(storedCid!!, storedDid!!, "tok-prod", 1)
        val t1 = client.fetchPurchaseHistory(testStoredCid!!, testStoredDid!!, "tok-test", 1)
        val p2 = client.fetchPurchaseHistory(storedCid!!, storedDid!!, "tok-prod", 1)
        val t2 = client.fetchPurchaseHistory(testStoredCid!!, testStoredDid!!, "tok-test", 1)

        check(p1 is FetchOrdersRawResult.Success && p2 is FetchOrdersRawResult.Success) {
            "expected prod fetchPurchaseHistory success, got $p1 / $p2"
        }
        check(t1 is FetchOrdersRawResult.Success && t2 is FetchOrdersRawResult.Success) {
            "expected test fetchPurchaseHistory success, got $t1 / $t2"
        }
        check(directBuilds.get() == 2) {
            "expected 2 direct builds (1 prod, 1 test), got ${directBuilds.get()}"
        }
        check(rinrBuilds.get() == 0) { "unused RinR API must never be built, got ${rinrBuilds.get()}" }
        check(prodRequests.size == 2 && testRequests.size == 2) {
            "expected 2 prod and 2 test requests, got ${prodRequests.size} and ${testRequests.size}"
        }

        val secondProd = prodRequests[1]
        check(secondProd.header("x-rethink-db-rpn-session") == "prod-bm-1") {
            "2nd prod call must send prod bookmark, got ${secondProd.header("x-rethink-db-rpn-session")}"
        }
        check(secondProd.header("x-rethink-app-did-token") == "prod-tok-1") {
            "2nd prod call must send prod DID token, got ${secondProd.header("x-rethink-app-did-token")}"
        }
        check(secondProd.header("x-rethink-db-rpn-test-session") == null) {
            "prod call must not carry test session header"
        }

        val secondTest = testRequests[1]
        check(secondTest.header("x-rethink-db-rpn-test-session") == "test-bm-1") {
            "2nd test call must send test bookmark, got ${secondTest.header("x-rethink-db-rpn-test-session")}"
        }
        check(secondTest.header("x-rethink-app-did-token") == "test-tok-1") {
            "2nd test call must send test DID token, got ${secondTest.header("x-rethink-app-did-token")}"
        }
        check(secondTest.header("x-rethink-db-rpn-session") == null) {
            "test call must not carry prod session header"
        }
    }

    @Test
    fun `API cache initializes once under concurrent cold-start calls`() = runBlocking {
        val directBuilds = AtomicInteger(0)
        val requestCount = AtomicInteger(0)
        every { RetrofitManager.okHttpClient(false) } answers {
            directBuilds.incrementAndGet()
            Thread.sleep(20)
            fakeTransportClient { request ->
                requestCount.incrementAndGet()
                okResponse(request, """{"cid":"cid-concurrent"}""")
            }
        }

        val concurrency = 8
        val gate = CountDownLatch(1)
        val results = (1..concurrency).map {
            async(Dispatchers.IO) {
                gate.await()
                client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD)
            }
        }
        gate.countDown()
        val resolved = results.awaitAll()

        check(resolved.all { it.isSuccess && it.accountId == "cid-concurrent" }) {
            "all concurrent callers must succeed, got $resolved"
        }
        check(requestCount.get() == concurrency) {
            "expected $concurrency requests, got ${requestCount.get()}"
        }
        check(directBuilds.get() == 1) {
            "expected exactly 1 lazy initialization under contention, got ${directBuilds.get()}"
        }
    }

    @Test
    fun `API cache retries initialization after a transient build exception`() = runTest {
        val attempts = AtomicInteger(0)
        every { RetrofitManager.okHttpClient(false) } answers {
            if (attempts.incrementAndGet() == 1) {
                throw RuntimeException("transient init failure")
            }
            fakeTransportClient { request ->
                okResponse(request, """{"cid":"cid-recovered"}""")
            }
        }

        val first = client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD)
        val second = client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD)
        val third = client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD)

        check(!first.isSuccess) { "first call must fail when builder throws, got $first" }
        check(second.isSuccess && second.accountId == "cid-recovered") {
            "second call must retry and succeed, got $second"
        }
        check(third.isSuccess && third.accountId == "cid-recovered") {
            "third call must reuse cached instance, got $third"
        }
        check(attempts.get() == 2) {
            "expected 1 failed attempt + 1 cached build, got ${attempts.get()}"
        }
    }

    @Test
    fun `Session bookmark and DID token carry over across routeRethinkInRethink toggle`() = runTest {
        var rinrActive = false
        every { mockPersistentState.routeRethinkInRethink } answers { rinrActive }

        storedCid = "cid-toggle-session-33333333333333333333333333333333"
        storedDid = "did-toggle-session-33333333333333333333333333333333"

        val recorded = CopyOnWriteArrayList<Pair<String, Request>>()
        fun handleTransport(transport: String, request: Request): Response {
            recorded.add(transport to request)
            return when (request.url.encodedPath) {
                "/g/tx" -> okResponse(request, """{"orderId":"ord-1"}""")
                    .newBuilder()
                    .header("x-db-rpn-session", "bm-1")
                    .apply {
                        if (transport == "direct") {
                            header("x-rethink-app-did-token", "tok-1")
                        }
                    }
                    .build()
                "/d/reg" -> okResponse(request, """{"did":"did-toggle-session-fresh"}""")
                else -> error("unexpected path ${request.url.encodedPath}")
            }
        }

        every { RetrofitManager.okHttpClient(false) } answers {
            fakeTransportClient { request -> handleTransport("direct", request) }
        }
        every { RetrofitManager.okHttpClient(true) } answers {
            fakeTransportClient { request -> handleTransport("rinr", request) }
        }

        rinrActive = false
        val firstFetch = client.fetchPurchaseHistory(storedCid!!, storedDid!!, "tok-1", 1)
        check(firstFetch is FetchOrdersRawResult.Success) { "expected first fetch success, got $firstFetch" }

        rinrActive = true
        val secondFetch = client.fetchPurchaseHistory(storedCid!!, storedDid!!, "tok-1", 1)
        check(secondFetch is FetchOrdersRawResult.Success) { "expected second fetch success, got $secondFetch" }

        val (secondTransport, secondReq) = recorded[1]
        check(secondTransport == "rinr") { "expected RinR transport after toggle, got $secondTransport" }
        check(secondReq.header("x-rethink-db-rpn-session") == "bm-1") {
            "bookmark must carry over across RinR toggle, got ${secondReq.header("x-rethink-db-rpn-session")}"
        }
        check(secondReq.header("x-rethink-app-did-token") == "tok-1") {
            "DID token must carry over across RinR toggle, got ${secondReq.header("x-rethink-app-did-token")}"
        }

        val recovered = client.recoverIdentityAfterAuthFailure(storedCid!!)
        check(recovered == IdentityRecoveryOutcome.RECOVERED) {
            "expected recovery to succeed, got $recovered"
        }

        val thirdFetch = client.fetchPurchaseHistory(storedCid!!, storedDid!!, "tok-1", 1)
        check(thirdFetch is FetchOrdersRawResult.Success) { "expected third fetch success, got $thirdFetch" }

        val (lastTransport, lastReq) = recorded.last()
        check(lastTransport == "rinr") { "expected RinR transport after recovery, got $lastTransport" }
        check(lastReq.header("x-rethink-db-rpn-session") == "bm-1") {
            "bookmark must remain intact after DID recovery, got ${lastReq.header("x-rethink-db-rpn-session")}"
        }
        check(lastReq.header("x-rethink-app-did-token") == null) {
            "cleared didTokenProd must not be sent after recovery, got ${lastReq.header("x-rethink-app-did-token")}"
        }
    }

    @Test
    fun `buildFallbackInterceptor does not retry fallback URL when call is cancelled`() {
        val method = BillingBackendClient::class.java.getDeclaredMethod(
            "buildFallbackInterceptor",
            String::class.java,
            String::class.java
        ).apply { isAccessible = true }
        val interceptor = method.invoke(
            client,
            "https://primary.example/",
            "https://fallback.example/"
        ) as Interceptor

        val request = Request.Builder().url("https://primary.example/d/acc").build()
        val mockCall = mockk<okhttp3.Call>()
        every { mockCall.isCanceled() } returns true
        val mockChain = mockk<Interceptor.Chain>()
        every { mockChain.request() } returns request
        every { mockChain.call() } returns mockCall
        every { mockChain.proceed(any()) } throws java.io.IOException("Canceled")

        var caught: java.io.IOException? = null
        try {
            interceptor.intercept(mockChain)
        } catch (e: java.io.IOException) {
            caught = e
        }

        check(caught != null) { "expected cancelled IOException to be rethrown" }
        verify(exactly = 1) { mockChain.proceed(any()) }
    }

    @Test
    fun `getDeviceIdForCid returns empty when store holds orphan cid and did`() = runTest {
        storedCid = "27d1bdf001c553644492d4cbd45931f2d86c1a0f11837150d43f722d5236b7c9"
        storedDid = "04ebe2624d12c5ef31614994ee26b9c4"
        val playCid = "6ff0abbd63d2430b13c76cc6a9c32fe67dc1c0973a0e701bcdc656c4533e6d7a"

        val did = client.getDeviceIdForCid(playCid)

        check(did.isEmpty()) { "foreign stored DID must never be paired with playCid, got $did" }
        check(capturedRequests.isEmpty()) { "read-only lookup must not hit network" }
    }

    @Test
    fun `ensureDeviceRegistration without purchase on empty store does not mint orphan identity`() = runTest {
        storedCid = null
        storedDid = null
        every { mockPersistentState.deviceRegistrationTimestamp } returns 0L
        var registered = false

        client.ensureDeviceRegistration(
            primaryPurchase = null,
            refreshIntervalMs = 60_000L,
            onDeviceNotRegistered = { error("must not alert when no purchase exists") },
            register = { _, _, _ -> registered = true }
        )

        check(!registered) { "must not register without an existing identity or purchase" }
        check(capturedRequests.isEmpty()) {
            "empty store with no purchase must not call /d/acc or /d/reg: ${capturedRequests.map { it.path }}"
        }
        check(storedCid == null && storedDid == null) {
            "store must remain empty, got ($storedCid, $storedDid)"
        }
    }

    @Test
    fun `ensureDeviceRegistration with foreign stored identity auto-rebinds for playCid`() = runTest {
        val orphanCid = "27d1bdf001c553644492d4cbd45931f2d86c1a0f11837150d43f722d5236b7c9"
        val orphanDid = "04ebe2624d12c5ef31614994ee26b9c4"
        val playCid = "6ff0abbd63d2430b13c76cc6a9c32fe67dc1c0973a0e701bcdc656c4533e6d7a"
        val freshDid = "fresh-did-for-play-cid-1234567890"
        storedCid = orphanCid
        storedDid = orphanDid
        every { mockPersistentState.deviceRegistrationTimestamp } returns 0L

        script = { request ->
            when (request.url.encodedPath) {
                "/d/reg" -> okResponse(request, """{"did":"$freshDid"}""")
                else -> error("unexpected path ${request.url.encodedPath}")
            }
        }

        val purchase = PurchaseDetail(
            productId = "standard.tier", planId = "standard.tier", productTitle = "",
            state = 1, planTitle = "", purchaseToken = "tok-play", productType = "subs",
            purchaseTime = "", purchaseTimeMillis = 0L, isAutoRenewing = true,
            accountId = playCid, deviceId = "", payload = "", expiryTime = 0L,
            status = 1, windowDays = 3, orderId = "GPA.1"
        )
        var registeredPair: Pair<String, String>? = null
        var alertedCid: String? = null

        client.ensureDeviceRegistration(
            primaryPurchase = purchase,
            refreshIntervalMs = 60_000L,
            onDeviceNotRegistered = { alertedCid = it },
            register = { acc, dev, _ -> registeredPair = acc to dev }
        )

        check(alertedCid == null) { "auto-rebind succeeded so must not alert, got $alertedCid" }
        check(registeredPair == playCid to freshDid) {
            "expected registration with ($playCid, $freshDid), got $registeredPair"
        }
        check(capturedRequests.none { it.path == "/d/acc" }) { "must not mint a new CID" }
        val regReq = capturedRequests.single { it.path == "/d/reg" }
        check(regReq.cidHeader == playCid) { "expected /d/reg cid=$playCid, got ${regReq.cidHeader}" }
        check(regReq.didHeader == null) { "must not send stale orphan did header, got ${regReq.didHeader}" }
        check(storedCid == playCid && storedDid == freshDid) {
            "store must hold rebound pair, got ($storedCid, $storedDid)"
        }
    }

    @Test
    fun `ensureDeviceRegistration restores previous pair and alerts when auto-rebind fails`() = runTest {
        val orphanCid = "27d1bdf001c553644492d4cbd45931f2d86c1a0f11837150d43f722d5236b7c9"
        val orphanDid = "04ebe2624d12c5ef31614994ee26b9c4"
        val playCid = "6ff0abbd63d2430b13c76cc6a9c32fe67dc1c0973a0e701bcdc656c4533e6d7a"
        storedCid = orphanCid
        storedDid = orphanDid
        every { mockPersistentState.deviceRegistrationTimestamp } returns 0L

        script = { request -> unauthorizedResponse(request) }

        val purchase = PurchaseDetail(
            productId = "standard.tier", planId = "standard.tier", productTitle = "",
            state = 1, planTitle = "", purchaseToken = "tok-play", productType = "subs",
            purchaseTime = "", purchaseTimeMillis = 0L, isAutoRenewing = true,
            accountId = playCid, deviceId = "", payload = "", expiryTime = 0L,
            status = 1, windowDays = 3, orderId = "GPA.1"
        )
        var alertedCid: String? = null
        var registered = false

        client.ensureDeviceRegistration(
            primaryPurchase = purchase,
            refreshIntervalMs = 60_000L,
            onDeviceNotRegistered = { alertedCid = it },
            register = { _, _, _ -> registered = true }
        )

        check(!registered) { "must not register when auto-rebind failed" }
        check(alertedCid == playCid) { "must alert device-not-registered for $playCid, got $alertedCid" }
        check(capturedRequests.map { it.path } == listOf("/d/reg")) {
            "must attempt auto-rebind via /d/reg before alerting: ${capturedRequests.map { it.path }}"
        }
        check(capturedRequests.single().cidHeader == playCid) {
            "auto-rebind /d/reg must target $playCid, got ${capturedRequests.single().cidHeader}"
        }
        check(capturedRequests.single().didHeader == null) {
            "auto-rebind /d/reg must omit stale orphan didHeader"
        }
        check(storedCid == orphanCid && storedDid == orphanDid) {
            "previous pair must be restored on failed auto-rebind, got ($storedCid, $storedDid)"
        }
    }

    private fun assertBaseMeta(obj: com.google.gson.JsonObject) {
        check(obj.get("model")?.asString == "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        check(obj.get("appVersion")?.asInt == 69)
        check(obj.get("androidVersion")?.asString == Build.VERSION.RELEASE.orEmpty())
        check(!obj.has("sdkInt") && !obj.has("deviceName"))
    }

    @Test
    fun `createOrRegisterCid sends client and device meta with androidVersion and devicekind`() = runTest {
        script = { request -> okResponse(request, """{"cid":"cid-meta","did":"did-meta"}""") }

        check(client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD).isSuccess)
        check(client.createOrRegisterCid(env = SecureIdentityStore.Env.TEST).isSuccess)
        mockkObject(Utilities)
        every { Utilities.isTvFlavour() } returns true
        check(client.createOrRegisterCid(env = SecureIdentityStore.Env.PROD).isSuccess)

        val expectedKinds = listOf("0", "0", "1")
        check(capturedRequests.size == 3)
        capturedRequests.forEachIndexed { idx, req ->
            check(
                req.path == "/d/acc" &&
                    req.didHeader == null &&
                    req.clientKindParam == "0" &&
                    req.deviceKindParam == expectedKinds[idx]
            )
            val body = JsonParser.parseString(requireNotNull(req.bodyJson)).asJsonObject
            check(body.keySet() == setOf("client", "device"))
            assertBaseMeta(body.getAsJsonObject("client"))
            assertBaseMeta(body.getAsJsonObject("device"))
        }
        val built = client.buildCustomerMeta()
        check(built.getAsJsonObject("client") !== built.getAsJsonObject("device"))
    }

    @Test
    fun `device registration sends wrapped device meta with optional purchasedProdId`() = runTest {
        script = { request -> okResponse(request, """{"did":"did-meta-1"}""") }

        check(client.createOrRegisterDid("cid-1", env = SecureIdentityStore.Env.PROD).isSuccess)
        check(client.createOrRegisterDid("cid-1", env = SecureIdentityStore.Env.TEST).isSuccess)
        check(client.registerDevice("cid-1", "did-1").isSuccess)
        check(client.registerDeviceWithDeviceMeta("cid-1", "did-1").isSuccess)
        check(client.registerDevice("cid-1", "did-1", client.buildDeviceMeta("standard.tier")).isSuccess)
        mockkObject(Utilities)
        every { Utilities.isTvFlavour() } returns true
        check(client.createOrRegisterDid("cid-1", env = SecureIdentityStore.Env.PROD).isSuccess)

        val expectedDeviceKinds = listOf("0", "0", "0", "0", "0", "1")
        check(capturedRequests.size == 6)
        capturedRequests.forEachIndexed { idx, req ->
            check(
                req.path == "/d/reg" &&
                    req.clientKindParam == "0" &&
                    req.deviceKindParam == expectedDeviceKinds[idx]
            )
            val body = JsonParser.parseString(requireNotNull(req.bodyJson)).asJsonObject
            check(body.keySet() == setOf("device"))
            val device = body.getAsJsonObject("device")
            assertBaseMeta(device)
            if (idx == 4) {
                check(device.get("purchasedProdId")?.asString == "standard.tier")
            } else {
                check(!device.has("purchasedProdId"))
            }
        }
        check(!client.buildDeviceMeta("   ").getAsJsonObject("device").has("purchasedProdId"))
    }
}
