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

import com.celzero.bravedns.shadows.ShadowBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.cancel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ExecutorService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ShadowBackend::class])
class GoMemLogConsumerTest {

    private fun isProcessorShutdown(consumer: GoMemLogConsumer): Boolean {
        val field = GoMemLogConsumer::class.java.getDeclaredField("processor")
        field.isAccessible = true
        val dispatcher = field.get(consumer) as ExecutorCoroutineDispatcher
        return (dispatcher.executor as? ExecutorService)?.isShutdown == true
    }

    @Test
    fun `onClose shuts down processor executor`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val consumer = GoMemLogConsumer(RuntimeEnvironment.getApplication(), scope, 800)
        try {
            assertFalse(isProcessorShutdown(consumer))

            consumer.onClose()

            val deadline = System.currentTimeMillis() + 2_000L
            while (!isProcessorShutdown(consumer) && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertTrue("Expected processor executor to shut down on onClose()", isProcessorShutdown(consumer))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancelling parent scope shuts down processor executor`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val consumer = GoMemLogConsumer(RuntimeEnvironment.getApplication(), scope, 800)
        assertFalse(isProcessorShutdown(consumer))

        scope.cancel()

        val deadline = System.currentTimeMillis() + 2_000L
        while (!isProcessorShutdown(consumer) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertTrue("Expected processor executor to shut down on scope cancellation", isProcessorShutdown(consumer))
    }

    @Test
    fun `already cancelled scope closes processor immediately`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.cancel()

        val consumer = GoMemLogConsumer(RuntimeEnvironment.getApplication(), scope, 800)

        assertTrue(isProcessorShutdown(consumer))
    }
}
