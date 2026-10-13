package com.zenmax.vpn.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface NetStatDao {

    @Query("SELECT * FROM net_stats WHERE server_id = :serverId AND net_key = :netKey LIMIT 1")
    suspend fun get(serverId: Long, netKey: String): NetStat?

    @Query(
        "INSERT OR IGNORE INTO net_stats (server_id, net_key, runs, wins, last_win_at) " +
        "VALUES (:serverId, :netKey, 0, 0, 0)"
    )
    suspend fun insertIgnore(serverId: Long, netKey: String)

    @Query(
        "UPDATE net_stats SET runs = runs + 1, " +
        "wins = wins + CASE WHEN :won THEN 1 ELSE 0 END, " +
        "last_win_at = CASE WHEN :won THEN :at ELSE last_win_at END " +
        "WHERE server_id = :serverId AND net_key = :netKey"
    )
    suspend fun bump(serverId: Long, netKey: String, won: Boolean, at: Long)

    /** Score one verify/proof verdict on a network key (insert-if-absent + bump). */
    @Transaction
    suspend fun recordOutcome(serverId: Long, netKey: String, won: Boolean, at: Long) {
        insertIgnore(serverId, netKey)
        bump(serverId, netKey, won, at)
    }
}
