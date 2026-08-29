package com.zenmax.vpn.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ServerDao {

    // ── Observe (Flow) ──────────────────────────────────────────

    @Query("SELECT * FROM servers ORDER BY latencyMs ASC, name ASC")
    fun observeAll(): Flow<List<Server>>

    @Query("SELECT * FROM servers WHERE profileId = :profileId ORDER BY latencyMs ASC, name ASC")
    fun observeByProfile(profileId: Long): Flow<List<Server>>

    @Query("SELECT * FROM servers WHERE isSelected = 1 LIMIT 1")
    fun observeSelected(): Flow<Server?>

    // ── One-shot queries ────────────────────────────────────────

    @Query("SELECT * FROM servers ORDER BY latencyMs ASC")
    suspend fun getAll(): List<Server>

    @Query("SELECT * FROM servers WHERE profileId = :profileId ORDER BY latencyMs ASC")
    suspend fun getByProfile(profileId: Long): List<Server>

    @Query("SELECT * FROM servers WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): Server?

    @Query("SELECT * FROM servers WHERE isSelected = 1 LIMIT 1")
    suspend fun getSelected(): Server?

    @Query("SELECT COUNT(*) FROM servers WHERE profileId = :profileId")
    suspend fun countByProfile(profileId: Long): Int

    // ── Mutations ───────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(server: Server): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(servers: List<Server>): List<Long>

    @Update
    suspend fun update(server: Server)

    @Delete
    suspend fun delete(server: Server)

    @Query("DELETE FROM servers WHERE profileId = :profileId")
    suspend fun deleteByProfile(profileId: Long)

    @Query("DELETE FROM servers")
    suspend fun clearAll()

    @Query("DELETE FROM servers WHERE profileId = :profileId")
    suspend fun deleteByProfileId(profileId: Long)

    // ── Latency / selection ─────────────────────────────────────

    @Query("UPDATE servers SET latencyMs = :latency, latencyTestedAt = :testedAt WHERE id = :id")
    suspend fun updateLatency(id: Long, latency: Int, testedAt: Long)

    @Query("UPDATE servers SET isSelected = 0")
    suspend fun clearSelection()

    @Query("UPDATE servers SET isSelected = CASE WHEN id = :id THEN 1 ELSE 0 END")
    suspend fun selectById(id: Long)

    @Query("SELECT * FROM servers ORDER BY latencyMs ASC LIMIT 1")
    suspend fun getFastest(): Server?

    @Query("SELECT * FROM servers WHERE latencyMs > 0 ORDER BY latencyMs ASC LIMIT 1")
    suspend fun getFastestReachable(): Server?
}
