package com.zenmax.vpn.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ServerDao {

    // ── Observe (Flow) ──────────────────────────────────────────
    // UI owns ALL server sorting (shared helpers in ServerFilter) — DAO
    // emits stable id order only, so bulk writes don't reshuffle mid-probe.

    @Query("SELECT * FROM servers ORDER BY id ASC")
    fun observeAll(): Flow<List<Server>>

    @Query("SELECT * FROM servers ORDER BY id ASC")
    fun observeAllUnsorted(): Flow<List<Server>>

    @Query("SELECT s.* FROM servers s INNER JOIN profiles p ON s.profileId = p.id WHERE p.isEnabled = 1 ORDER BY s.id ASC")
    fun observeAllEnabled(): Flow<List<Server>>

    @Query("SELECT * FROM servers WHERE profileId = :profileId ORDER BY id ASC")
    fun observeByProfile(profileId: Long): Flow<List<Server>>

    @Query("SELECT * FROM servers WHERE isSelected = 1 LIMIT 1")
    fun observeSelected(): Flow<Server?>

    // ── One-shot queries ────────────────────────────────────────

    @Query("SELECT * FROM servers ORDER BY id ASC")
    suspend fun getAll(): List<Server>

    @Query("SELECT * FROM servers WHERE profileId = :profileId ORDER BY id ASC")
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

    // A6: fastest-query family deleted (zero callers). DAO emits id order;
    // UI sorts via the ServerFilter helpers.

    // ── Live probe state ────────────────────────────────────────────

    /**
     * Batched live writes: one transaction per batch (one Flow emission),
     * never one emission per server. Chunk-end transaction stays as backstop.
     */
    @Transaction
    suspend fun updateProbeResultsBatch(writes: Map<Long, Int>, testedAt: Long, probeSource: String) {
        for ((id, latency) in writes) updateProbeResult(id, latency, testedAt, probeSource)
    }

    /**
     * Probe verdict write (Sec A states): positive latency stores as-is;
     * non-positive (dead, 0) stores -1 — zero literal-0 writes remain.
     * Timeout-unknown uses [updateProbeTimeout] (-2), never this.
     */
    @Query(
        "UPDATE servers SET " +
        "latencyMs = CASE WHEN :latency > 0 THEN :latency ELSE -1 END, latencyTestedAt = :testedAt, " +
        "lastProbeSource = :probeSource, latencyDirty = 0, isTesting = 0, " +
        "probeRuns = probeRuns + 1, " +
        "probeWins = probeWins + CASE WHEN :latency > 0 THEN 1 ELSE 0 END, " +
        "lastWinAt = CASE WHEN :latency > 0 THEN :testedAt ELSE lastWinAt END " +
        "WHERE id = :id"
    )
    suspend fun updateProbeResult(
        id: Long,
        latency: Int,
        testedAt: Long,
        probeSource: String,
    )

    /** Score a verify/proof run without touching latency (fast path + gate). */
    @Query(
        "UPDATE servers SET " +
        "probeRuns = probeRuns + 1, " +
        "probeWins = probeWins + CASE WHEN :won THEN 1 ELSE 0 END, " +
        "lastWinAt = CASE WHEN :won THEN :at ELSE lastWinAt END " +
        "WHERE id = :id"
    )
    suspend fun recordOutcome(id: Long, won: Boolean, at: Long)

    /** Timeout is "unknown", not dead: stamp -2 (timeout — gray/yellow in
     * UI, never red) and touch NO success-rate counters (breaks the
     * weak-signal vicious cycle where slow but usable servers accumulate
     * losses and sink below untested newcomers). Must NEVER write 0. */
    @Query(
        "UPDATE servers SET " +
        "latencyMs = -2, latencyTestedAt = :testedAt, " +
        "lastProbeSource = :probeSource, latencyDirty = 0, isTesting = 0 " +
        "WHERE id = :id"
    )
    suspend fun updateProbeTimeout(
        id: Long,
        testedAt: Long,
        probeSource: String,
    )

    @Query("UPDATE servers SET isTesting = 1 WHERE id IN (:ids)")
    suspend fun setTesting(ids: List<Long>)

    @Query("UPDATE servers SET isTesting = 0 WHERE id IN (:ids)")
    suspend fun clearTesting(ids: List<Long>)

    @Query("UPDATE servers SET isTesting = 0 WHERE isTesting = 1")
    suspend fun clearAllTesting()

    @Query("UPDATE servers SET latencyDirty = 1 WHERE id IN (:ids)")
    suspend fun markDirty(ids: List<Long>)

    @Query("UPDATE servers SET latencyMs = NULL, latencyTestedAt = 0, lastProbeSource = '', latencyDirty = 1, isTesting = 0 WHERE profileId = :profileId")
    suspend fun resetLatenciesForProfile(profileId: Long)

    /** Phase-2 F1 entry: clear DISPLAY to NULL on every row — scores
     * (runs/wins), selection and testing flags are untouched. */
    @Query("UPDATE servers SET latencyMs = NULL, latencyTestedAt = 0, lastProbeSource = '', latencyDirty = 1, isTesting = 0")
    suspend fun resetLatenciesAll()

    /** Card-honesty touch: set display latency WITHOUT touching success-rate
     * counters (verify/proof already scored via recordOutcome — calling
     * updateProbeResult here would double-count). Manual single tests and
     * fast-path verdicts use this so the card shows failed immediately. */
    @Query(
        "UPDATE servers SET " +
        "latencyMs = :latency, latencyTestedAt = :testedAt, " +
        "lastProbeSource = :probeSource, latencyDirty = 0, isTesting = 0 " +
        "WHERE id = :id"
    )
    suspend fun touchLatency(id: Long, latency: Int, testedAt: Long, probeSource: String)

    // A6: alive-count queries deleted (zero callers) — freshness-gated
    // counts live in Kotlin via isAliveFresh (single owner).
}
