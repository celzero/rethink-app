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
package com.celzero.bravedns.sponsor

import com.celzero.bravedns.sponsor.billing.SponsorBillingManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Regression test for Crashlytics v74 startup ANRs (b341e64b, 20d7baed, 338316d0, 75b5b378):
 * [SponsorModule] must NOT eagerly instantiate or initialize [SponsorBillingManager] during
 * `startKoin()` on Application.onCreate(), because `BillingClient.startConnection()` performs
 * synchronous PackageManager / Binder IPC on the main thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SponsorModuleLazyInitTest {

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun `startKoin does not eagerly initialize Play Billing client`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val koinApp = startKoin {
            androidContext(app)
            modules(SponsorModule.modules)
        }

        // Resolving the singleton must also keep Play Billing uninitialized until
        // SponsorViewModel explicitly invokes initialize() after attaching collectors.
        val manager = koinApp.koin.get<SponsorBillingManager>()
        assertFalse("Billing should not be ready before initialize()", manager.isBillingReady.first())

        val isInitializedField = manager.javaClass.declaredFields
            .firstOrNull { it.name == "isInitialized" }
        if (isInitializedField != null) {
            isInitializedField.isAccessible = true
            val initialized = (isInitializedField.get(manager) as java.util.concurrent.atomic.AtomicBoolean).get()
            assertFalse(
                "SponsorBillingManagerImpl.isInitialized must remain false until initialize() is called",
                initialized
            )
        }

        val billingClientField = manager.javaClass.declaredFields
            .firstOrNull { it.name == "billingClient" }
        if (billingClientField != null) {
            billingClientField.isAccessible = true
            assertNull(
                "BillingClient must not be created during startKoin() / Koin singleton creation",
                billingClientField.get(manager)
            )
        }
    }

    @Test
    fun `destroy resets initialization and readiness state cleanly`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val koinApp = startKoin {
            androidContext(app)
            modules(SponsorModule.modules)
        }

        val manager = koinApp.koin.get<SponsorBillingManager>()
        manager.destroy()

        assertFalse("Billing readiness must be false after destroy()", manager.isBillingReady.first())

        val isInitializedField = manager.javaClass.declaredFields
            .firstOrNull { it.name == "isInitialized" }
        if (isInitializedField != null) {
            isInitializedField.isAccessible = true
            val initialized = (isInitializedField.get(manager) as java.util.concurrent.atomic.AtomicBoolean).get()
            assertFalse(
                "isInitialized must be false after destroy()",
                initialized
            )
        }
    }
}
