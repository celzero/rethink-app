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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(manifest = Config.NONE)
class SubscriptionStatusDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SubscriptionStatusDao
    private lateinit var repo: SubscriptionStatusRepository

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.subscriptionStatusDao()
        repo = SubscriptionStatusRepository(dao)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun sub(
        token: String,
        status: Int,
        lastUpdatedTs: Long,
        accountId: String = "cid-$token",
        planId: String = "proxy-monthly"
    ): SubscriptionStatus = SubscriptionStatus().apply {
        this.accountId = accountId
        this.purchaseToken = token
        this.productId = "standard.tier"
        this.planId = planId
        this.status = status
        this.state = 1
        this.lastUpdatedTs = lastUpdatedTs
        this.billingExpiry = if (status == SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id) lastUpdatedTs else 0L
        this.accountExpiry = this.billingExpiry
    }

    @Test
    fun olderPendingRowsDoNotShadowNewerExpiredRow() = runBlocking {
        dao.upsert(sub("old-ack-pending", SubscriptionStatus.SubscriptionState.STATE_ACK_PENDING.id, 1_000L))
        dao.upsert(sub("old-purchased", SubscriptionStatus.SubscriptionState.STATE_PURCHASED.id, 1_500L))
        dao.upsert(sub("new-expired", SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id, 2_000L))

        assertNull(dao.getCurrentValidSubscription())
        val current = repo.getCurrentSubscription()
        assertNotNull(current)
        assertEquals("new-expired", current?.purchaseToken)
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id, current?.status)
    }

    @Test
    fun newerAckPendingRowWinsViaLatestFallback() = runBlocking {
        dao.upsert(sub("old-expired", SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id, 1_000L))
        dao.upsert(sub("new-ack-pending", SubscriptionStatus.SubscriptionState.STATE_ACK_PENDING.id, 2_000L))

        assertNull(dao.getCurrentValidSubscription())
        val current = repo.getCurrentSubscription()
        assertNotNull(current)
        assertEquals("new-ack-pending", current?.purchaseToken)
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_ACK_PENDING.id, current?.status)
    }

    @Test
    fun entitledRowsBeatNewerExpiredAndActiveBeatsCancelled() = runBlocking {
        val entitledStatuses = listOf(
            SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id,
            SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id,
            SubscriptionStatus.SubscriptionState.STATE_GRACE.id,
            SubscriptionStatus.SubscriptionState.STATE_ON_HOLD.id,
            SubscriptionStatus.SubscriptionState.STATE_PAUSED.id
        )

        for (status in entitledStatuses) {
            dao.deleteAll()
            dao.upsert(sub("entitled-$status", status, 1_000L))
            dao.upsert(sub("newer-expired", SubscriptionStatus.SubscriptionState.STATE_EXPIRED.id, 2_000L))

            assertEquals("entitled-$status", dao.getCurrentValidSubscription()?.purchaseToken)
            assertEquals("entitled-$status", repo.getCurrentSubscription()?.purchaseToken)
        }

        dao.deleteAll()
        dao.upsert(sub("active-older", SubscriptionStatus.SubscriptionState.STATE_ACTIVE.id, 1_000L))
        dao.upsert(sub("cancelled-newer", SubscriptionStatus.SubscriptionState.STATE_CANCELLED.id, 2_000L))

        assertEquals("active-older", dao.getCurrentValidSubscription()?.purchaseToken)
        assertEquals("active-older", repo.getCurrentSubscription()?.purchaseToken)
    }

    @Test
    fun olderAckPendingRowDoesNotShadowNewerRevokedRow() = runBlocking {
        dao.upsert(sub("old-ack-pending", SubscriptionStatus.SubscriptionState.STATE_ACK_PENDING.id, 1_000L))
        dao.upsert(sub("new-revoked", SubscriptionStatus.SubscriptionState.STATE_REVOKED.id, 2_000L))

        assertNull(dao.getCurrentValidSubscription())
        val current = repo.getCurrentSubscription()
        assertNotNull(current)
        assertEquals("new-revoked", current?.purchaseToken)
        assertEquals(SubscriptionStatus.SubscriptionState.STATE_REVOKED.id, current?.status)
    }
}
