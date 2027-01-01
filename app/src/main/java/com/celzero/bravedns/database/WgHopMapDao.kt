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

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.celzero.bravedns.rpnproxy.RpnHopManager.ID_RPN
import com.celzero.bravedns.service.ProxyManager.ID_WG_BASE

@Dao
interface WgHopMapDao {

    @Update fun update(map: WgHopMap)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(maps: List<WgHopMap>): LongArray

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(map: WgHopMap): Long

    @Delete fun delete(map: WgHopMap)

    @Query("delete from WgHopMap where id = :id") fun deleteById(id: Int)

    @Query("delete from WgHopMap where src = :src and hop = :hop") fun deleteBySrcAndHop(src: String, hop: String): Int

    @Query("delete from WgHopMap where src = :proxyId or hop = :proxyId") fun deleteBySrcOrHop(proxyId: String)

    @Query("select * from WgHopMap where src = :src") fun getBySrc(src: String): WgHopMap?

    @Query("select * from WgHopMap where src like '$ID_WG_BASE%' and src not like '$ID_RPN%'") fun getAllWgs(): List<WgHopMap>

    @Query("select * from WgHopMap where src like '$ID_RPN%'") fun getAllRpn(): List<WgHopMap>

    @Query("select * from WgHopMap") fun getAll(): List<WgHopMap>

    @Query("delete from WgHopMap where (src like '$ID_WG_BASE%' and src not like '$ID_RPN%') or (hop like '$ID_WG_BASE%' and hop not like '$ID_RPN%')")
    fun deleteAllWgMappings()

    @Query("delete from WgHopMap") fun deleteAll()
}
