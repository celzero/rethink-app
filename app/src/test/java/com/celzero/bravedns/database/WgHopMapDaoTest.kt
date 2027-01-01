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
import com.celzero.bravedns.rpnproxy.RpnHopManager.ID_RPN
import com.celzero.bravedns.service.ProxyManager.ID_WG_BASE
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * In-memory Room DB tests for [WgHopMapDao] and [WgHopMapRepository] ensuring `getAllWgs()` and
 * `getAllRpn()` filter by their respective source ID prefixes (`ID_WG_BASE` and `ID_RPN`).
 */
@RunWith(AndroidJUnit4::class)
@Config(manifest = Config.NONE)
class WgHopMapDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: WgHopMapDao
    private lateinit var repository: WgHopMapRepository

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.wgHopMapDao()
        repository = WgHopMapRepository(dao)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `getAllWgs and getAllRpn filter by matching prefix`() = runBlocking {
        // Seed one WireGuard hop, one RPN hop, and one unrelated hop entry.
        val wgMap = WgHopMap(0, "${ID_WG_BASE}1", "${ID_WG_BASE}2", true, "")
        val rpnMap = WgHopMap(0, "${ID_RPN}1", "${ID_RPN}2", true, "")
        val otherMap = WgHopMap(0, "other1", "other2", true, "")
        dao.insertAll(listOf(wgMap, rpnMap, otherMap))

        val wgResults = dao.getAllWgs()
        val rpnResults = dao.getAllRpn()

        assertEquals(listOf("${ID_WG_BASE}1"), wgResults.map { it.src })
        assertEquals(listOf("${ID_RPN}1"), rpnResults.map { it.src })

        // Verify repository delegates to the matching DAO queries.
        assertEquals(wgResults, repository.getAllWgs())
        assertEquals(rpnResults, repository.getAllRpn())
    }

    @Test
    fun `getAllWgs and getAllRpn return empty when only opposite prefix exists`() = runBlocking {
        dao.insert(WgHopMap(0, "${ID_RPN}9", "${ID_RPN}10", true, ""))
        assertTrue(dao.getAllWgs().isEmpty())
        assertEquals(1, dao.getAllRpn().size)

        dao.deleteAll()

        dao.insert(WgHopMap(0, "${ID_WG_BASE}9", "${ID_WG_BASE}10", true, ""))
        assertTrue(dao.getAllRpn().isEmpty())
        assertEquals(1, dao.getAllWgs().size)
    }
}
