package com.zenmax.vpn.data

import com.zenmax.vpn.engine.LatencyProbeService
import com.zenmax.vpn.parser.SubscriptionParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/**
 * Single source of truth for profiles & servers.
 * Coordinates [SubscriptionParser] (network + parse) with Room DAOs (persistence).
 */
class Repository(
    private val db: AppDatabase,
    private val okHttp: OkHttpClient = defaultClient(),
    private val parser: SubscriptionParser = SubscriptionParser(okHttp)
) {
    private val profileDao get() = db.profileDao()
    private val serverDao get() = db.serverDao()

    // ── Observables ─────────────────────────────────────────────

    fun observeProfiles(): Flow<List<Profile>> = profileDao.observeAll()
    fun observeServers(): Flow<List<Server>> = serverDao.observeAll()
    fun observeServersByProfile(profileId: Long): Flow<List<Server>> = serverDao.observeByProfile(profileId)
    fun observeSelected(): Flow<Server?> = serverDao.observeSelected()

    // ── Profile CRUD ────────────────────────────────────────────

    suspend fun getProfile(id: Long): Profile? = withContext(Dispatchers.IO) { profileDao.getById(id) }
    suspend fun getAllProfiles(): List<Profile> = withContext(Dispatchers.IO) { profileDao.getAll() }

    suspend fun addProfile(name: String, url: String): Long = withContext(Dispatchers.IO) {
        profileDao.insert(Profile(name = name, url = url))
    }

    suspend fun updateProfile(profile: Profile) = withContext(Dispatchers.IO) { profileDao.update(profile) }

    suspend fun deleteProfile(profileId: Long) = withContext(Dispatchers.IO) {
        // Room CASCADE handles servers, but also delete explicitly for clarity.
        db.withTransaction {
            serverDao.deleteByProfile(profileId)
            profileDao.deleteById(profileId)
        }
    }

    // ── Server CRUD ─────────────────────────────────────────────

    suspend fun getServer(id: Long): Server? = withContext(Dispatchers.IO) { serverDao.getById(id) }
    suspend fun getAllServers(): List<Server> = withContext(Dispatchers.IO) { serverDao.getAll() }
    suspend fun getServersByProfile(profileId: Long): List<Server> = withContext(Dispatchers.IO) { serverDao.getByProfile(profileId) }

    suspend fun addServer(server: Server): Long = withContext(Dispatchers.IO) { serverDao.insert(server) }

    suspend fun deleteServer(serverId: Long) = withContext(Dispatchers.IO) {
        serverDao.getById(serverId)?.let { serverDao.delete(it) }
    }

    suspend fun selectServer(serverId: Long) = withContext(Dispatchers.IO) { serverDao.selectById(serverId) }
    suspend fun getSelectedServer(): Server? = withContext(Dispatchers.IO) { serverDao.getSelected() }
    suspend fun getFastestServer(): Server? = withContext(Dispatchers.IO) { serverDao.getFastestReachable() ?: serverDao.getFastest() }

    // ── Subscription sync ───────────────────────────────────────

    /**
     * Fetch + parse subscription [url] (or existing profile's URL) and replace servers for that profile.
     * Returns the list of imported servers on success.
     * If [profileId] is null, creates a new profile.
     */
    suspend fun syncSubscription(
        url: String,
        profileId: Long? = null,
        profileName: String? = null
    ): Result<List<Server>> = withContext(Dispatchers.IO) {
        val result = parser.fetchAndParse(url)
        if (result.isFailure) return@withContext Result.failure(result.exceptionOrNull()!!)

        val servers = result.getOrNull() ?: emptyList()

        // Resolve or create profile
        val pid: Long = when {
            profileId != null -> profileId
            else -> {
                val existing = profileDao.getByUrl(url)
                if (existing != null) existing.id else profileDao.insert(
                    Profile(name = profileName ?: extractHost(url), url = url)
                )
            }
        }

        db.withTransaction {
            // Replace servers for this profile
            serverDao.deleteByProfile(pid)
            if (servers.isNotEmpty()) {
                val toInsert = servers.map { it.copy(profileId = pid) }
                serverDao.insertAll(toInsert)
            }
            val hash = servers.hashCode().toString()
            profileDao.updateSyncMeta(pid, System.currentTimeMillis(), servers.size, hash)
        }

        // Return freshly persisted list
        Result.success(serverDao.getByProfile(pid))
    }

    /**
     * Import raw share links / subscription text without network fetch.
     * Useful for clipboard import.
     */
    suspend fun importRawContent(
        content: String,
        profileId: Long = 0
    ): List<Server> = withContext(Dispatchers.IO) {
        val parsed = parser.parseContent(content)
        if (parsed.isEmpty()) return@withContext emptyList()
        val toInsert = parsed.map { it.copy(profileId = profileId) }
        serverDao.insertAll(toInsert)
        serverDao.getByProfile(profileId).ifEmpty { toInsert }
    }

    // ── Latency (real url-test via libbox core OR cold TCP ping) ───

    /**
     * Probe sweep driven by the UI ⚡ button.
     *
     * Delegates to [LatencyProbeService] which selects the real url-test path when the
     * sing-box core is running, or falls back to concurrent TCP ping when it isn't.
     * Every finished probe is persisted via [ServerDao.updateProbeResult] and delivered
     * to the UI live.
     */
    suspend fun testAllLatenciesReal(
        vpnRunning: Boolean,
        coreAccess: LatencyProbeService.CoreAccess? = null,
        coreTags: Map<Long, String> = emptyMap(),
        timeoutMs: Long = 5_000,
        onProgress: suspend (LatencyProbeService.ProbeResult) -> Unit,
    ) {
        val probe = LatencyProbeService()
        val servers = serverDao.getAll()
        if (servers.isEmpty()) return
        // No bulk setTesting — probe sets isTesting per-batch via onSetTesting callback
        try {
            probe.probeAll(
                servers = servers,
                vpnRunning = vpnRunning,
                coreAccess = coreAccess,
                coreTags = coreTags,
                timeoutMs = timeoutMs,
                onSetTesting = { ids -> serverDao.setTesting(ids) },
            ) { res ->
                serverDao.updateProbeResult(
                    res.serverId, res.latencyMs, System.currentTimeMillis(), res.isCoreTest.toString()
                )
                onProgress(res)
            }
        } finally {
            serverDao.clearAllTesting() // safety net — clear any orphaned isTesting=1
        }
    }

    suspend fun testLatenciesForProfile(
        profileId: Long,
        vpnRunning: Boolean,
        coreAccess: LatencyProbeService.CoreAccess? = null,
        coreTags: Map<Long, String> = emptyMap(),
        timeoutMs: Long = 3_000,
        onProgress: suspend (LatencyProbeService.ProbeResult) -> Unit,
    ) {
        val probe = LatencyProbeService()
        val servers = serverDao.getByProfile(profileId)
        if (servers.isEmpty()) return
        // Clear previous results first — user wants fresh test from scratch
        serverDao.resetLatenciesForProfile(profileId)
        // No bulk setTesting — probe sets isTesting per-batch via onSetTesting callback
        try {
            probe.probeAll(
                servers = servers,
                vpnRunning = vpnRunning,
                coreAccess = coreAccess,
                coreTags = coreTags,
                timeoutMs = timeoutMs,
                onSetTesting = { ids -> serverDao.setTesting(ids) },
            ) { res ->
                serverDao.updateProbeResult(
                    res.serverId, res.latencyMs, System.currentTimeMillis(), res.isCoreTest.toString()
                )
                onProgress(res)
            }
        } finally {
            serverDao.clearAllTesting() // safety net — clear any orphaned isTesting=1
        }
    }

    suspend fun testLatency(serverId: Long, timeoutMs: Long = 5000): Int? = withContext(Dispatchers.IO) {
        val server = serverDao.getById(serverId) ?: return@withContext null
        val latency = parser.testLatency(server.host, server.port, timeoutMs)
        serverDao.updateLatency(serverId, latency, System.currentTimeMillis())
        latency
    }

    // ── Helpers ─────────────────────────────────────────────────

    private fun extractHost(url: String): String =
        try { url.toHttpUrlOrNull()?.host ?: url } catch (_: Exception) { url }

    companion object {
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().build()
    }
}

// Extension to allow Room withTransaction without extra dependency
private suspend fun AppDatabase.withTransaction(block: suspend () -> Unit) {
    // Use Room's transaction via runInTransaction; wrap suspend by blocking.
    val db = openHelper.writableDatabase
    db.beginTransaction()
    try {
        block()
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
}
