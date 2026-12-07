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

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LogDatabaseMigrationTest {

    private val TEST_DB = "log-migration-test"

    @Test
    fun migrate16To17() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(TEST_DB)
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(TEST_DB)
            .callback(object : SupportSQLiteOpenHelper.Callback(16) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    // no tables needed; the migration only creates its own
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val db = helper.writableDatabase
        assertEquals(16, db.version)

        LogDatabase.MIGRATION_16_17.migrate(db)

        val cursor = db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='TrafficStatsBucket'")
        assertTrue("TrafficStatsBucket table should exist", cursor.moveToFirst())
        cursor.close()

        val columnsCursor = db.query("PRAGMA table_info(TrafficStatsBucket)")
        val columns = mutableListOf<String>()
        while (columnsCursor.moveToNext()) {
            columns.add(columnsCursor.getString(columnsCursor.getColumnIndexOrThrow("name")))
        }
        columnsCursor.close()

        assertTrue(columns.contains("bucketStartMs"))
        assertTrue(columns.contains("txBytes"))
        assertTrue(columns.contains("rxBytes"))
        assertTrue(columns.contains("txP25"))
        assertTrue(columns.contains("txP50"))
        assertTrue(columns.contains("txP75"))
        assertTrue(columns.contains("txP99"))
        assertTrue(columns.contains("rxP25"))
        assertTrue(columns.contains("rxP50"))
        assertTrue(columns.contains("rxP75"))
        assertTrue(columns.contains("rxP99"))
        assertTrue(columns.contains("sampleCount"))
        assertTrue(columns.contains("updatedAt"))

        db.close()
        context.deleteDatabase(TEST_DB)
    }

    @Test
    fun migrate17To18() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(TEST_DB)
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(TEST_DB)
            .callback(object : SupportSQLiteOpenHelper.Callback(17) {
                override fun onCreate(db: SupportSQLiteDatabase) {}

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val db = helper.writableDatabase
        assertEquals(17, db.version)

        LogDatabase.MIGRATION_17_18.migrate(db)

        val cursor = db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='RemoteServiceLog'")
        assertTrue("RemoteServiceLog table should exist", cursor.moveToFirst())
        cursor.close()

        val columnsCursor = db.query("PRAGMA table_info(RemoteServiceLog)")
        val columns = mutableListOf<String>()
        while (columnsCursor.moveToNext()) {
            columns.add(columnsCursor.getString(columnsCursor.getColumnIndexOrThrow("name")))
        }
        columnsCursor.close()

        assertTrue(columns.contains("id"))
        assertTrue(columns.contains("connId"))
        assertTrue(columns.contains("serviceId"))
        assertTrue(columns.contains("serviceType"))
        assertTrue(columns.contains("proxyId"))
        assertTrue(columns.contains("network"))
        assertTrue(columns.contains("protocol"))
        assertTrue(columns.contains("clientIp"))
        assertTrue(columns.contains("clientPort"))
        assertTrue(columns.contains("targetHost"))
        assertTrue(columns.contains("targetPort"))
        assertTrue(columns.contains("isBlocked"))
        assertTrue(columns.contains("timeStamp"))
        assertTrue(columns.contains("downloadBytes"))
        assertTrue(columns.contains("uploadBytes"))
        assertTrue(columns.contains("durationMs"))
        assertTrue(columns.contains("message"))
        assertTrue(columns.contains("isCompleted"))

        db.close()
        context.deleteDatabase(TEST_DB)
    }
}
