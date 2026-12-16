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

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface TrafficStatsDAO {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(bucket: TrafficStatsBucket)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(buckets: List<TrafficStatsBucket>)

    @Query(
        "select * from TrafficStatsBucket where bucketStartMs >= :rangeStart " +
            "and bucketStartMs < :rangeEnd order by bucketStartMs asc"
    )
    suspend fun getBuckets(rangeStart: Long, rangeEnd: Long): List<TrafficStatsBucket>

    @Query("delete from TrafficStatsBucket where bucketStartMs < :cutoffMs")
    suspend fun deleteOlderThan(cutoffMs: Long): Int
}
