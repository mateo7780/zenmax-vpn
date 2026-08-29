package com.zenmax.vpn.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Represents a subscription profile — a remote URL that bundles multiple server nodes.
 * Each profile maps 1:N to [Server].
 */
@Entity(tableName = "profiles")
data class Profile(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    /** Display name derived from URL host or user-edited. */
    val name: String,
    /** Subscription URL (https://...). */
    val url: String,
    /** Epoch millis of last successful fetch. */
    val lastUpdated: Long = 0L,
    /** Whether this profile is enabled for connection rotation. */
    val isEnabled: Boolean = true,
    /** Number of servers last imported from this profile. */
    val serverCount: Int = 0,
    /** Raw subscription content hash for change detection. */
    val contentHash: String? = null,
    /** Optional remark / user note. */
    val remark: String? = null
)
