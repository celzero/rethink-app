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
package com.celzero.bravedns.database

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Regression tests for Crashlytics v74 ANRs (a99d350f, 0d614b6e, 31c06e90, c8c676d9):
 * [LogDatabase.buildDatabase] must return lazily without opening SQLite on the caller's
 * thread, while still self-healing on schema-identity mismatch or database corruption
 * when opened on a background thread, and keeping [LogDatabase.restoreProbeBuilder] strict.
 */
@RunWith(AndroidJUnit4::class)
@Config(manifest = Config.NONE)
class LogDatabaseRecoveryTest {

    private lateinit var context: Context
    private val probeDbName = "test_log_restore_probe.db"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(LogDatabase.LOGS_DATABASE_NAME)
        context.deleteDatabase(probeDbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(LogDatabase.LOGS_DATABASE_NAME)
        context.deleteDatabase(probeDbName)
    }

    private fun sampleBucket(startMs: Long = 1_700_000_000_000L): TrafficStatsBucket =
        TrafficStatsBucket(
            bucketStartMs = startMs,
            txBytes = 123,
            rxBytes = 456,
            txP25 = 1,
            txP50 = 2,
            txP75 = 3,
            txP99 = 4,
            rxP25 = 5,
            rxP50 = 6,
            rxP75 = 7,
            rxP99 = 8,
            sampleCount = 1,
            updatedAt = startMs
        )

    @Test
    fun `buildDatabase does not open or create SQLite file eagerly`() {
        val db = LogDatabase.buildDatabase(context)
        try {
            val dbFile = context.getDatabasePath(LogDatabase.LOGS_DATABASE_NAME)
            assertFalse(
                "LogDatabase.buildDatabase must not open SQLite eagerly on caller thread",
                dbFile.exists()
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun `self-heals schema identity mismatch lazily on first background query`() =
        runBlocking(Dispatchers.IO) {
            // Seed a real log DB, then corrupt Room's room_master_table identity hash
            // to reproduce the IllegalStateException schema-mismatch case.
            val seedDb = LogDatabase.buildDatabase(context)
            val sqlite = seedDb.openHelper.writableDatabase
            sqlite.execSQL(
                "UPDATE room_master_table SET identity_hash = 'mismatched_hash_for_test'"
            )
            seedDb.close()

            val recoveredDb = LogDatabase.buildDatabase(context)
            try {
                val bucket = sampleBucket()
                recoveredDb.trafficStatsDAO().upsert(bucket)
                val rows = recoveredDb.trafficStatsDAO().getBuckets(0L, Long.MAX_VALUE)
                assertEquals(1, rows.size)
                assertEquals(123L, rows[0].txBytes)
                assertEquals(456L, rows[0].rxBytes)
            } finally {
                recoveredDb.close()
            }
        }

    @Test
    fun `self-heals corrupt database file lazily on first background query`() =
        runBlocking(Dispatchers.IO) {
            val dbFile = context.getDatabasePath(LogDatabase.LOGS_DATABASE_NAME)
            dbFile.parentFile?.mkdirs()
            dbFile.writeBytes("corrupt-non-sqlite-header-bytes-for-test".toByteArray())
            assertTrue(dbFile.exists())

            val recoveredDb = LogDatabase.buildDatabase(context)
            try {
                val bucket = sampleBucket()
                recoveredDb.trafficStatsDAO().upsert(bucket)
                val rows = recoveredDb.trafficStatsDAO().getBuckets(0L, Long.MAX_VALUE)
                assertEquals(1, rows.size)
                assertEquals(123L, rows[0].txBytes)
            } finally {
                recoveredDb.close()
            }
        }

    @Test
    fun `restoreProbeBuilder stays strict and throws on schema mismatch`() {
        val seedDb = LogDatabase.restoreProbeBuilder(context, probeDbName)
        seedDb.openHelper.writableDatabase.execSQL(
            "UPDATE room_master_table SET identity_hash = 'mismatched_probe_hash'"
        )
        seedDb.close()

        val probeDb = LogDatabase.restoreProbeBuilder(context, probeDbName)
        try {
            probeDb.openHelper.writableDatabase
            fail("restoreProbeBuilder must throw IllegalStateException on schema mismatch")
        } catch (_: IllegalStateException) {
            // Expected: backup/restore validation must not silently wipe probe DBs.
        } finally {
            probeDb.close()
        }
    }
}
