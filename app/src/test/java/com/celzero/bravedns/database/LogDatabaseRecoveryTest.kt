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
import android.database.sqlite.SQLiteException
import android.os.Looper
import androidx.lifecycle.Observer
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.celzero.bravedns.service.EventLogger
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.robolectric.Shadows
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    private fun extractLiveSupportDb(openHelper: SupportSQLiteOpenHelper): SupportSQLiteDatabase {
        val field = openHelper.javaClass.getDeclaredField("currentDb")
        field.isAccessible = true
        return field.get(openHelper) as SupportSQLiteDatabase
    }

    private fun invokeOnCorruptionDetected(openHelper: SupportSQLiteOpenHelper, path: String?) {
        val method = openHelper.javaClass.getDeclaredMethod("onCorruptionDetected", String::class.java)
        method.isAccessible = true
        method.invoke(openHelper, path)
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
    fun `recovers transparently after runtime database closure while Room connection is cached`() =
        runBlocking(Dispatchers.IO) {
            val db = LogDatabase.buildDatabase(context)
            val eventLogger = createEventLogger(db)
            LogDatabase.eventLoggerProvider = { eventLogger }
            try {
                db.trafficStatsDAO().upsert(sampleBucket(1_000L))
                assertEquals(1, db.trafficStatsDAO().getBuckets(0L, Long.MAX_VALUE).size)

                // Simulate runtime onCorruption closing and deleting the active SQLite handle
                // while Room's PassthroughConnectionPool still caches the SupportSQLiteConnection.
                val liveDb = extractLiveSupportDb(db.openHelper)
                val dbPath = liveDb.path
                liveDb.close()
                context.deleteDatabase(LogDatabase.LOGS_DATABASE_NAME)
                invokeOnCorruptionDetected(db.openHelper, dbPath)

                db.trafficStatsDAO().upsert(sampleBucket(2_000L))
                db.withTransaction {
                    db.trafficStatsDAO().upsert(sampleBucket(3_000L))
                }
                db.invalidationTracker.refreshAsync()

                val rows = db.trafficStatsDAO().getBuckets(0L, Long.MAX_VALUE)
                assertEquals(listOf(2_000L, 3_000L), rows.map { it.bucketStartMs })
                assertTrue(db.isOpen)

                val events = awaitSystemEvents(db)
                assertTrue("Expected SYSTEM_EVENT after runtime DB recovery", events.isNotEmpty())
                val event = events.first()
                assertEquals(Severity.HIGH, event.severity)
                assertEquals(EventSource.SYSTEM, event.source)
                assertEquals("Log database recovered", event.message)
                assertTrue(event.details.orEmpty().contains("Runtime corruption"))
            } finally {
                db.close()
            }
        }

    @Test
    fun `recovers after unexpected raw database close without losing intact database`() =
        runBlocking(Dispatchers.IO) {
            val db = LogDatabase.buildDatabase(context)
            val eventLogger = createEventLogger(db)
            LogDatabase.eventLoggerProvider = { eventLogger }
            try {
                db.trafficStatsDAO().upsert(sampleBucket(1_000L))
                assertEquals(1, db.trafficStatsDAO().getBuckets(0L, Long.MAX_VALUE).size)
                val liveDb = extractLiveSupportDb(db.openHelper)
                liveDb.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
                liveDb.close()

                db.trafficStatsDAO().upsert(sampleBucket(2_000L))
                val rows = db.trafficStatsDAO().getBuckets(0L, Long.MAX_VALUE)
                assertEquals(listOf(1_000L, 2_000L), rows.map { it.bucketStartMs })
                assertTrue(db.isOpen)

                val events = awaitSystemEvents(db)
                assertTrue("Expected SYSTEM_EVENT after raw DB close recovery", events.isNotEmpty())
                val event = events.first()
                assertEquals(Severity.HIGH, event.severity)
                assertEquals(EventSource.SYSTEM, event.source)
            } finally {
                db.close()
            }
        }

    @Test
    fun `handles mid-transaction closure cleanly and recovers on next operation`() =
        runBlocking(Dispatchers.IO) {
            val db = LogDatabase.buildDatabase(context)
            try {
                db.trafficStatsDAO().upsert(sampleBucket(1_000L))

                var caught: Throwable? = null
                try {
                    db.withTransaction {
                        val liveDb = extractLiveSupportDb(db.openHelper)
                        val dbPath = liveDb.path
                        liveDb.close()
                        context.deleteDatabase(LogDatabase.LOGS_DATABASE_NAME)
                        invokeOnCorruptionDetected(db.openHelper, dbPath)
                        db.trafficStatsDAO().upsert(sampleBucket(2_000L))
                    }
                    fail("Transaction whose DB closed mid-flight must abort instead of committing partial work")
                } catch (t: Throwable) {
                    caught = t
                }

                assertNotNull(caught)
                assertTrue(
                    "Mid-transaction failure should surface as SQLiteException, got: ${caught?.javaClass?.name}: ${caught?.message}",
                    caught is SQLiteException
                )

                // The very next operation on the same LogDatabase singleton must succeed cleanly.
                db.trafficStatsDAO().upsert(sampleBucket(3_000L))
                val rows = db.trafficStatsDAO().getBuckets(0L, Long.MAX_VALUE)
                assertEquals(listOf(3_000L), rows.map { it.bucketStartMs })
            } finally {
                db.close()
            }
        }

    @Test
    fun `explicit close stays closed and does not auto-reopen`() =
        runBlocking(Dispatchers.IO) {
            val db = LogDatabase.buildDatabase(context)
            db.trafficStatsDAO().upsert(sampleBucket(1_000L))
            db.close()

            assertFalse(db.isOpen)
            assertFalse(db.openHelper.writableDatabase.isOpen)
            try {
                db.openHelper.writableDatabase.query("SELECT 1").close()
                fail("Explicitly closed LogDatabase must not auto-reopen on subsequent queries")
            } catch (e: IllegalStateException) {
                assertTrue(e.message.orEmpty().contains("already-closed"))
            }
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
    fun `active LiveData observer receives updates after runtime database recovery`() = runBlocking {
        val db = LogDatabase.buildDatabase(context)
        val eventLogger = createEventLogger(db)
        LogDatabase.eventLoggerProvider = { eventLogger }
        val observedCounts = CopyOnWriteArrayList<Long>()
        val observer = Observer<Long> { count -> observedCounts.add(count) }
        val logsCountLiveData = db.remoteServiceLogDAO().logsCount()
        logsCountLiveData.observeForever(observer)

        suspend fun awaitObservedCount(expected: Long) {
            repeat(100) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                if (observedCounts.lastOrNull() == expected) return
                delay(20L)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                "Expected LiveData logsCount to reach $expected (observed=$observedCounts)",
                expected,
                observedCounts.lastOrNull()
            )
        }

        try {
            awaitObservedCount(0L)

            withContext(Dispatchers.IO) {
                val liveDb = extractLiveSupportDb(db.openHelper)
                val dbPath = liveDb.path
                liveDb.close()
                context.deleteDatabase(LogDatabase.LOGS_DATABASE_NAME)
                invokeOnCorruptionDetected(db.openHelper, dbPath)

                db.remoteServiceLogDAO().insert(
                    RemoteServiceLog(
                        connId = "svc-rec-1",
                        serviceId = "svcsocks5",
                        serviceType = "socks5",
                        proxyId = "win",
                        targetHost = "one.example.com",
                        targetPort = 443,
                        timeStamp = 1_700_000_000_000L,
                        isCompleted = false
                    )
                )
            }

            awaitObservedCount(1L)

            withContext(Dispatchers.IO) {
                db.remoteServiceLogDAO().insert(
                    RemoteServiceLog(
                        connId = "svc-rec-2",
                        serviceId = "svcsocks5",
                        serviceType = "socks5",
                        proxyId = "win",
                        targetHost = "two.example.com",
                        targetPort = 443,
                        timeStamp = 1_700_000_001_000L,
                        isCompleted = false
                    )
                )
            }

            awaitObservedCount(2L)
        } finally {
            logsCountLiveData.removeObserver(observer)
            db.close()
        }
    }
}
