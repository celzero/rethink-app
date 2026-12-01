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
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Real in-memory Room DB tests for the [TrafficStatsBucket] DAO: upsert
 * (REPLACE) semantics, range queries, and the retention trim. Exercises the
 * exact SQL the traffic chart's aggregator depends on.
 */
@RunWith(AndroidJUnit4::class)
@Config(manifest = Config.NONE)
class TrafficStatsDAOTest {

    private lateinit var db: LogDatabase
    private lateinit var dao: TrafficStatsDAO

    private val BUCKET_MS = 10L * 60L * 1000L
    private val baseMs = 1_700_000_000_000L // arbitrary epoch-aligned-ish base

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, LogDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.trafficStatsDAO()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun row(startMs: Long, tx: Long = 0, rx: Long = 0, p50: Long = 0): TrafficStatsBucket =
        TrafficStatsBucket(
            bucketStartMs = startMs,
            txBytes = tx,
            rxBytes = rx,
            txP25 = 0, txP50 = p50, txP75 = 0, txP99 = 0,
            rxP25 = 0, rxP50 = p50, rxP75 = 0, rxP99 = 0,
            sampleCount = 1,
            updatedAt = startMs
        )

    @Test
    fun `upsert inserts a new bucket`() = runBlocking {
        dao.upsert(row(baseMs, tx = 1000, rx = 2000))

        val rows = dao.getBuckets(baseMs, baseMs + BUCKET_MS)
        assertEquals(1, rows.size)
        assertEquals(1000L, rows[0].txBytes)
        assertEquals(2000L, rows[0].rxBytes)
    }

    @Test
    fun `upsert replaces the same bucket instead of duplicating`() = runBlocking {
        dao.upsert(row(baseMs, tx = 1000, rx = 2000))
        dao.upsert(row(baseMs, tx = 3000, rx = 4000, p50 = 50))

        val rows = dao.getBuckets(baseMs, baseMs + BUCKET_MS)
        assertEquals(1, rows.size)
        assertEquals(3000L, rows[0].txBytes)
        assertEquals(4000L, rows[0].rxBytes)
        assertEquals(50L, rows[0].txP50)
    }

    @Test
    fun `getBuckets returns only rows in range ordered by start`() = runBlocking {
        dao.upsert(row(baseMs))
        dao.upsert(row(baseMs + BUCKET_MS, tx = 1))
        dao.upsert(row(baseMs + 2 * BUCKET_MS, tx = 2))
        dao.upsert(row(baseMs - BUCKET_MS, tx = 3))

        // covers the middle two buckets only
        val rows = dao.getBuckets(baseMs, baseMs + 2 * BUCKET_MS)
        assertEquals(2, rows.size)
        assertEquals(baseMs, rows[0].bucketStartMs)
        assertEquals(baseMs + BUCKET_MS, rows[1].bucketStartMs)
        assertEquals(1L, rows[1].txBytes)
    }

    @Test
    fun `deleteOlderThan removes only rows older than the cutoff`() = runBlocking {
        val old = baseMs - 2 * BUCKET_MS
        val recent = baseMs - BUCKET_MS
        val current = baseMs
        dao.upsert(row(old, tx = 1))
        dao.upsert(row(recent, tx = 2))
        dao.upsert(row(current, tx = 3))

        val deleted = dao.deleteOlderThan(baseMs - BUCKET_MS)

        assertEquals(1, deleted)
        val remaining = dao.getBuckets(Long.MIN_VALUE, Long.MAX_VALUE)
        assertEquals(2, remaining.size)
        assertTrue(remaining.none { it.bucketStartMs == old })
    }

    @Test
    fun `migration 16 to 17 creates TrafficStatsBucket passing Room schema validation`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_rethink_logs_16_to_17.db"
        context.deleteDatabase(dbName)
        try {
            // Prepare an authentic v16 database by building at v17, dropping TrafficStatsBucket,
            // and rewinding user_version to 16.
            val seedDb = LogDatabase.restoreProbeBuilder(context, dbName)
            val sqlite = seedDb.openHelper.writableDatabase
            sqlite.execSQL("DROP TABLE TrafficStatsBucket")
            sqlite.execSQL("PRAGMA user_version = 16")
            seedDb.close()

            // Re-open through LogDatabase's real migration chain + Room schema validator.
            val migratedDb = LogDatabase.restoreProbeBuilder(context, dbName)
            try {
                assertEquals(17, migratedDb.openHelper.writableDatabase.version)
                migratedDb.trafficStatsDAO().upsert(row(baseMs, tx = 42, rx = 84, p50 = 12))
                val rows = migratedDb.trafficStatsDAO().getBuckets(baseMs, baseMs + BUCKET_MS)
                assertEquals(1, rows.size)
                assertEquals(42L, rows[0].txBytes)
                assertEquals(84L, rows[0].rxBytes)
                assertEquals(12L, rows[0].txP50)
            } finally {
                migratedDb.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }
}
