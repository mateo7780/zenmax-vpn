package com.zenmax.vpn.data

import android.content.Context
import androidx.room.withTransaction
import com.zenmax.vpn.engine.LatencyProbeService
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.parser.SubscriptionParser
import com.zenmax.vpn.service.ProbeCoreRunner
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
    private val context: Context? = null,
    private val okHttp: OkHttpClient = defaultClient(),
    private val parser: SubscriptionParser = SubscriptionParser(okHttp)
) {
    private val profileDao get() = db.profileDao()
    private val serverDao get() = db.serverDao()

    // ── Observables ─────────────────────────────────────────────

    fun observeProfiles(): Flow<List<Profile>> = profileDao.observeAll()
    fun observeServers(): Flow<List<Server>> = serverDao.observeAll()
    fun observeEnabledServers(): Flow<List<Server>> = serverDao.observeAllEnabled()
    fun observeServersByProfile(profileId: Long): Flow<List<Server>> = serverDao.observeByProfile(profileId)
    fun observeSelected(): Flow<Server?> = serverDao.observeSelected()

    // ── Profile CRUD ────────────────────────────────────────────

    suspend fun getProfile(id: Long): Profile? = withContext(Dispatchers.IO) { profileDao.getById(id) }
    suspend fun getAllProfiles(): List<Profile> = withContext(Dispatchers.IO) { profileDao.getAll() }

    suspend fun addProfile(name: String, url: String): Long = withContext(Dispatchers.IO) {
        profileDao.insert(Profile(name = name, url = url))
    }

    suspend fun updateProfile(profile: Profile) = withContext(Dispatchers.IO) { profileDao.update(profile) }

    suspend fun setProfileEnabled(profileId: Long, enabled: Boolean) = withContext(Dispatchers.IO) {
        profileDao.setEnabled(profileId, enabled)
    }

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

    suspend fun addServer(server: Server): Long = withContext(Dispatchers.IO) {
        db.withTransaction {
            val profileId = server.profileId.takeIf { it > 0 } ?: manualProfileId()
            val id = serverDao.insert(server.copy(profileId = profileId))
            profileDao.updateServerCount(profileId, serverDao.countByProfile(profileId))
            id
        }
    }

    suspend fun deleteServer(serverId: Long) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val server = serverDao.getById(serverId) ?: return@withTransaction
            serverDao.delete(server)
            profileDao.updateServerCount(server.profileId, serverDao.countByProfile(server.profileId))
        }
    }

    suspend fun selectServer(serverId: Long): Boolean = withContext(Dispatchers.IO) {
        if (serverDao.getById(serverId) == null) false
        else {
            serverDao.selectById(serverId)
            true
        }
    }
    suspend fun getSelectedServer(): Server? = withContext(Dispatchers.IO) { serverDao.getSelected() }
    suspend fun getFastestServer(): Server? = withContext(Dispatchers.IO) { serverDao.getFastestReachable() ?: serverDao.getFastest() }

    suspend fun selectFastestReachableForProfile(profileId: Long): Server? = withContext(Dispatchers.IO) {
        db.withTransaction {
            serverDao.getFastestReachableByProfile(profileId)?.also { serverDao.selectById(it.id) }
        }
    }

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
        val servers = parser.fetchAndParse(url).getOrElse { error ->
            return@withContext Result.failure(error)
        }

        // Resolve or create profile
        val pid: Long = when {
            profileId != null -> profileDao.getById(profileId)?.id
                ?: return@withContext Result.failure(
                    IllegalArgumentException("Profile $profileId does not exist")
                )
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
        profileId: Long? = null
    ): List<Server> = withContext(Dispatchers.IO) {
        val parsed = parser.parseContent(content)
        if (parsed.isEmpty()) return@withContext emptyList()
        db.withTransaction {
            val targetProfileId = profileId ?: manualProfileId()
            val toInsert = parsed.map { it.copy(profileId = targetProfileId) }
            serverDao.insertAll(toInsert)
            profileDao.updateServerCount(targetProfileId, serverDao.countByProfile(targetProfileId))
            serverDao.getByProfile(targetProfileId)
        }
    }

    // ── Latency (tunnel-only urlTest — no cold TCP fallback) ───────────

    /**
     * Probe sweep driven by the UI ⚡ button.
     *
     * Delegates to [LatencyProbeService] which probes ONLY via the active tunnel's
     * urlTest. No cold TCP fallback — requires vpnRunning + coreAccess.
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

    /**
     * REAL protocol-level probe (Karing-style): boots a temporary sing-box core
     * (no TUN, no VPN permission needed) with one outbound per server and issues
     * real urlTest() calls. A server only gets a delay if the FULL protocol
     * handshake succeeds through the proxy — exactly what auto-connect needs.
     *
     * No fallback — if the probe core fails, the error is propagated so the UI
     * can show "VPN required" instead of silently returning fake TCP pings.
     */
    suspend fun testLatenciesForProfileReal(
        profileId: Long,
        timeoutMs: Long = 3_000,
        onProgress: suspend (LatencyProbeService.ProbeResult) -> Unit,
    ): Boolean {
        val ctx = context ?: return false
        val servers = serverDao.getByProfile(profileId)
        if (servers.isEmpty()) return false
        serverDao.resetLatenciesForProfile(profileId)
        val CHUNK = 60
        val runner = ProbeCoreRunner(ctx)
        try {
            for (chunk in servers.chunked(CHUNK)) {
                // per-chunk spinner — never mark 2000 servers as testing at once
                serverDao.setTesting(chunk.map { it.id })
                val targets = chunk.map(ProbeCoreRunner.ProbeTarget::fromServer)
                val outcomes = runner.probe(targets, timeoutMs)
                for (o in outcomes) {
                    serverDao.updateProbeResult(
                        o.serverId, o.delayMs, System.currentTimeMillis(), "probe-core"
                    )
                    onProgress(LatencyProbeService.ProbeResult(o.serverId, o.delayMs, true, o.error))
                }
                // clear spinner for this chunk before next chunk starts
                serverDao.clearTesting(chunk.map { it.id })
                LogCollector.i("Repository", "probe-core chunk ${chunk.size}: ${outcomes.count { it.delayMs > 0 }} alive")
            }
            val total = serverDao.getByProfile(profileId)
            LogCollector.i("Repository", "probe-core done: ${total.count { it.latencyMs > 0 }}/${total.size} alive")
            return true
        } catch (e: Exception) {
            LogCollector.e("Repository", "probe-core FAILED: ${e.message} — no fallback (tunnel-only)")
            throw e
        } finally {
            serverDao.clearAllTesting()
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

    /** Every persisted server needs a valid foreign-key owner, including pasted links. */
    private suspend fun manualProfileId(): Long =
        profileDao.getByUrl(MANUAL_PROFILE_URL)?.id ?: profileDao.insert(
            Profile(name = MANUAL_PROFILE_NAME, url = MANUAL_PROFILE_URL)
        )

    companion object {
        private const val MANUAL_PROFILE_NAME = "Manual servers"
        private const val MANUAL_PROFILE_URL = "manual://local"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().build()
    }
}
