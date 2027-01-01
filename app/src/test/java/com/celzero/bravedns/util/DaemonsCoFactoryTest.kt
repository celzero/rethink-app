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
package com.celzero.bravedns.util

import android.util.Log
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DaemonsCoFactoryTest {

    @Before
    fun setUp() {
        // Logger's level is global mutable state; other test classes in the same
        // JVM may lower it, causing android.util.Log calls. Mock them so this
        // pure-JVM test stays deterministic regardless of execution order.
        mockkStatic(Log::class)
        every { Log.v(any<String>(), any<String>()) } returns 0
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>(), any()) } returns 0
        every { Log.w(any<String>(), any<Throwable>()) } returns 0
        every { Log.e(any<String>(), any<String>()) } returns 0
        every { Log.e(any<String>(), any<String>(), any()) } returns 0
        every { Log.getStackTraceString(any()) } returns ""
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    @Test
    fun `close is idempotent shuts down executor and tryDispatch returns default`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val factory = Daemons.ioDispatcher("test-close", "fallback", scope)
        try {
            assertFalse(factory.isShutdown())
            val res = runBlocking { factory.tryDispatch { "ok" } }
            assertEquals("ok", res)

            factory.close()
            factory.close()

            assertTrue(factory.isShutdown())
            val afterClose = runBlocking { factory.tryDispatch { "should-not-run" } }
            assertEquals("fallback", afterClose)
        } finally {
            factory.close()
            scope.cancel()
        }
    }

    @Test
    fun `cancelling parent scope shuts down executor`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val factory = Daemons.ioDispatcher("test-cancel", -1, scope)
        try {
            val res = runBlocking { factory.tryDispatch { 42 } }
            assertEquals(42, res)

            scope.cancel()

            val deadline = System.currentTimeMillis() + 2_000L
            while (!factory.isShutdown() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertTrue("Expected executor to shut down after scope cancellation", factory.isShutdown())
        } finally {
            factory.close()
            scope.cancel()
        }
    }

    @Test
    fun `already cancelled scope shuts down executor without spawning thread`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.cancel()

        val createdThreads = AtomicInteger(0)
        val executor = Executors.newSingleThreadExecutor { r ->
            createdThreads.incrementAndGet()
            Thread(r, "test-cancelled-scope").apply { isDaemon = true }
        }

        val factory = CoFactory("test-cancelled", "default", scope, executor)
        try {
            assertTrue(factory.isShutdown())
            assertEquals(0, createdThreads.get())
            val res = runBlocking { factory.tryDispatch { "never" } }
            assertEquals("default", res)
        } finally {
            factory.close()
        }
    }

    @Test
    fun `closing while a task is in flight unblocks queued callers with default`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-queued-close").apply { isDaemon = true }
        }
        val factory = CoFactory("test-queued", "fallback", scope, executor)
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val first = async(Dispatchers.Default) {
                factory.tryDispatch {
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    "done"
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val queued = async(Dispatchers.Default) { factory.tryDispatch { "queued" } }
            delay(50L)

            factory.close()
            release.countDown()

            assertEquals("done", withTimeout(2_000L) { first.await() })
            assertEquals("fallback", withTimeout(2_000L) { queued.await() })
        } finally {
            factory.close()
            scope.cancel()
        }
    }
}
