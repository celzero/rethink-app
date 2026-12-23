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
package com.celzero.bravedns.ui.bottomsheet

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression tests for Crashlytics issue 06d07fd7 (BugReportFilesBottomSheet
 * IllegalStateException: Fragment not attached to a context).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [28])
class BugReportFilesBottomSheetTest {

    private lateinit var appContext: Context

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `async entry points return safely when bottom sheet is detached`() {
        val sheet = BugReportFilesBottomSheet()
        val dummyFile = File(appContext.cacheDir, "dummy.txt")
        val dummyItem = BugReportFilesBottomSheet.BugReportFile(
            file = dummyFile,
            name = dummyFile.name,
            type = BugReportFilesBottomSheet.FileType.TEXT,
            isSelected = true
        )

        val loadMethod = BugReportFilesBottomSheet::class.java.getDeclaredMethod("loadBugReportFiles")
        loadMethod.isAccessible = true
        loadMethod.invoke(sheet)

        val toggleMethod = BugReportFilesBottomSheet::class.java.getDeclaredMethod(
            "toggleProcInfoEntry",
            Boolean::class.javaPrimitiveType
        )
        toggleMethod.isAccessible = true
        toggleMethod.invoke(sheet, true)

        val sendMethod = BugReportFilesBottomSheet::class.java.getDeclaredMethod("sendBugReport")
        sendMethod.isAccessible = true
        sendMethod.invoke(sheet)

        val deleteMethod = BugReportFilesBottomSheet::class.java.getDeclaredMethod(
            "deleteFile",
            BugReportFilesBottomSheet.BugReportFile::class.java
        )
        deleteMethod.isAccessible = true
        deleteMethod.invoke(sheet, dummyItem)

        val confirmMethod = BugReportFilesBottomSheet::class.java.getDeclaredMethod(
            "showDeleteConfirmationDialog",
            BugReportFilesBottomSheet.BugReportFile::class.java
        )
        confirmMethod.isAccessible = true
        confirmMethod.invoke(sheet, dummyItem)

        val openMethod = BugReportFilesBottomSheet::class.java.getDeclaredMethod(
            "openFile",
            File::class.java
        )
        openMethod.isAccessible = true
        openMethod.invoke(sheet, dummyFile)
    }

    @Test
    fun `createCombinedZip uses passed applicationContext even when fragment is detached`() = runBlocking {
        mockkStatic(FileProvider::class)
        val fakeUri = Uri.parse("content://com.celzero.bravedns.provider/cache/combined.zip")
        every { FileProvider.getUriForFile(appContext, any(), any()) } returns fakeUri

        val f1 = File(appContext.cacheDir, "log_a.txt").apply { writeText("alpha") }
        val f2 = File(appContext.cacheDir, "log_b.txt").apply { writeText("beta") }
        try {
            val sheet = BugReportFilesBottomSheet()
            val method = BugReportFilesBottomSheet::class.java.getDeclaredMethod(
                "createCombinedZip",
                Context::class.java,
                List::class.java
            )
            method.isAccessible = true

            val result = method.invoke(sheet, appContext, listOf(f1, f2)) as Uri?
            assertNotNull("createCombinedZip should succeed without an attached Fragment", result)
            assertTrue(result == fakeUri)
        } finally {
            f1.delete()
            f2.delete()
            appContext.cacheDir.listFiles { _, name -> name.startsWith("rethinkdns_bugreport_") }
                ?.forEach { it.delete() }
        }
    }

    @Test
    fun `createCombinedZip deletes partial zip and rethrows CancellationException`() {
        mockkStatic(FileProvider::class)
        every {
            FileProvider.getUriForFile(appContext, any(), any())
        } throws kotlinx.coroutines.CancellationException("cancelled")

        val f1 = File(appContext.cacheDir, "log_cancel.txt").apply { writeText("alpha") }
        try {
            val sheet = BugReportFilesBottomSheet()
            val method = BugReportFilesBottomSheet::class.java.getDeclaredMethod(
                "createCombinedZip",
                Context::class.java,
                List::class.java
            )
            method.isAccessible = true

            var caughtCancellation = false
            try {
                method.invoke(sheet, appContext, listOf(f1))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                caughtCancellation = e.targetException is kotlinx.coroutines.CancellationException
            }
            assertTrue("CancellationException should be rethrown", caughtCancellation)

            // Also verify mid-loop cancellation via checkActive callback deletes partial zip
            val methodWithCheck = BugReportFilesBottomSheet::class.java.getDeclaredMethod(
                "createCombinedZip",
                Context::class.java,
                List::class.java,
                Function0::class.java,
            )
            methodWithCheck.isAccessible = true
            val f2 = File(appContext.cacheDir, "log_cancel_2.txt").apply { writeText("beta") }
            var count = 0
            var caughtMidLoop = false
            try {
                methodWithCheck.invoke(
                    sheet,
                    appContext,
                    listOf(f1, f2),
                    {
                        if (++count == 2) {
                            throw kotlinx.coroutines.CancellationException("cancelled mid-zip")
                        }
                    },
                )
            } catch (e: java.lang.reflect.InvocationTargetException) {
                caughtMidLoop = e.targetException is kotlinx.coroutines.CancellationException
            } finally {
                f2.delete()
            }
            assertTrue("Mid-loop CancellationException should be rethrown", caughtMidLoop)

            val leftovers = appContext.cacheDir.listFiles { _, name ->
                name.startsWith("rethinkdns_bugreport_")
            }.orEmpty()
            assertTrue("Partial zip should be deleted on cancellation", leftovers.isEmpty())
        } finally {
            f1.delete()
            appContext.cacheDir.listFiles { _, name -> name.startsWith("rethinkdns_bugreport_") }
                ?.forEach { it.delete() }
        }
    }
}
