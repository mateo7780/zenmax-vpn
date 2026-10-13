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
    // UI owns ALL ping sorting (shared sortedByPing) — DAO emits stable
    // id order only, so bulk writes don't reshuffle the list mid-probe.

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

    // Fastest queries ignore stale rumors: only pings newer than :sinceMs
    // count (pass 0 to keep the legacy any-age behavior).

    @Query("SELECT * FROM servers WHERE latencyMs > 0 AND latencyTestedAt >= :sinceMs ORDER BY latencyMs ASC LIMIT 1")
    suspend fun getFastest(sinceMs: Long = 0): Server?

    @Query("SELECT s.* FROM servers s INNER JOIN profiles p ON s.profileId = p.id WHERE s.latencyMs > 0 AND s.latencyTestedAt >= :sinceMs AND p.isEnabled = 1 ORDER BY s.latencyMs ASC LIMIT 1")
    suspend fun getFastestReachable(sinceMs: Long = 0): Server?

    @Query("SELECT * FROM servers WHERE profileId = :profileId AND latencyMs > 0 AND latencyTestedAt >= :sinceMs ORDER BY latencyMs ASC LIMIT 1")
    suspend fun getFastestReachableByProfile(profileId: Long, sinceMs: Long = 0): Server?

    @Query("SELECT * FROM servers WHERE profileId = :profileId ORDER BY latencyMs ASC LIMIT 1")
    suspend fun getFastestByProfile(profileId: Long): Server?

    // ── Live probe state ────────────────────────────────────────────

    /**
     * Batched live writes: one transaction per batch (one Flow emission),
     * never one emission per server. Chunk-end transaction stays as backstop.
     */
    @Transaction
    suspend fun updateProbeResultsBatch(writes: Map<Long, Int>, testedAt: Long, probeSource: String) {
        for ((id, latency) in writes) updateProbeResult(id, latency, testedAt, probeSource)
    }

    @Query(
        "UPDATE servers SET " +
        "latencyMs = :latency, latencyTestedAt = :testedAt, " +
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

    @Query("UPDATE servers SET latencyMs = -1, latencyTestedAt = 0, lastProbeSource = '', latencyDirty = 1, isTesting = 0 WHERE profileId = :profileId")
    suspend fun resetLatenciesForProfile(profileId: Long)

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

    /** Alive count for auto multi-sub chaining (zero alive = try next sub). */
    @Query("SELECT COUNT(*) FROM servers s INNER JOIN profiles p ON s.profileId = p.id WHERE s.profileId = :profileId AND p.isEnabled = 1 AND s.latencyMs > 0")
    suspend fun countAlive(profileId: Long): Int

    /** Fresh-alive count (recently proven) — background-fill quota per sub. */
    @Query("SELECT COUNT(*) FROM servers s INNER JOIN profiles p ON s.profileId = p.id WHERE s.profileId = :profileId AND p.isEnabled = 1 AND s.latencyMs > 0 AND s.latencyTestedAt >= :sinceMs")
    suspend fun countFreshAlive(profileId: Long, sinceMs: Long): Int
}
