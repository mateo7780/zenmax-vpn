package com.zenmax.vpn.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ProfileDao {

    @Query("SELECT * FROM profiles ORDER BY lastUpdated DESC")
    fun observeAll(): Flow<List<Profile>>

    @Query("SELECT * FROM profiles ORDER BY lastUpdated DESC")
    suspend fun getAll(): List<Profile>

    @Query("SELECT * FROM profiles WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): Profile?

    @Query("SELECT * FROM profiles WHERE url = :url LIMIT 1")
    suspend fun getByUrl(url: String): Profile?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: Profile): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(profiles: List<Profile>): List<Long>

    @Update
    suspend fun update(profile: Profile)

    @Delete
    suspend fun delete(profile: Profile)

    @Query("DELETE FROM profiles WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM profiles")
    suspend fun clearAll()

    @Query("UPDATE profiles SET lastUpdated = :timestamp, serverCount = :count, contentHash = :hash WHERE id = :id")
    suspend fun updateSyncMeta(id: Long, timestamp: Long, count: Int, hash: String?)

    @Query("UPDATE profiles SET serverCount = :count WHERE id = :id")
    suspend fun updateServerCount(id: Long, count: Int)

    @Query("UPDATE profiles SET isEnabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)
}
