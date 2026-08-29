package com.zenmax.vpn.supabase

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * SupabaseClient — thin wrapper with a compile-time feature flag.
 *
 * When [ENABLE_SUPABASE] is false (default) the app works fully offline:
 *  - [initialize] is a no-op
 *  - [fetchServers] / [fetchFeatureFlags] return null / empty without networking
 *  - No Supabase SDK dependency is instantiated
 *
 * To enable Supabase:
 *  1. Set `ENABLE_SUPABASE = true` below (or flip via BuildConfig field)
 *  2. Add `io.github.jan-tennert.supabase:postgrest-kt` + `gotrue-kt` to app/build.gradle.kts
 *  3. Provide `SUPABASE_URL` and `SUPABASE_ANON_KEY` (e.g. via local.properties / BuildConfig)
 *  4. Uncomment the real client code in [initializeInternal]
 *
 * This design ensures the MVP compiles and runs with zero backend.
 */
object SupabaseClient {

    private const val TAG = "SupabaseClient"

    /**
     * Master feature flag. `false` = offline mode, no network calls.
     * Flip to `true` when backend is provisioned.
     *
     * Optionally wire to BuildConfig:
     *   const val ENABLE_SUPABASE = BuildConfig.ENABLE_SUPABASE
     */
    const val ENABLE_SUPABASE: Boolean = false

    // Replace with real values when enabling Supabase — keep empty while offline.
    private const val SUPABASE_URL: String = ""
    private const val SUPABASE_ANON_KEY: String = ""

    @Volatile
    private var initialized: Boolean = false

    // Holds the real Supabase client when enabled. Typed as Any to avoid
    // hard dependency on Supabase SDK while ENABLE_SUPABASE=false.
    @Volatile
    private var client: Any? = null

    val isEnabled: Boolean get() = ENABLE_SUPABASE
    val isInitialized: Boolean get() = initialized

    /**
     * Initialize the Supabase client. Safe to call repeatedly; second call is no-op.
     * Must be called from Application.onCreate() or similar before any fetch.
     */
    suspend fun initialize(context: Context) = withContext(Dispatchers.IO) {
        if (!ENABLE_SUPABASE) {
            Log.i(TAG, "Supabase disabled (ENABLE_SUPABASE=false) — running offline")
            return@withContext
        }
        if (initialized) return@withContext
        try {
            initializeInternal(context)
            initialized = true
            Log.i(TAG, "Supabase initialized: $SUPABASE_URL")
            // Hydrate feature flags after init
            fetchFeatureFlags()
        } catch (e: Exception) {
            Log.e(TAG, "Supabase initialization failed — falling back to offline", e)
        }
    }

    /** Synchronous check for callers that need to branch on flag without coroutine. */
    fun isSupabaseEnabled(): Boolean = ENABLE_SUPABASE

    /**
     * Fetch remote server list. Returns null when Supabase is disabled (caller should use local/bundled list).
     */
    suspend fun fetchServers(): List<Map<String, Any>>? = withContext(Dispatchers.IO) {
        if (!ENABLE_SUPABASE || !initialized) {
            Log.d(TAG, "fetchServers: offline — returning null")
            return@withContext null
        }
        try {
            fetchServersInternal()
        } catch (e: Exception) {
            Log.e(TAG, "fetchServers failed", e)
            null
        }
    }

    /**
     * Fetch feature flags from Supabase and apply to [FeatureFlags].
     * No-op when Supabase is disabled.
     */
    suspend fun fetchFeatureFlags(): Map<String, Any>? = withContext(Dispatchers.IO) {
        if (!ENABLE_SUPABASE || !initialized) {
            Log.d(TAG, "fetchFeatureFlags: offline — using defaults")
            return@withContext null
        }
        try {
            val flags = fetchFeatureFlagsInternal()
            if (flags != null) FeatureFlags.applyRemoteFlags(flags)
            flags
        } catch (e: Exception) {
            Log.e(TAG, "fetchFeatureFlags failed", e)
            null
        }
    }

    /** Sign out / clear local session (no-op offline). */
    suspend fun signOut() = withContext(Dispatchers.IO) {
        if (!ENABLE_SUPABASE || !initialized) return@withContext
        try { signOutInternal() } catch (e: Exception) { Log.e(TAG, "signOut failed", e) }
    }

    // ── Internal — real Supabase calls (uncomment when SDK added) ──

    private fun initializeInternal(context: Context) {
        // TODO: Uncomment when Supabase SDK is added and ENABLE_SUPABASE=true
        //
        // client = createSupabaseClient(
        //     supabaseUrl = SUPABASE_URL,
        //     supabaseKey = SUPABASE_ANON_KEY
        // ) {
        //     install(Postgrest)
        //     install(Auth) { host = "zenmax.supabase.co" }
        // }
        Log.w(TAG, "[STUB] initializeInternal — wire real Supabase client here")
    }

    private suspend fun fetchServersInternal(): List<Map<String, Any>>? {
        // TODO: Replace with:
        //   val supabase = client as SupabaseClient
        //   return supabase.from("servers").select().decodeList<Map<String, Any>>()
        Log.w(TAG, "[STUB] fetchServersInternal — no backend")
        return emptyList()
    }

    private suspend fun fetchFeatureFlagsInternal(): Map<String, Any>? {
        // TODO: Replace with:
        //   val supabase = client as SupabaseClient
        //   return supabase.from("feature_flags").select().decodeSingle<Map<String, Any>>()
        Log.w(TAG, "[STUB] fetchFeatureFlagsInternal — no backend")
        return null
    }

    private suspend fun signOutInternal() {
        // (client as SupabaseClient).auth.signOut()
        Log.d(TAG, "[STUB] signOutInternal")
    }
}
