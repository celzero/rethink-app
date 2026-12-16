/*
 * Copyright 2023 RethinkDNS and its authors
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

import com.celzero.bravedns.util.Logger
import com.celzero.bravedns.util.Logger.LOG_TAG_APP_DB
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.SQLException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteTransactionListener
import android.os.CancellationSignal
import android.util.Pair
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.celzero.bravedns.service.EventLogger
import com.celzero.bravedns.util.Constants.Companion.EMPTY_PACKAGE_NAME
import org.koin.core.context.GlobalContext
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Database(
    entities = [
        ConnectionTracker::class,
        DnsLog::class,
        RethinkLog::class,
        IpInfo::class,
        Event::class,
        TrafficStatsBucket::class,
        RemoteServiceLog::class
    ],
    version = 18,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class LogDatabase : RoomDatabase() {

    companion object {
        const val LOGS_DATABASE_NAME = "rethink_logs.db"
        const val SCHEMA_VERSION = 18
        private const val PRAGMA = "pragma wal_checkpoint(full)"
        // cap the WAL file size (32MB). This is the high-volume database (connection and
        // DNS logs); without a limit, the -wal file stays at its high-water mark forever
        // after a large transaction (e.g. a bulk log purge), since SQLite reuses WAL
        // space after a checkpoint but never shrinks the file on its own.
        private const val JOURNAL_SIZE_LIMIT_BYTES = 32 * 1024 * 1024

        @Volatile
        internal var eventLoggerProvider: () -> EventLogger? = {
            runCatching { GlobalContext.getOrNull()?.getOrNull<EventLogger>() }.getOrNull()
        }

        private fun logRecoveryEvent(reason: String, details: String) {
            runCatching {
                eventLoggerProvider()?.log(
                    type = EventType.SYSTEM_EVENT,
                    severity = Severity.HIGH,
                    message = "Log database recovered",
                    source = EventSource.SYSTEM,
                    userAction = false,
                    details = "$reason: $details"
                )
            }.onFailure {
                Logger.w(LOG_TAG_APP_DB, "err logging db recovery event: ${it.message}")
            }
        }

        private fun isClosedDbError(error: IllegalStateException): Boolean {
            val combined = buildString {
                append(error.message.orEmpty())
                error.cause?.message?.let { append('\n').append(it) }
            }
            return combined.contains("already-closed", ignoreCase = true) ||
                combined.contains("connection pool has been closed", ignoreCase = true) ||
                combined.contains("database not open", ignoreCase = true) ||
                combined.contains("is not open", ignoreCase = true) ||
                combined.contains("connection is closed", ignoreCase = true)
        }

        // setJournalMode() is added as part of issue #344
        // modified the journal mode from TRUNCATE to AUTOMATIC.
        // The actual value will be TRUNCATE when the it is a low-RAM device.
        // Otherwise, WRITE_AHEAD_LOGGING will be used.
        // https://developer.android.com/reference/android/arch/persistence/room/RoomDatabase.JournalMode#automatic
        @Suppress("DEPRECATION")
        fun buildDatabase(context: Context): LogDatabase {
            val appContext = context.applicationContext
            // Return the RoomDatabase lazily without opening SQLite or querying
            // PackageManager on the caller's thread (Koin initializes this on the
            // main thread). Schema-mismatch / corruption recovery happens inside
            // SelfHealingOpenHelper when the first background query opens the DB.
            return newBuilder(appContext)
        }

        private fun newBuilder(context: Context): LogDatabase {
            var dbRef: LogDatabase? = null
            val helperFactory = SelfHealingOpenHelperFactory(context, LOGS_DATABASE_NAME) {
                dbRef?.let { resyncInvalidationTrackerAfterRecovery(it) }
            }
            return baseBuilder(context, LOGS_DATABASE_NAME)
                .openHelperFactory(helperFactory)
                .fallbackToDestructiveMigration(false) // recreate the database if no migration is found
                .build()
                .also { dbRef = it }
        }

        private fun resyncInvalidationTrackerAfterRecovery(db: LogDatabase) {
            runCatching {
                val tracker = db.invalidationTracker
                val implField = tracker.javaClass.getDeclaredField("implementation").apply {
                    isAccessible = true
                }
                val impl = implField.get(tracker)
                val resetMethod = impl.javaClass.methods.firstOrNull {
                    it.name.startsWith("resetSync") && it.parameterCount == 0
                }
                resetMethod?.invoke(impl)
                tracker.refreshAsync()
                val notifyMethod = tracker.javaClass.methods.firstOrNull {
                    it.name.startsWith("notifyObserversByTableNames") && it.parameterCount == 1
                }
                if (notifyMethod != null) {
                    val tablesField = tracker.javaClass.getDeclaredField("tableNames").apply {
                        isAccessible = true
                    }
                    val names = (tablesField.get(tracker) as? Array<*>)
                        ?.filterIsInstance<String>()
                        ?.toSet()
                        ?: emptySet()
                    if (names.isNotEmpty()) {
                        notifyMethod.invoke(tracker, names)
                    }
                }
            }.onFailure {
                Logger.w(LOG_TAG_APP_DB, "err resyncing log db invalidation tracker: ${it.message}")
            }
        }

        // see AppDatabase#restoreProbeBuilder()
        // Intentionally omits SelfHealingOpenHelperFactory so backup/restore validation
        // fails fast on corrupt or schema-mismatched probe databases.
        internal fun restoreProbeBuilder(context: Context, name: String): LogDatabase =
            baseBuilder(context, name).build()

        private fun baseBuilder(
            context: Context,
            name: String
        ): RoomDatabase.Builder<LogDatabase> =
            Room.databaseBuilder(
                context,
                LogDatabase::class.java,
                name
            )
                .setJournalMode(JournalMode.AUTOMATIC)
                .addCallback(createRoomCallback())
                .addMigrations(MIGRATION_2_3)
                .addMigrations(MIGRATION_3_4)
                .addMigrations(MIGRATION_4_5)
                .addMigrations(MIGRATION_5_6)
                .addMigrations(MIGRATION_6_7)
                .addMigrations(MIGRATION_7_8)
                .addMigrations(Migration_8_9)
                .addMigrations(Migration_9_10)
                .addMigrations(MIGRATION_10_11)
                .addMigrations(MIGRATION_11_12)
                .addMigrations(MIGRATION_12_13)
                .addMigrations(MIGRATION_13_14)
                .addMigrations(MIGRATION_14_15)
                .addMigrations(MIGRATION_15_16)
                .addMigrations(MIGRATION_16_17)
                .addMigrations(MIGRATION_17_18)

        private fun createRoomCallback(): Callback =
            object : Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    setJournalSizeLimit(db)
                }
            }

        private class SelfHealingOpenHelperFactory(
            private val appContext: Context,
            private val dbName: String,
            private val delegateFactory: SupportSQLiteOpenHelper.Factory =
                FrameworkSQLiteOpenHelperFactory(),
            private val onDatabaseRecovered: () -> Unit = {}
        ) : SupportSQLiteOpenHelper.Factory {
            override fun create(
                configuration: SupportSQLiteOpenHelper.Configuration
            ): SupportSQLiteOpenHelper {
                var helperRef: SelfHealingOpenHelper? = null
                val originalCallback = configuration.callback
                val wrappedCallback =
                    object : SupportSQLiteOpenHelper.Callback(originalCallback.version) {
                        override fun onConfigure(db: SupportSQLiteDatabase) {
                            originalCallback.onConfigure(db)
                        }

                        override fun onCreate(db: SupportSQLiteDatabase) {
                            originalCallback.onCreate(db)
                        }

                        override fun onUpgrade(
                            db: SupportSQLiteDatabase,
                            oldVersion: Int,
                            newVersion: Int
                        ) {
                            originalCallback.onUpgrade(db, oldVersion, newVersion)
                        }

                        override fun onDowngrade(
                            db: SupportSQLiteDatabase,
                            oldVersion: Int,
                            newVersion: Int
                        ) {
                            originalCallback.onDowngrade(db, oldVersion, newVersion)
                        }

                        override fun onOpen(db: SupportSQLiteDatabase) {
                            originalCallback.onOpen(db)
                        }

                        override fun onCorruption(db: SupportSQLiteDatabase) {
                            val path = runCatching { db.path }.getOrNull()
                            originalCallback.onCorruption(db)
                            helperRef?.onCorruptionDetected(path)
                        }
                    }
                val wrappedConfig = SupportSQLiteOpenHelper.Configuration
                    .builder(configuration.context)
                    .name(configuration.name)
                    .callback(wrappedCallback)
                    .noBackupDirectory(configuration.useNoBackupDirectory)
                    .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                    .build()
                val helper = SelfHealingOpenHelper(
                    appContext = appContext,
                    dbName = dbName,
                    initialDelegate = delegateFactory.create(wrappedConfig),
                    recreateDelegate = { delegateFactory.create(wrappedConfig) },
                    onDatabaseRecovered = onDatabaseRecovered
                )
                helperRef = helper
                return helper
            }
        }

        private class SelfHealingOpenHelper(
            private val appContext: Context,
            private val dbName: String,
            initialDelegate: SupportSQLiteOpenHelper,
            private val recreateDelegate: () -> SupportSQLiteOpenHelper,
            private val onDatabaseRecovered: () -> Unit = {}
        ) : SupportSQLiteOpenHelper {
            private val lock = ReentrantLock()
            @Volatile private var initialized: Boolean = false
            @Volatile private var explicitlyClosed: Boolean = false
            @Volatile private var wasOpenedOnce: Boolean = false
            @Volatile private var currentDb: SupportSQLiteDatabase? = null
            @Volatile private var pendingRecoveryReason: String? = null
            @Volatile private var pendingRecoveryDetails: String? = null
            @Volatile private var delegate: SupportSQLiteOpenHelper = initialDelegate
            private var walEnabled: Boolean? = null
            private val proxyDb: SelfHealingSupportSQLiteDatabase by lazy {
                SelfHealingSupportSQLiteDatabase(this)
            }

            override val databaseName: String?
                get() = delegate.databaseName

            override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
                lock.withLock {
                    walEnabled = enabled
                    delegate.setWriteAheadLoggingEnabled(enabled)
                }
            }

            override val writableDatabase: SupportSQLiteDatabase
                get() {
                    if (!explicitlyClosed) {
                        resolveLiveDb(writable = true)
                    }
                    return proxyDb
                }

            override val readableDatabase: SupportSQLiteDatabase
                get() {
                    if (!explicitlyClosed) {
                        resolveLiveDb(writable = false)
                    }
                    return proxyDb
                }

            override fun close() {
                lock.withLock {
                    explicitlyClosed = true
                    initialized = false
                    currentDb = null
                    pendingRecoveryReason = null
                    pendingRecoveryDetails = null
                    delegate.close()
                }
            }

            fun isExplicitlyClosed(): Boolean = explicitlyClosed

            fun wasOpenedOnce(): Boolean = wasOpenedOnce

            fun currentLiveDb(): SupportSQLiteDatabase? = currentDb

            fun onCorruptionDetected(path: String?) {
                val target = path ?: dbName
                Logger.w(
                    LOG_TAG_APP_DB,
                    "Runtime corruption detected on log database ($target); scheduling self-heal"
                )
                lock.withLock {
                    if (explicitlyClosed) return@withLock
                    initialized = false
                    currentDb = null
                    pendingRecoveryReason = "Runtime corruption"
                    pendingRecoveryDetails = "Corruption reported on $target"
                }
            }

            fun invalidateIfClosed(failedDb: SupportSQLiteDatabase?, reason: String) {
                lock.withLock {
                    if (explicitlyClosed) return@withLock
                    val live = currentDb
                    if (failedDb == null || live == null || live === failedDb || !live.isOpen) {
                        initialized = false
                        currentDb = null
                        if (pendingRecoveryReason == null) {
                            pendingRecoveryReason = "Closed log database"
                            pendingRecoveryDetails = reason
                        }
                    }
                }
            }

            fun resolveLiveDb(writable: Boolean = true): SupportSQLiteDatabase {
                if (explicitlyClosed) {
                    throw IllegalStateException("attempt to re-open an already-closed object: $dbName")
                }
                val existing = currentDb
                if (existing != null && existing.isOpen && pendingRecoveryReason == null) {
                    return existing
                }

                var eventReason: String? = null
                var eventDetails: String? = null
                var notifyObserverResync = false
                val db = lock.withLock {
                    if (explicitlyClosed) {
                        throw IllegalStateException(
                            "attempt to re-open an already-closed object: $dbName"
                        )
                    }
                    val live = currentDb
                    if (live != null && live.isOpen) {
                        eventReason = pendingRecoveryReason
                        eventDetails = pendingRecoveryDetails
                        pendingRecoveryReason = null
                        pendingRecoveryDetails = null
                        return@withLock live
                    }

                    val hadPriorOpen = wasOpenedOnce
                    val openedDb =
                        if (wasOpenedOnce && (!initialized || (live != null && !live.isOpen))) {
                            eventReason = pendingRecoveryReason ?: "Closed log database"
                            eventDetails =
                                pendingRecoveryDetails ?: "Log database closed unexpectedly while active"
                            pendingRecoveryReason = null
                            pendingRecoveryDetails = null
                            notifyObserverResync = true
                            recreateAndOpen(writable)
                        } else {
                            openWithFallback(writable) { reason, details ->
                                eventReason = pendingRecoveryReason ?: reason
                                eventDetails = pendingRecoveryDetails ?: details
                                pendingRecoveryReason = null
                                pendingRecoveryDetails = null
                                if (hadPriorOpen) {
                                    notifyObserverResync = true
                                }
                            }
                        }
                    if (eventReason == null && pendingRecoveryReason != null) {
                        eventReason = pendingRecoveryReason
                        eventDetails = pendingRecoveryDetails
                        pendingRecoveryReason = null
                        pendingRecoveryDetails = null
                    }
                    currentDb = openedDb
                    wasOpenedOnce = true
                    initialized = true
                    openedDb
                }

                if (notifyObserverResync) {
                    onDatabaseRecovered()
                }
                eventReason?.let { logRecoveryEvent(it, eventDetails.orEmpty()) }
                return db
            }

            private fun openFromDelegate(
                helper: SupportSQLiteOpenHelper,
                writable: Boolean
            ): SupportSQLiteDatabase = if (writable) helper.writableDatabase else helper.readableDatabase

            private fun openWithFallback(
                writable: Boolean,
                onRecovered: (reason: String, details: String) -> Unit
            ): SupportSQLiteDatabase {
                return try {
                    val db = openFromDelegate(delegate, writable)
                    if (!db.isOpen) {
                        val details = "Delegate returned closed database"
                        onRecovered("Closed log database", details)
                        recoverAndOpen(
                            reason = "Closed log database",
                            details = details,
                            writable = writable,
                            deleteExisting = false
                        )
                    } else {
                        db
                    }
                } catch (e: IllegalStateException) {
                    if (isRecoverableRoomOpenError(e) || (wasOpenedOnce && isClosedDbError(e))) {
                        val schemaMismatch = isRecoverableRoomOpenError(e)
                        val reason = if (schemaMismatch) "Schema mismatch" else "Closed log database"
                        val details = e.message.orEmpty()
                        onRecovered(reason, details)
                        recoverAndOpen(
                            reason = reason,
                            details = details,
                            writable = writable,
                            deleteExisting = schemaMismatch
                        )
                    } else {
                        throw e
                    }
                } catch (e: SQLiteDatabaseCorruptException) {
                    val details = e.message.orEmpty()
                    onRecovered("Corrupt log database", details)
                    recoverAndOpen(
                        reason = "Corrupt log database",
                        details = details,
                        writable = writable,
                        deleteExisting = true
                    )
                }
            }

            private fun recreateAndOpen(writable: Boolean): SupportSQLiteDatabase {
                runCatching { delegate.close() }
                val fresh = recreateDelegate()
                walEnabled?.let { fresh.setWriteAheadLoggingEnabled(it) }
                delegate = fresh
                return try {
                    val db = openFromDelegate(fresh, writable)
                    if (!db.isOpen) {
                        recoverAndOpen(
                            reason = "Corrupt log database",
                            details = "Recreated delegate returned closed database",
                            writable = writable,
                            deleteExisting = true
                        )
                    } else {
                        db
                    }
                } catch (e: IllegalStateException) {
                    if (isRecoverableRoomOpenError(e) || isClosedDbError(e)) {
                        recoverAndOpen(
                            reason = "Schema mismatch",
                            details = e.message.orEmpty(),
                            writable = writable,
                            deleteExisting = true
                        )
                    } else {
                        throw e
                    }
                } catch (e: SQLiteDatabaseCorruptException) {
                    recoverAndOpen(
                        reason = "Corrupt log database",
                        details = e.message.orEmpty(),
                        writable = writable,
                        deleteExisting = true
                    )
                }
            }

            private fun isRecoverableRoomOpenError(error: IllegalStateException): Boolean {
                val combined = buildString {
                    append(error.message.orEmpty())
                    error.cause?.message?.let { append('\n').append(it) }
                }
                return combined.contains("Room cannot verify the data integrity", ignoreCase = true) ||
                    combined.contains("A migration from", ignoreCase = true) ||
                    combined.contains("Migration didn't properly handle", ignoreCase = true) ||
                    combined.contains("Pre-packaged database", ignoreCase = true) ||
                    (combined.contains("expected:", ignoreCase = true) &&
                        combined.contains("found:", ignoreCase = true))
            }

            private fun recoverAndOpen(
                reason: String,
                details: String,
                writable: Boolean,
                deleteExisting: Boolean
            ): SupportSQLiteDatabase {
                Logger.w(LOG_TAG_APP_DB, "$reason; recreating log database: $details")
                runCatching { delegate.close() }
                if (deleteExisting) {
                    // deleteDatabase() also removes the wal/shm/journal files
                    appContext.deleteDatabase(dbName)
                }
                val fresh = recreateDelegate()
                walEnabled?.let { fresh.setWriteAheadLoggingEnabled(it) }
                delegate = fresh
                return try {
                    openFromDelegate(fresh, writable)
                } catch (e: SQLiteDatabaseCorruptException) {
                    if (!deleteExisting) {
                        runCatching { fresh.close() }
                        appContext.deleteDatabase(dbName)
                        val retryFresh = recreateDelegate()
                        walEnabled?.let { retryFresh.setWriteAheadLoggingEnabled(it) }
                        delegate = retryFresh
                        openFromDelegate(retryFresh, writable)
                    } else {
                        throw e
                    }
                }
            }
        }

        private class SelfHealingSupportSQLiteDatabase(
            private val helper: SelfHealingOpenHelper
        ) : SupportSQLiteDatabase {

            private class TxState(val db: SupportSQLiteDatabase, var depth: Int)

            private val activeTx = ThreadLocal<TxState?>()

            private inline fun <T> withClosedDbRetry(block: (SupportSQLiteDatabase) -> T): T {
                val tx = activeTx.get()
                if (tx != null) {
                    val txDb = tx.db
                    if (!txDb.isOpen) {
                        helper.invalidateIfClosed(txDb, "Database closed during transaction")
                        throw SQLiteException("Log database closed during transaction")
                    }
                    return try {
                        block(txDb)
                    } catch (e: IllegalStateException) {
                        if (!helper.isExplicitlyClosed() && isClosedDbError(e)) {
                            helper.invalidateIfClosed(
                                txDb,
                                e.message ?: "Database closed during transaction"
                            )
                            throw SQLiteException("Log database closed during transaction", e)
                        }
                        throw e
                    } catch (e: SQLiteDatabaseCorruptException) {
                        if (!helper.isExplicitlyClosed()) {
                            helper.invalidateIfClosed(
                                txDb,
                                e.message ?: "Database corrupt during transaction"
                            )
                        }
                        throw e
                    }
                }

                var lastError: Throwable? = null
                for (attempt in 0..1) {
                    val db = helper.resolveLiveDb()
                    try {
                        return block(db)
                    } catch (e: IllegalStateException) {
                        if (attempt == 0 && !helper.isExplicitlyClosed() && isClosedDbError(e)) {
                            helper.invalidateIfClosed(db, e.message ?: "Closed log database")
                            lastError = e
                            continue
                        }
                        throw e
                    } catch (e: SQLiteDatabaseCorruptException) {
                        if (attempt == 0 && !helper.isExplicitlyClosed()) {
                            helper.invalidateIfClosed(db, e.message ?: "Corrupt log database")
                            lastError = e
                            continue
                        }
                        throw e
                    }
                }
                throw lastError ?: IllegalStateException("Failed to execute on log database")
            }

            private inline fun startTransaction(begin: (SupportSQLiteDatabase) -> Unit) {
                val existingTx = activeTx.get()
                if (existingTx != null) {
                    val txDb = existingTx.db
                    if (!txDb.isOpen) {
                        helper.invalidateIfClosed(txDb, "Database closed before nested transaction")
                        throw SQLiteException("Log database closed during transaction")
                    }
                    try {
                        begin(txDb)
                        existingTx.depth += 1
                        return
                    } catch (e: IllegalStateException) {
                        if (!helper.isExplicitlyClosed() && isClosedDbError(e)) {
                            helper.invalidateIfClosed(
                                txDb,
                                e.message ?: "Closed before nested transaction"
                            )
                            throw SQLiteException("Log database closed during transaction", e)
                        }
                        throw e
                    }
                }

                val openedDb = withClosedDbRetry { db ->
                    begin(db)
                    db
                }
                activeTx.set(TxState(openedDb, 1))
            }

            override fun compileStatement(sql: String): SupportSQLiteStatement {
                val (initialDb, initialStmt) = withClosedDbRetry { db ->
                    db to db.compileStatement(sql)
                }
                return SelfHealingSupportSQLiteStatement(sql, initialDb, initialStmt)
            }

            override fun beginTransaction() {
                startTransaction { it.beginTransaction() }
            }

            override fun beginTransactionNonExclusive() {
                startTransaction { it.beginTransactionNonExclusive() }
            }

            override fun beginTransactionReadOnly() {
                startTransaction { it.beginTransactionReadOnly() }
            }

            override fun beginTransactionWithListener(
                transactionListener: SQLiteTransactionListener
            ) {
                startTransaction { it.beginTransactionWithListener(transactionListener) }
            }

            override fun beginTransactionWithListenerNonExclusive(
                transactionListener: SQLiteTransactionListener
            ) {
                startTransaction { it.beginTransactionWithListenerNonExclusive(transactionListener) }
            }

            override fun beginTransactionWithListenerReadOnly(
                transactionListener: SQLiteTransactionListener
            ) {
                startTransaction { it.beginTransactionWithListenerReadOnly(transactionListener) }
            }

            override fun endTransaction() {
                val tx = activeTx.get()
                val db = tx?.db ?: helper.currentLiveDb()
                try {
                    if (db == null || !db.isOpen) {
                        if (!helper.isExplicitlyClosed()) {
                            helper.invalidateIfClosed(db, "Database closed before endTransaction")
                            Logger.w(
                                LOG_TAG_APP_DB,
                                "Skipping endTransaction on closed log database"
                            )
                        }
                        return
                    }
                    try {
                        db.endTransaction()
                    } catch (e: IllegalStateException) {
                        if (!helper.isExplicitlyClosed() && isClosedDbError(e)) {
                            helper.invalidateIfClosed(
                                db,
                                e.message ?: "Database closed during endTransaction"
                            )
                            Logger.w(
                                LOG_TAG_APP_DB,
                                "endTransaction hit closed log database: ${e.message}"
                            )
                            return
                        }
                        throw e
                    }
                } finally {
                    if (tx != null) {
                        tx.depth -= 1
                        if (tx.depth <= 0) {
                            activeTx.remove()
                        }
                    }
                }
            }

            override fun setTransactionSuccessful() {
                val tx = activeTx.get()
                val db = tx?.db ?: helper.currentLiveDb()
                if (db == null || !db.isOpen) {
                    if (!helper.isExplicitlyClosed()) {
                        helper.invalidateIfClosed(
                            db,
                            "Database closed before setTransactionSuccessful"
                        )
                        throw SQLiteException("Log database closed during transaction")
                    }
                    throw IllegalStateException(
                        "attempt to re-open an already-closed object: ${helper.databaseName}"
                    )
                }
                try {
                    db.setTransactionSuccessful()
                } catch (e: IllegalStateException) {
                    if (!helper.isExplicitlyClosed() && isClosedDbError(e)) {
                        helper.invalidateIfClosed(
                            db,
                            e.message ?: "Closed during setTransactionSuccessful"
                        )
                        throw SQLiteException("Log database closed during transaction", e)
                    }
                    throw e
                }
            }

            override fun inTransaction(): Boolean {
                if (helper.isExplicitlyClosed()) return false
                val tx = activeTx.get()
                val db = tx?.db ?: helper.currentLiveDb() ?: return false
                if (!db.isOpen) {
                    helper.invalidateIfClosed(db, "inTransaction on closed log database")
                    return false
                }
                return try {
                    db.inTransaction()
                } catch (e: IllegalStateException) {
                    if (isClosedDbError(e)) {
                        helper.invalidateIfClosed(
                            db,
                            e.message ?: "inTransaction hit closed log database"
                        )
                        false
                    } else {
                        throw e
                    }
                }
            }

            override val isDbLockedByCurrentThread: Boolean
                get() {
                    if (helper.isExplicitlyClosed()) return false
                    val db = activeTx.get()?.db ?: helper.currentLiveDb() ?: return false
                    if (!db.isOpen) return false
                    return try {
                        db.isDbLockedByCurrentThread
                    } catch (e: IllegalStateException) {
                        if (isClosedDbError(e)) false else throw e
                    }
                }

            override fun yieldIfContendedSafely(): Boolean =
                withClosedDbRetry { it.yieldIfContendedSafely() }

            override fun yieldIfContendedSafely(sleepAfterYieldDelayMillis: Long): Boolean =
                withClosedDbRetry { it.yieldIfContendedSafely(sleepAfterYieldDelayMillis) }

            override val isExecPerConnectionSQLSupported: Boolean
                get() = withClosedDbRetry { it.isExecPerConnectionSQLSupported }

            override fun execPerConnectionSQL(sql: String, bindArgs: Array<out Any?>?) {
                withClosedDbRetry { it.execPerConnectionSQL(sql, bindArgs) }
            }

            override var version: Int
                get() = withClosedDbRetry { it.version }
                set(value) {
                    withClosedDbRetry { it.version = value }
                }

            override val maximumSize: Long
                get() = withClosedDbRetry { it.maximumSize }

            override fun setMaximumSize(numBytes: Long): Long =
                withClosedDbRetry { it.setMaximumSize(numBytes) }

            override var pageSize: Long
                get() = withClosedDbRetry { it.pageSize }
                set(value) {
                    withClosedDbRetry { it.pageSize = value }
                }

            override fun query(query: String): Cursor =
                withClosedDbRetry { it.query(query) }

            override fun query(query: String, bindArgs: Array<out Any?>): Cursor =
                withClosedDbRetry { it.query(query, bindArgs) }

            override fun query(query: SupportSQLiteQuery): Cursor =
                withClosedDbRetry { it.query(query) }

            override fun query(
                query: SupportSQLiteQuery,
                cancellationSignal: CancellationSignal?
            ): Cursor = withClosedDbRetry { it.query(query, cancellationSignal) }

            @Throws(SQLException::class)
            override fun insert(
                table: String,
                conflictAlgorithm: Int,
                values: ContentValues
            ): Long = withClosedDbRetry { it.insert(table, conflictAlgorithm, values) }

            override fun delete(
                table: String,
                whereClause: String?,
                whereArgs: Array<out Any?>?
            ): Int = withClosedDbRetry { it.delete(table, whereClause, whereArgs) }

            override fun update(
                table: String,
                conflictAlgorithm: Int,
                values: ContentValues,
                whereClause: String?,
                whereArgs: Array<out Any?>?
            ): Int = withClosedDbRetry { it.update(table, conflictAlgorithm, values, whereClause, whereArgs) }

            @Throws(SQLException::class)
            override fun execSQL(sql: String) {
                withClosedDbRetry { it.execSQL(sql) }
            }

            @Throws(SQLException::class)
            override fun execSQL(sql: String, bindArgs: Array<out Any?>) {
                withClosedDbRetry { it.execSQL(sql, bindArgs) }
            }

            override val isReadOnly: Boolean
                get() = withClosedDbRetry { it.isReadOnly }

            override val isOpen: Boolean
                get() {
                    if (helper.isExplicitlyClosed()) return false
                    val live = helper.currentLiveDb()
                    if (live != null && live.isOpen) return true
                    return helper.wasOpenedOnce()
                }

            override fun needUpgrade(newVersion: Int): Boolean =
                withClosedDbRetry { it.needUpgrade(newVersion) }

            override val path: String?
                get() = helper.currentLiveDb()?.path ?: withClosedDbRetry { it.path }

            override fun setLocale(locale: Locale) {
                withClosedDbRetry { it.setLocale(locale) }
            }

            override fun setMaxSqlCacheSize(cacheSize: Int) {
                withClosedDbRetry { it.setMaxSqlCacheSize(cacheSize) }
            }

            override fun setForeignKeyConstraintsEnabled(enabled: Boolean) {
                withClosedDbRetry { it.setForeignKeyConstraintsEnabled(enabled) }
            }

            override fun enableWriteAheadLogging(): Boolean =
                withClosedDbRetry { it.enableWriteAheadLogging() }

            override fun disableWriteAheadLogging() {
                withClosedDbRetry { it.disableWriteAheadLogging() }
            }

            override val isWriteAheadLoggingEnabled: Boolean
                get() = withClosedDbRetry { it.isWriteAheadLoggingEnabled }

            override val attachedDbs: List<Pair<String, String>>?
                get() = withClosedDbRetry { it.attachedDbs }

            override val isDatabaseIntegrityOk: Boolean
                get() = withClosedDbRetry { it.isDatabaseIntegrityOk }

            override fun close() {
                activeTx.remove()
                helper.close()
            }

            private inner class SelfHealingSupportSQLiteStatement(
                private val sql: String,
                private var boundDb: SupportSQLiteDatabase,
                private var delegateStmt: SupportSQLiteStatement
            ) : SupportSQLiteStatement {

                private val bindings = mutableMapOf<Int, Any>()
                private var closed: Boolean = false

                private inline fun <T> executeWithRetry(
                    op: (SupportSQLiteStatement) -> T
                ): T {
                    if (closed) {
                        throw IllegalStateException("attempt to re-open an already-closed object: $sql")
                    }
                    val inTx = activeTx.get() != null
                    return try {
                        op(delegateStmt)
                    } catch (e: IllegalStateException) {
                        if (helper.isExplicitlyClosed() || !isClosedDbError(e)) throw e
                        helper.invalidateIfClosed(boundDb, e.message ?: "Closed statement db")
                        if (inTx) {
                            throw SQLiteException("Log database closed during transaction", e)
                        }
                        reprepareAndExecute(op)
                    } catch (e: SQLiteDatabaseCorruptException) {
                        if (helper.isExplicitlyClosed()) throw e
                        helper.invalidateIfClosed(boundDb, e.message ?: "Corrupt statement db")
                        if (inTx) throw e
                        reprepareAndExecute(op)
                    }
                }

                private inline fun <T> reprepareAndExecute(
                    op: (SupportSQLiteStatement) -> T
                ): T {
                    runCatching { delegateStmt.close() }
                    val freshDb = helper.resolveLiveDb()
                    val freshStmt = freshDb.compileStatement(sql)
                    replayBindings(freshStmt)
                    boundDb = freshDb
                    delegateStmt = freshStmt
                    return op(freshStmt)
                }

                private fun replayBindings(stmt: SupportSQLiteStatement) {
                    for ((index, value) in bindings) {
                        when (value) {
                            NULL_BINDING -> stmt.bindNull(index)
                            is Long -> stmt.bindLong(index, value)
                            is Double -> stmt.bindDouble(index, value)
                            is String -> stmt.bindString(index, value)
                            is ByteArray -> stmt.bindBlob(index, value)
                        }
                    }
                }

                override fun bindNull(index: Int) {
                    bindings[index] = NULL_BINDING
                    delegateStmt.bindNull(index)
                }

                override fun bindLong(index: Int, value: Long) {
                    bindings[index] = value
                    delegateStmt.bindLong(index, value)
                }

                override fun bindDouble(index: Int, value: Double) {
                    bindings[index] = value
                    delegateStmt.bindDouble(index, value)
                }

                override fun bindString(index: Int, value: String) {
                    bindings[index] = value
                    delegateStmt.bindString(index, value)
                }

                override fun bindBlob(index: Int, value: ByteArray) {
                    bindings[index] = value
                    delegateStmt.bindBlob(index, value)
                }

                override fun clearBindings() {
                    bindings.clear()
                    delegateStmt.clearBindings()
                }

                override fun execute() {
                    executeWithRetry { it.execute() }
                }

                override fun executeUpdateDelete(): Int =
                    executeWithRetry { it.executeUpdateDelete() }

                override fun executeInsert(): Long =
                    executeWithRetry { it.executeInsert() }

                override fun simpleQueryForLong(): Long =
                    executeWithRetry { it.simpleQueryForLong() }

                override fun simpleQueryForString(): String? =
                    executeWithRetry { it.simpleQueryForString() }

                override fun close() {
                    closed = true
                    bindings.clear()
                    runCatching { delegateStmt.close() }
                }
            }
        }

        private val NULL_BINDING = Any()

        // PRAGMA journal_size_limit sets *and* returns the new limit, i.e. it is a
        // result-returning pragma; SQLiteDatabase.execSQL() rejects such statements
        // ("Queries can be performed using SQLiteDatabase query or rawQuery methods
        // only"), so it must run through the query path with the cursor drained.
        private fun setJournalSizeLimit(db: SupportSQLiteDatabase) {
            try {
                db.query(
                    SimpleSQLiteQuery("PRAGMA journal_size_limit = $JOURNAL_SIZE_LIMIT_BYTES")
                ).use { it.moveToFirst() }
            } catch (e: Exception) {
                // non-fatal: without the limit the WAL simply keeps its high-water mark
                Logger.w(LOG_TAG_APP_DB, "err setting journal_size_limit: ${e.message}", e)
            }
        }

        private val MIGRATION_2_3: Migration =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE DnsLogs add column resolverId TEXT DEFAULT '' NOT NULL")
                }
            }

        private val MIGRATION_3_4: Migration =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker add column blocklists TEXT DEFAULT '' NOT NULL"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_DnsLogs_queryStr ON DnsLogs(queryStr)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_DnsLogs_responseIps ON DnsLogs(responseIps)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_DnsLogs_isBlocked ON DnsLogs(isBlocked)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_DnsLogs_blockLists ON DnsLogs(blockLists)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_ConnectionTracker_ipAddress ON ConnectionTracker(ipAddress)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_ConnectionTracker_appName ON ConnectionTracker(appName)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_ConnectionTracker_dnsQuery ON ConnectionTracker(dnsQuery)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_ConnectionTracker_blockedByRule ON ConnectionTracker(blockedByRule)"
                    )
                }
            }

        private val MIGRATION_4_5: Migration =
            object : Migration(4, 5) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker add column connId TEXT DEFAULT '' NOT NULL"
                    )
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker add column downloadBytes INTEGER DEFAULT 0 NOT NULL"
                    )
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker add column uploadBytes INTEGER DEFAULT 0 NOT NULL"
                    )
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker add column duration INTEGER DEFAULT 0 NOT NULL"
                    )
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker add column synack INTEGER DEFAULT 0 NOT NULL"
                    )
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker add column message TEXT DEFAULT '' NOT NULL"
                    )
                }
            }

        private val MIGRATION_5_6: Migration =
            object : Migration(5, 6) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker ADD COLUMN proxyDetails TEXT DEFAULT '' NOT NULL"
                    )
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker ADD COLUMN connType TEXT DEFAULT '' NOT NULL"
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS 'RethinkLog' ('id' INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, 'appName' TEXT DEFAULT '' NOT NULL, 'uid' INTEGER NOT NULL, 'ipAddress' TEXT DEFAULT ''  NOT NULL, 'port' INTEGER NOT NULL, 'protocol' INTEGER NOT NULL,'isBlocked' INTEGER NOT NULL, 'proxyDetails' TEXT DEFAULT '' NOT NULL, 'flag' TEXT  DEFAULT '' NOT NULL, 'dnsQuery' TEXT DEFAULT '', 'timeStamp' INTEGER NOT NULL,  'connId' TEXT DEFAULT '' NOT NULL, 'downloadBytes' INTEGER DEFAULT 0 NOT NULL, 'uploadBytes' INTEGER DEFAULT 0 NOT NULL, 'duration' INTEGER DEFAULT 0 NOT NULL, 'synack' INTEGER DEFAULT 0 NOT NULL, 'message' TEXT DEFAULT '' NOT NULL, 'connType' TEXT DEFAULT '' NOT NULL)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_RethinkLog_ipAddress ON RethinkLog(ipAddress)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_RethinkLog_appName ON RethinkLog(appName)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_RethinkLog_dnsQuery ON RethinkLog(dnsQuery)"
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_DnsLogs_time ON DnsLogs(time)")
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_ConnectionTracker_isBlocked_timeStamp ON ConnectionTracker(isBlocked, timeStamp)"
                    )
                    db.execSQL(
                        "ALTER TABLE ConnectionTracker ADD COLUMN usrId INT DEFAULT 0 NOT NULL"
                    )
                    db.execSQL(
                        "CREATE TABLE 'AlertRegistry' ('id' INTEGER NOT NULL, 'alertTitle' TEXT NOT NULL, 'alertType' TEXT NOT NULL, 'alertCount' INTEGER NOT NULL, 'alertTime' INTEGER NOT NULL, 'alertMessage' TEXT NOT NULL, 'alertCategory' TEXT NOT NULL, 'alertSeverity' TEXT NOT NULL, 'alertActions' TEXT NOT NULL, 'alertStatus' TEXT NOT NULL, 'alertSolution' TEXT NOT NULL, 'isRead' INTEGER NOT NULL, isDeleted INTEGER NOT NULL, isCustom INTEGER NOT NULL, isNotified INTEGER NOT NULL, PRIMARY KEY (id))"
                    )
                    db.execSQL("ALTER TABLE DnsLogs ADD COLUMN msg TEXT DEFAULT '' NOT NULL")
                }
            }

        private val MIGRATION_6_7: Migration =
            object : Migration(6, 7) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    // add a new column upstreamBlock to DNS log table with default as false
                    db.execSQL(
                        "ALTER TABLE DnsLogs ADD COLUMN upstreamBlock INTEGER DEFAULT 0 NOT NULL"
                    )
                }
            }

        private val MIGRATION_7_8: Migration =
            object : Migration(7, 8) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    // add a new column region to DNS log table with default as empty string
                    db.execSQL(
                        "ALTER TABLE DnsLogs ADD COLUMN region TEXT DEFAULT '' NOT NULL"
                    )
                }
            }

        private val Migration_8_9: Migration = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_ConnectionTracker_connId ON ConnectionTracker(connId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_RethinkLog_connId ON RethinkLog(connId)")
            }
        }

        private val Migration_9_10: Migration = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_ConnectionTracker_proxyDetails ON ConnectionTracker(proxyDetails)")
            }
        }

        internal val MIGRATION_10_11: Migration = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE ConnectionTracker ADD COLUMN rpid TEXT DEFAULT '' NOT NULL")
                db.execSQL("ALTER TABLE RethinkLog ADD COLUMN rpid TEXT DEFAULT '' NOT NULL")

                db.execSQL("ALTER TABLE DnsLogs ADD COLUMN uid INTEGER DEFAULT -1 NOT NULL")

                // add packageName to ConnectionTracker table
                db.execSQL("ALTER TABLE ConnectionTracker ADD COLUMN packageName TEXT DEFAULT '$EMPTY_PACKAGE_NAME' NOT NULL")
                // add package name and appName to DnsLogs table
                db.execSQL("ALTER TABLE DnsLogs ADD COLUMN packageName TEXT DEFAULT '$EMPTY_PACKAGE_NAME' NOT NULL")
                db.execSQL("ALTER TABLE DnsLogs ADD COLUMN appName TEXT DEFAULT '' NOT NULL")
                db.execSQL("ALTER TABLE DnsLogs ADD COLUMN proxyId TEXT DEFAULT '' NOT NULL")
                db.execSQL("ALTER TABLE DnsLogs ADD COLUMN ttl INTEGER DEFAULT 0 NOT NULL")
                db.execSQL("CREATE TABLE IF NOT EXISTS IpInfo (ip TEXT PRIMARY KEY NOT NULL, asn TEXT NOT NULL, asName TEXT NOT NULL, asDomain TEXT NOT NULL, countryCode TEXT NOT NULL, country TEXT NOT NULL, continentCode TEXT NOT NULL, continent TEXT NOT NULL, createdTs INTEGER NOT NULL)".trimIndent())
                db.execSQL("ALTER TABLE DnsLogs ADD COLUMN isCached INTEGER DEFAULT 0 NOT NULL")
            }
        }

        private val MIGRATION_11_12: Migration = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // add column dnssecOk, dnssecValid to DnsLogs
                try {
                    db.execSQL("ALTER TABLE DnsLogs ADD COLUMN dnssecOk INTEGER NOT NULL DEFAULT 0")
                    Logger.i(LOG_TAG_APP_DB, "added dnssecOk column")
                } catch (_: Exception) {
                    Logger.i(LOG_TAG_APP_DB, "dnssecOk already exists")
                }
                try {
                    db.execSQL("ALTER TABLE DnsLogs ADD COLUMN dnssecValid INTEGER NOT NULL DEFAULT 0")
                    Logger.i(LOG_TAG_APP_DB, "added dnssecValid column")
                } catch (_: Exception) {
                    Logger.i(LOG_TAG_APP_DB, "dnssecValid already exists")
                }
            }
        }

        private val MIGRATION_12_13: Migration = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // add missing columns to RethinkLog to align with ConnectionTracker
                try {
                    db.execSQL("ALTER TABLE RethinkLog ADD COLUMN usrId INTEGER NOT NULL DEFAULT 0")
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_APP_DB, "MIGRATION_12_13: usrId may already exist: ${e.message}")
                }
                try {
                    db.execSQL("ALTER TABLE RethinkLog ADD COLUMN blockedByRule TEXT NOT NULL DEFAULT ''")
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_APP_DB, "MIGRATION_12_13: blockedByRule may already exist: ${e.message}")
                }
                try {
                    db.execSQL("ALTER TABLE RethinkLog ADD COLUMN blocklists TEXT NOT NULL DEFAULT ''")
                    Logger.i(LOG_TAG_APP_DB, "MIGRATION_12_13: added usrId, blockedByRule, blocklists columns to RethinkLog")
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_APP_DB, "MIGRATION_12_13: blocklists may already exist: ${e.message}")
                }
                try {
                    // Create Events table with all required columns
                    db.execSQL(
                        """CREATE TABLE IF NOT EXISTS Events (
                            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            timestamp INTEGER NOT NULL,
                            eventType TEXT NOT NULL,
                            severity TEXT NOT NULL,
                            message TEXT NOT NULL,
                            details TEXT,
                            source TEXT NOT NULL,
                            userAction INTEGER NOT NULL DEFAULT 0
                        )""".trimIndent()
                    )

                    // Create indices for efficient querying
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_Events_timestamp ON Events(timestamp)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_Events_eventType ON Events(eventType)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_Events_severity ON Events(severity)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_Events_source ON Events(source)")

                    Logger.i(LOG_TAG_APP_DB, "MIGRATION_12_13: created Events table with indices")
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_APP_DB, "MIGRATION_12_13: error creating Events table: ${e.message}")
                }
                try {
                    // Add blockedTarget column to DnsLogs table
                    db.execSQL("ALTER TABLE DnsLogs ADD COLUMN blockedTarget TEXT NOT NULL DEFAULT ''")
                    Logger.i(LOG_TAG_APP_DB, "MIGRATION_12_13: added blockedTarget column to DnsLogs")
                } catch (e: Exception) {
                    Logger.e(LOG_TAG_APP_DB, "MIGRATION_12_13: blockedTarget column already exists or error: ${e.message}", e)
                }
            }
        }

        private val MIGRATION_13_14: Migration =
            object : Migration(13, 14) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    try {
                        db.execSQL(
                            "ALTER TABLE DnsLogs ADD COLUMN isEch INTEGER NOT NULL DEFAULT 0"
                        )
                        Logger.i(LOG_TAG_APP_DB, "MIGRATION_13_14: added isEch to DnsLogs")
                    } catch (e: Exception) {
                        Logger.e(LOG_TAG_APP_DB, "MIGRATION_13_14: isEch already exists, ignore", e)
                    }
                }
            }

        private val MIGRATION_14_15: Migration =
            object : Migration(14, 15) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    try {
                        db.execSQL(
                            "CREATE INDEX IF NOT EXISTS index_RethinkLog_timeStamp ON RethinkLog(timeStamp DESC)"
                        )
                        Logger.i(LOG_TAG_APP_DB, "MIGRATION_14_15: added timeStamp index on RethinkLog")
                    } catch (e: Exception) {
                        Logger.e(LOG_TAG_APP_DB, "MIGRATION_14_15: index may already exist: ${e.message}", e)
                    }
                }
            }

        private val MIGRATION_15_16: Migration =
            object : Migration(15, 16) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    try {
                        db.execSQL(
                            "ALTER TABLE DnsLogs ADD COLUMN blockedReason TEXT NOT NULL DEFAULT ''"
                        )
                        Logger.i(LOG_TAG_APP_DB, "MIGRATION_15_16: added blockedReason to DnsLogs")
                    } catch (e: Exception) {
                        Logger.e(LOG_TAG_APP_DB, "MIGRATION_15_16: blockedReason already exists, ignore", e)
                    }
                }
            }

        // traffic spline chart buckets (TrafficStatsAggregator): one row per
        // epoch-aligned 10-minute bucket
        internal val MIGRATION_16_17: Migration =
            object : Migration(16, 17) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS TrafficStatsBucket (" +
                            "bucketStartMs INTEGER NOT NULL, " +
                            "txBytes INTEGER NOT NULL, " +
                            "rxBytes INTEGER NOT NULL, " +
                            "txP25 INTEGER NOT NULL, " +
                            "txP50 INTEGER NOT NULL, " +
                            "txP75 INTEGER NOT NULL, " +
                            "txP99 INTEGER NOT NULL, " +
                            "rxP25 INTEGER NOT NULL, " +
                            "rxP50 INTEGER NOT NULL, " +
                            "rxP75 INTEGER NOT NULL, " +
                            "rxP99 INTEGER NOT NULL, " +
                            "sampleCount INTEGER NOT NULL, " +
                            "updatedAt INTEGER NOT NULL, " +
                            "PRIMARY KEY(bucketStartMs))"
                    )
                }
            }

        internal val MIGRATION_17_18: Migration =
            object : Migration(17, 18) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS RemoteServiceLog (" +
                            "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "connId TEXT NOT NULL, " +
                            "serviceId TEXT NOT NULL, " +
                            "serviceType TEXT NOT NULL, " +
                            "proxyId TEXT NOT NULL, " +
                            "network TEXT NOT NULL, " +
                            "protocol INTEGER NOT NULL, " +
                            "clientIp TEXT NOT NULL, " +
                            "clientPort INTEGER NOT NULL, " +
                            "targetHost TEXT NOT NULL, " +
                            "targetPort INTEGER NOT NULL, " +
                            "isBlocked INTEGER NOT NULL, " +
                            "timeStamp INTEGER NOT NULL, " +
                            "downloadBytes INTEGER NOT NULL, " +
                            "uploadBytes INTEGER NOT NULL, " +
                            "durationMs INTEGER NOT NULL, " +
                            "message TEXT NOT NULL, " +
                            "isCompleted INTEGER NOT NULL)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_RemoteServiceLog_connId ON RemoteServiceLog(connId)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_RemoteServiceLog_serviceId ON RemoteServiceLog(serviceId)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS index_RemoteServiceLog_timeStamp ON RemoteServiceLog(timeStamp DESC)"
                    )
                }
            }

    }

    // vacuum must run BEFORE the checkpoint
    fun checkPoint() {
        logsDao().vacuum(SimpleSQLiteQuery("VACUUM"))
        logsDao().checkpoint(SimpleSQLiteQuery(PRAGMA))
    }

    abstract fun connectionTrackerDAO(): ConnectionTrackerDAO

    abstract fun rethinkConnectionLogDAO(): RethinkLogDao

    abstract fun dnsLogDAO(): DnsLogDAO

    abstract fun logsDao(): LogDatabaseRawQueryDao

    abstract fun statsSummaryDAO(): StatsSummaryDao

    abstract fun ipInfoDao(): IpInfoDAO

    abstract fun eventDao(): EventDao

    abstract fun trafficStatsDAO(): TrafficStatsDAO

    abstract fun remoteServiceLogDAO(): RemoteServiceLogDAO

    fun connectionTrackerRepository() = ConnectionTrackerRepository(connectionTrackerDAO())

    fun rethinkConnectionLogRepository() = RethinkLogRepository(rethinkConnectionLogDAO())

    fun dnsLogRepository() = DnsLogRepository(dnsLogDAO())

    fun ipInfoRepository() = IpInfoRepository(ipInfoDao())

    fun trafficStatsRepository() = TrafficStatsRepository(trafficStatsDAO())

    fun remoteServiceLogRepository() = RemoteServiceLogRepository(remoteServiceLogDAO())
}
