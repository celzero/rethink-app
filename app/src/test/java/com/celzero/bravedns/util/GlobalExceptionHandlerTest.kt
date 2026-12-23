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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalExceptionHandlerTest {

    @Test
    fun `isOutOfMemoryError detects direct and nested OOM up to depth 5`() {
        assertFalse(GlobalExceptionHandler.isOutOfMemoryError(null))
        assertFalse(GlobalExceptionHandler.isOutOfMemoryError(IllegalStateException("regular error")))

        assertTrue(GlobalExceptionHandler.isOutOfMemoryError(OutOfMemoryError("direct")))
        assertTrue(
            GlobalExceptionHandler.isOutOfMemoryError(
                RuntimeException(IllegalStateException(OutOfMemoryError("wrapped")))
            )
        )

        var atDepth5: Throwable = OutOfMemoryError("depth5")
        repeat(5) { atDepth5 = RuntimeException(atDepth5) }
        assertTrue(GlobalExceptionHandler.isOutOfMemoryError(atDepth5))

        val beyondDepth5 = RuntimeException(atDepth5)
        assertFalse(GlobalExceptionHandler.isOutOfMemoryError(beyondDepth5))
    }

    @Test
    fun `collectOomDiagnostics returns null for non-OOM and heap plus thread summary for OOM`() {
        assertNull(GlobalExceptionHandler.collectOomDiagnostics(IllegalStateException("not oom")))
        assertNull(GlobalExceptionHandler.collectOomSnapshot(IllegalStateException("not oom")))

        val directDiag = GlobalExceptionHandler.collectOomDiagnostics(OutOfMemoryError("heap"))
        assertNotNull(directDiag)
        assertTrue(directDiag!!.contains("heapUsedMB="))
        assertTrue(directDiag.contains("heapTotalMB="))
        assertTrue(directDiag.contains("heapMaxMB="))
        assertTrue(directDiag.contains("activeThreads="))

        val wrappedSnap = GlobalExceptionHandler.collectOomSnapshot(Exception(OutOfMemoryError("nested")))
        assertNotNull(wrappedSnap)
        assertTrue(wrappedSnap!!.heapUsedMb >= 0L)
        assertTrue(wrappedSnap.heapTotalMb >= wrappedSnap.heapUsedMb)
        assertTrue(wrappedSnap.heapMaxMb >= wrappedSnap.heapTotalMb)
        assertTrue(wrappedSnap.activeThreads >= 1)
    }
}
