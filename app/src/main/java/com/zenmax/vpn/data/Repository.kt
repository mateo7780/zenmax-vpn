package com.zenmax.vpn.data

import android.content.Context
import com.zenmax.vpn.engine.LatencyProbeService
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.parser.SubscriptionParser
import com.zenmax.vpn.service.ProbeCoreRunner
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    // RC-06: per-profile sync mutex to prevent concurrent sync on same profile corrupting DB
    private companion object {
        private val syncMutexes = mutableMapOf<Long, Mutex>()
        private val syncGlobalLock = Any()
        private fun mutexFor(id: Long): Mutex = synchronized(syncGlobalLock) {
            syncMutexes.getOrPut(id) { Mutex() }
        }
    }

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

        // RC-06: serialize concurrent syncs on same profile
        mutexFor(pid).withLock {
            db.withTransaction {
                serverDao.deleteByProfile(pid)
                if (servers.isNotEmpty()) {
                    val toInsert = servers.map { it.copy(profileId = pid) }
                    serverDao.insertAll(toInsert)
                }
                val hash = servers.hashCode().toString()
                profileDao.updateSyncMeta(pid, System.currentTimeMillis(), servers.size, hash)
            }
        }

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
                val targets = chunk.map { s ->
                    ProbeCoreRunner.ProbeTarget(
                        serverId = s.id,
                        name = s.name,
                        host = s.host,
                        port = s.port,
                        protocol = s.normalizedProtocol,
                        uuid = s.uuid ?: "",
                        password = s.password ?: s.uuid ?: "",
                        method = s.method ?: "",
                        network = s.network ?: "tcp",
                        headerType = s.headerType ?: "",
                        hostHeader = s.hostHeader ?: "",
                        path = s.path ?: "",
                        tls = (s.security?.lowercase() == "tls" || s.security?.lowercase() == "reality"),
                        sni = s.sni ?: "",
                        insecure = s.insecure || s.allowInsecure,
                        alpn = s.alpnOverride ?: s.alpn ?: "",
                        fingerprint = s.fingerprint ?: "",
                        publicKey = s.publicKey ?: "",
                        shortId = s.shortId ?: "",
                        flow = s.flow ?: "",
                        alterId = s.alterId,
                        security = s.method?.takeIf { it.isNotEmpty() } ?: "auto",
                        obfs = s.obfs ?: "",
                        obfsPassword = s.obfsPassword ?: "",
                        congestionControl = s.congestionControl ?: "",
                        udpRelayMode = s.udpRelayMode ?: "",
                    )
                }
                val outcomes = runner.probe(targets)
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

    companion object {
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().build()
    }
}

// Room withTransaction via androidx.room.withTransaction is used directly
