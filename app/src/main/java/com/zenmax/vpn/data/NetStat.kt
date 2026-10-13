package com.zenmax.vpn.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/**
 * Per-network score memory (Sec F): wins/runs per (server, net_key).
 * net_key is `cell/<MNC>` | `wifi` | (ambiguous keys never stored —
 * they fall back to the global rate). Rows die with their server
 * (FK CASCADE), so sync-wipes orphan nothing.
 */
@Entity(
    tableName = "net_stats",
    primaryKeys = ["server_id", "net_key"],
    foreignKeys = [
        ForeignKey(
            entity = Server::class,
            parentColumns = ["id"],
            childColumns = ["server_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("server_id")]
)
data class NetStat(
    @androidx.room.ColumnInfo(name = "server_id")
    val serverId: Long,
    @androidx.room.ColumnInfo(name = "net_key")
    val netKey: String,
    @androidx.room.ColumnInfo(name = "runs")
    val runs: Int = 0,
    @androidx.room.ColumnInfo(name = "wins")
    val wins: Int = 0,
    @androidx.room.ColumnInfo(name = "last_win_at")
    val lastWinAt: Long = 0L,
)
