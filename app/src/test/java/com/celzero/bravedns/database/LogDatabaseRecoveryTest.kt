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
import android.content.ContextWrapper
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celzero.bravedns.service.EventLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    private lateinit var defaultEventLoggerProvider: () -> EventLogger?
    private val createdEventLoggers = mutableListOf<EventLogger>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        defaultEventLoggerProvider = LogDatabase.eventLoggerProvider
        createdEventLoggers.clear()
        context.deleteDatabase(LogDatabase.LOGS_DATABASE_NAME)
        context.deleteDatabase(probeDbName)
    }

    @After
    fun tearDown() {
        LogDatabase.eventLoggerProvider = defaultEventLoggerProvider
        shutdownEventLoggers()
        context.deleteDatabase(LogDatabase.LOGS_DATABASE_NAME)
        context.deleteDatabase(probeDbName)
    }

    private fun createEventLogger(db: LogDatabase): EventLogger =
        EventLogger(db.eventDao()).also { createdEventLoggers.add(it) }

    private fun shutdownEventLoggers() {
        createdEventLoggers.forEach { logger ->
            runCatching {
                val scopeField = EventLogger::class.java.getDeclaredField("scope").apply {
                    isAccessible = true
                }
                (scopeField.get(logger) as? CoroutineScope)?.cancel()
            }
            runCatching {
                val dispField = EventLogger::class.java.getDeclaredField("dispatcher").apply {
                    isAccessible = true
                }
                (dispField.get(logger) as? ExecutorCoroutineDispatcher)?.close()
            }
        }
        createdEventLoggers.clear()
    }

    private suspend fun awaitSystemEvents(db: LogDatabase): List<Event> {
        repeat(40) {
            val events = db.eventDao().getByType(EventType.SYSTEM_EVENT, 10)
            if (events.isNotEmpty()) return events
            delay(50)
        }
        return db.eventDao().getByType(EventType.SYSTEM_EVENT, 10)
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
                assertEquals(456L, rows[0].rxBytes)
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

    @Test
    fun `explicit close stays closed`() =
        runBlocking(Dispatchers.IO) {
            val db = LogDatabase.buildDatabase(context)
            db.trafficStatsDAO().upsert(sampleBucket(1_000L))
            assertTrue(db.isOpen)
            db.close()
            assertFalse(db.isOpen)
        }

    @Test
    fun `logs schema mismatch recovery event to EventLogger without notification`() =
        runBlocking(Dispatchers.IO) {
            val seedDb = LogDatabase.buildDatabase(context)
            seedDb.openHelper.writableDatabase.execSQL(
                "UPDATE room_master_table SET identity_hash = 'mismatched_event_hash'"
            )
            seedDb.close()

            val recoveredDb = LogDatabase.buildDatabase(context)
            val eventLogger = createEventLogger(recoveredDb)
            LogDatabase.eventLoggerProvider = { eventLogger }
            try {
                recoveredDb.trafficStatsDAO().upsert(sampleBucket(1_000L))
                val events = awaitSystemEvents(recoveredDb)
                assertTrue("Expected SYSTEM_EVENT after schema mismatch recovery", events.isNotEmpty())
                val event = events.first()
                assertEquals(Severity.HIGH, event.severity)
                assertEquals(EventSource.SYSTEM, event.source)
                assertTrue(event.details.orEmpty().contains("Schema mismatch"))
            } finally {
                recoveredDb.close()
            }
        }

    @Test
    fun `recovery retries on next open when deleteDatabase fails once`() =
        runBlocking(Dispatchers.IO) {
            val seedDb = LogDatabase.buildDatabase(context)
            seedDb.openHelper.writableDatabase.execSQL(
                "UPDATE room_master_table SET identity_hash = 'mismatched_retry_hash'"
            )
            seedDb.close()

            var failNextDelete = true
            val failingContext =
                object : ContextWrapper(context) {
                    override fun getApplicationContext(): Context = this

                    override fun deleteDatabase(name: String): Boolean {
                        if (failNextDelete) {
                            failNextDelete = false
                            throw SQLiteException("Simulated delete failure")
                        }
                        return super.deleteDatabase(name)
                    }
                }

            val db = LogDatabase.buildDatabase(failingContext)
            try {
                var firstFailed = false
                try {
                    db.trafficStatsDAO().upsert(sampleBucket(1_000L))
                } catch (_: SQLiteException) {
                    firstFailed = true
                }
                assertTrue("First recovery attempt should surface delete error", firstFailed)

                val initializedField =
                    db.openHelper.javaClass.getDeclaredField("initialized").apply {
                        isAccessible = true
                    }
                assertFalse(
                    "initialized must stay false after failed recovery",
                    initializedField.getBoolean(db.openHelper)
                )

                db.trafficStatsDAO().upsert(sampleBucket(2_000L))
                assertTrue(initializedField.getBoolean(db.openHelper))
                assertEquals(
                    listOf(2_000L),
                    db.trafficStatsDAO().getBuckets(0L, Long.MAX_VALUE).map { it.bucketStartMs }
                )
            } finally {
                db.close()
            }
        }
}
