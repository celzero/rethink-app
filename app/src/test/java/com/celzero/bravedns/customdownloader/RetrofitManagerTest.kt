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

import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class RetrofitManagerTest {

    @Test
    fun `okHttpClient returns shared singletons sharing dispatcher and connectionPool`() {
        val rinr1 = RetrofitManager.okHttpClient(true)
        val rinr2 = RetrofitManager.okHttpClient(true)
        val direct1 = RetrofitManager.okHttpClient(false)
        val direct2 = RetrofitManager.okHttpClient(false)

        assertSame(rinr1, rinr2)
        assertSame(direct1, direct2)
        assertNotSame(rinr1, direct1)
        assertSame(rinr1.dispatcher, direct1.dispatcher)
        assertSame(rinr1.connectionPool, direct1.connectionPool)
        assertSame(rinr1.dispatcher.executorService, direct1.dispatcher.executorService)
    }
}
