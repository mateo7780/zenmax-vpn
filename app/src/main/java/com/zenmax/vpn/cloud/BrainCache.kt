package com.zenmax.vpn.cloud

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * BrainCache — last /api/brain verdict, in memory + prefs.
 *
 * The quota indicator reads [flow]; connect paths write via [save].
 * Stale data is fine (indicator is advisory, gate is live).
 */
object BrainCache {
    private const val PREFS = "zenmax_settings"
    private const val KEY_USED = "brain_quota_used"
    private const val KEY_MAX = "brain_quota_max"
    private const val KEY_DAYS = "brain_days_left"
    private const val KEY_WARN = "brain_warn"
    private const val KEY_AT = "brain_at"

    data class Snapshot(
        val used: Long = 0,
        val max: Long = 0,
        val daysLeft: Int = 0,
        val warn: Boolean = false,
        val at: Long = 0,
    )

    private val _flow = MutableStateFlow(Snapshot())
    val flow: StateFlow<Snapshot> = _flow

    fun load(ctx: Context) {
        try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            _flow.value = Snapshot(
                used = p.getLong(KEY_USED, 0),
                max = p.getLong(KEY_MAX, 0),
                daysLeft = p.getInt(KEY_DAYS, 0),
                warn = p.getBoolean(KEY_WARN, false),
                at = p.getLong(KEY_AT, 0),
            )
        } catch (_: Exception) { }
    }

    fun save(ctx: Context, v: BrainCheck.Verdict) {
        _flow.value = Snapshot(v.quotaUsed, v.quotaMax, v.daysLeft, v.warn, System.currentTimeMillis())
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_USED, v.quotaUsed)
                .putLong(KEY_MAX, v.quotaMax)
                .putInt(KEY_DAYS, v.daysLeft)
                .putBoolean(KEY_WARN, v.warn)
                .putLong(KEY_AT, System.currentTimeMillis())
                .apply()
        } catch (_: Exception) { }
    }
}
