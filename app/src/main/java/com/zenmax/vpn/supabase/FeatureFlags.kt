package com.zenmax.vpn.supabase

import android.util.Log

/**
 * Feature flags — single source of truth for remote feature gating.
 *
 * All flags are OFF by default so the app works fully offline / without Supabase.
 * When [SupabaseClient.isEnabled] is true, flags are hydrated from the
 * `feature_flags` table (or `app_config` row) on app start.
 *
 * Add new flags here and default them to the safe/offline value.
 */
object FeatureFlags {

    private const val TAG = "FeatureFlags"

    // ── Defaults (offline-safe) ──────────────────────────────────

    /** Master kill-switch — if false, Supabase is never contacted. Mirrors SupabaseClient.ENABLE_SUPABASE. */
    var enableSupabase: Boolean = false
        private set

    var enableRemoteServers: Boolean = false
        private set

    var enableAnalytics: Boolean = false
        private set

    var enableCrashReporting: Boolean = false
        private set

    var enablePaywall: Boolean = false
        private set

    var enableGeoSelection: Boolean = true
        private set

    var maintenanceMode: Boolean = false
        private set

    var minSupportedVersion: String = "0.1.0"
        private set

    // ── Hydration ────────────────────────────────────────────────

    /**
     * Apply flags fetched from Supabase. Unknown keys are ignored.
     * Call only when Supabase is enabled.
     */
    fun applyRemoteFlags(flags: Map<String, Any>) {
        Log.i(TAG, "Applying remote flags: $flags")
        flags["enable_remote_servers"]?.let { enableRemoteServers = it as? Boolean ?: enableRemoteServers }
        flags["enable_analytics"]?.let { enableAnalytics = it as? Boolean ?: enableAnalytics }
        flags["enable_crash_reporting"]?.let { enableCrashReporting = it as? Boolean ?: enableCrashReporting }
        flags["enable_paywall"]?.let { enablePaywall = it as? Boolean ?: enablePaywall }
        flags["enable_geo_selection"]?.let { enableGeoSelection = it as? Boolean ?: enableGeoSelection }
        flags["maintenance_mode"]?.let { maintenanceMode = it as? Boolean ?: maintenanceMode }
        flags["min_supported_version"]?.let { minSupportedVersion = it as? String ?: minSupportedVersion }
        flags["enable_supabase"]?.let { enableSupabase = it as? Boolean ?: enableSupabase }
    }

    /** Reset to compile-time defaults (useful in tests / logout). */
    fun reset() {
        enableSupabase = false
        enableRemoteServers = false
        enableAnalytics = false
        enableCrashReporting = false
        enablePaywall = false
        enableGeoSelection = true
        maintenanceMode = false
        minSupportedVersion = "0.1.0"
    }

    /** Snapshot for logging / debug screen. */
    fun snapshot(): Map<String, Any> = mapOf(
        "enable_supabase" to enableSupabase,
        "enable_remote_servers" to enableRemoteServers,
        "enable_analytics" to enableAnalytics,
        "enable_crash_reporting" to enableCrashReporting,
        "enable_paywall" to enablePaywall,
        "enable_geo_selection" to enableGeoSelection,
        "maintenance_mode" to maintenanceMode,
        "min_supported_version" to minSupportedVersion
    )
}
