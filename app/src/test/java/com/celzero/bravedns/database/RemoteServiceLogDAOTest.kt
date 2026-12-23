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
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(manifest = Config.NONE)
class RemoteServiceLogDAOTest {

    private lateinit var db: LogDatabase
    private lateinit var dao: RemoteServiceLogDAO
    private lateinit var repo: RemoteServiceLogRepository

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, LogDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.remoteServiceLogDAO()
        repo = RemoteServiceLogRepository(dao)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun entry(
        connId: String,
        serviceId: String = "svcsocks51",
        serviceType: String = "socks5",
        proxyId: String = "win",
        targetHost: String = "example.com",
        clientIp: String = "192.168.1.42",
        timeStamp: Long = 1_700_000_000_000L,
        isCompleted: Boolean = false
    ) = RemoteServiceLog(
        connId = connId,
        serviceId = serviceId,
        serviceType = serviceType,
        proxyId = proxyId,
        network = "tcp",
        protocol = 6,
        clientIp = clientIp,
        clientPort = 54321,
        targetHost = targetHost,
        targetPort = 443,
        isBlocked = false,
        timeStamp = timeStamp,
        isCompleted = isCompleted
    )

    private suspend fun loadAll(source: PagingSource<Int, RemoteServiceLog>): List<RemoteServiceLog> {
        val result = source.load(
            PagingSource.LoadParams.Refresh(
                key = null,
                loadSize = 50,
                placeholdersEnabled = false
            )
        )
        return (result as PagingSource.LoadResult.Page).data
    }

    @Test
    fun `insert and updateSummary matches latest active row by connId without overwriting historical rows`() = runBlocking {
        dao.insert(
            entry(connId = "cid-1", timeStamp = 1_000L, isCompleted = true).copy(
                proxyId = "win-old",
                downloadBytes = 100L,
                uploadBytes = 50L,
                durationMs = 200L,
                message = "previous session",
            ),
        )
        dao.insert(entry(connId = "cid-1", timeStamp = 2_000L, isCompleted = false))

        val updated = repo.updateSummary(
            connId = "cid-1",
            serviceId = "svcsocks51",
            serviceType = "socks5",
            proxyId = "win-de",
            downloadBytes = 4096L,
            uploadBytes = 512L,
            durationMs = 1234L,
            message = "eof",
        )

        assertEquals(1, updated)
        val all = loadAll(repo.getLogs())
        assertEquals(2, all.size)

        val latest = all[0]
        assertEquals("win-de", latest.proxyId)
        assertEquals(4096L, latest.downloadBytes)
        assertEquals(512L, latest.uploadBytes)
        assertEquals(1234L, latest.durationMs)
        assertEquals("eof", latest.message)
        assertTrue(latest.isCompleted)

        val historical = all[1]
        assertEquals("win-old", historical.proxyId)
        assertEquals(100L, historical.downloadBytes)
        assertEquals(50L, historical.uploadBytes)
        assertEquals(200L, historical.durationMs)
        assertEquals("previous session", historical.message)
        assertTrue(historical.isCompleted)
    }

    @Test
    fun `active, service, and search filters return expected rows`() = runBlocking {
        dao.insert(entry(connId = "c-active", serviceId = "svcsocks51", serviceType = "socks5", targetHost = "alpha.example", isCompleted = false))
        dao.insert(entry(connId = "c-closed", serviceId = "svchttp1", serviceType = "http", targetHost = "beta.example", isCompleted = true))

        val active = loadAll(repo.getLogs(onlyActive = true))
        assertEquals(1, active.size)
        assertEquals("c-active", active[0].connId)
        assertFalse(active[0].isCompleted)

        val httpOnly = loadAll(repo.getLogs(servicePattern = "%http%"))
        assertEquals(1, httpOnly.size)
        assertEquals("c-closed", httpOnly[0].connId)

        val searched = loadAll(repo.getLogs(query = "beta"))
        assertEquals(1, searched.size)
        assertEquals("c-closed", searched[0].connId)

        val combined = loadAll(repo.getLogs(query = "alpha", onlyActive = true, servicePattern = "%socks%"))
        assertEquals(1, combined.size)
        assertEquals("c-active", combined[0].connId)
    }

    @Test
    fun `markOrphanedActiveClosed only closes incomplete rows`() = runBlocking {
        dao.insert(entry(connId = "c-open", isCompleted = false))
        dao.insert(entry(connId = "c-done", isCompleted = true).copy(message = "ok"))

        val updated = repo.markOrphanedActiveClosed("session ended")
        assertEquals(1, updated)

        val openRow = repo.getByConnId("c-open")
        val doneRow = repo.getByConnId("c-done")
        assertTrue(openRow?.isCompleted == true)
        assertEquals("session ended", openRow?.message)
        assertEquals("ok", doneRow?.message)
    }

    @Test
    fun `purgeLogsByDate removes only older entries`() = runBlocking {
        dao.insert(entry(connId = "old", timeStamp = 100L, isCompleted = true))
        dao.insert(entry(connId = "old-active", timeStamp = 100L, isCompleted = false))
        dao.insert(entry(connId = "new", timeStamp = 500L, isCompleted = true))

        repo.purgeLogsByDate(300L)

        val all = loadAll(repo.getLogs())
        assertEquals(setOf("old-active", "new"), all.map { it.connId }.toSet())
    }

    @Test
    fun `migration 17 to 18 creates RemoteServiceLog passing Room schema validation`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_rethink_logs_17_to_18.db"
        context.deleteDatabase(dbName)
        try {
            val seedDb = LogDatabase.restoreProbeBuilder(context, dbName)
            val sqlite = seedDb.openHelper.writableDatabase
            sqlite.execSQL("DROP TABLE RemoteServiceLog")
            sqlite.execSQL("PRAGMA user_version = 17")
            seedDb.close()

            val migratedDb = LogDatabase.restoreProbeBuilder(context, dbName)
            try {
                assertEquals(18, migratedDb.openHelper.writableDatabase.version)
                migratedDb.remoteServiceLogDAO().insert(entry(connId = "migrated-cid"))
                val stored = migratedDb.remoteServiceLogDAO().getByConnId("migrated-cid")
                assertNotNull(stored)
                assertEquals("example.com", stored?.targetHost)
            } finally {
                migratedDb.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }
}
