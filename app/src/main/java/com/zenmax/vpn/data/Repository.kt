package com.zenmax.vpn.data

import android.content.Context
import com.zenmax.vpn.engine.ProbeResult
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.parser.SubscriptionParser
import com.zenmax.vpn.service.ProbeCoreRunner
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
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
    private val okHttp: OkHttpClient = OkHttpClient.Builder().build(),
    private val parser: SubscriptionParser = SubscriptionParser(okHttp)
) {
    private val profileDao get() = db.profileDao()
    private val serverDao get() = db.serverDao()
    // RC-06: per-profile sync mutex
    private val syncMutexes = mutableMapOf<Long, Mutex>()
    private val syncGlobalLock = Any()
    private fun mutexFor(id: Long): Mutex = synchronized(syncGlobalLock) {
        syncMutexes.getOrPut(id) { Mutex() }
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
        val trimmed = url.trim()
        profileDao.getByUrl(trimmed)?.let { return@withContext it.id }
        profileDao.insert(Profile(name = name, url = trimmed))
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

        val rawServers = result.getOrNull() ?: emptyList()
        val servers = rawServers.filterNot { it.isFakeInfo() }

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
        val parsed = parser.parseContent(content).filterNot { it.isFakeInfo() }
        if (parsed.isEmpty()) return@withContext emptyList()
        val toInsert = parsed.map { it.copy(profileId = profileId) }
        serverDao.insertAll(toInsert)
        serverDao.getByProfile(profileId).ifEmpty { toInsert }
    }

    // ── Latency (tunnel-only urlTest — no cold TCP fallback) ───────────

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
        onProgress: suspend (ProbeResult) -> Unit,
    ): Boolean {
        val ctx = context ?: return false
        val servers = serverDao.getByProfile(profileId)
        // Every server goes through the real test — including dummy-host nodes.
        // A dummy host is still a syntactically valid outbound; urlTest simply
        // reports it dead. No special-casing, counter always completes.
        // Sort by id ASC for stable chunking — latency ordering would make first chunk all dead (-1)
        // and cause non-monotonic alive count (43→22 flicker)
        val realServers = servers.sortedBy { it.id }
        if (realServers.isEmpty()) return false
        // Skip: servers tested <15s ago keep their cached result —
        // no core work, same values already in DB. Only stale ones are probed.
        val nowMs = System.currentTimeMillis()
        val (fresh, stale) = realServers.partition { it.latencyMs >= 0 && nowMs - it.latencyTestedAt < 15_000 }
        for (f in fresh) {
            onProgress(ProbeResult(f.id, f.latencyMs, true, null))
        }
        if (fresh.isNotEmpty()) {
            LogCollector.i("Repository", "probe: reused ${fresh.size} fresh results (<15s), probing ${stale.size} stale")
        }
        if (stale.isEmpty()) return true
        val realServersToProbe = stale
        // DO NOT reset latencies up-front — if probe fails mid-way all pings would
        // become 0 and fastestReachable would stay null forever. Each outcome
        // overwrites its own slot via updateProbeResult (including 0 for dead).
        val CHUNK = 60
        val runner = ProbeCoreRunner(ctx)
        try {
            for (chunk in realServersToProbe.chunked(CHUNK)) {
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
                // Batch DB updates in one transaction per chunk — single Flow emission, no flicker
                db.withTransaction {
                    for (o in outcomes) {
                        serverDao.updateProbeResult(
                            o.serverId, o.delayMs, System.currentTimeMillis(), "probe-core"
                        )
                    }
                }
                for (o in outcomes) {
                    onProgress(ProbeResult(o.serverId, o.delayMs, true, o.error))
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

    /**
     * Probe ONE server through a real sing-box core (full protocol handshake,
     * same path as profile-wide probe). Fake/info nodes return 0 immediately.
     */
    suspend fun testSingleServerReal(serverId: Long, timeoutMs: Long = 5_000): Int {
        val ctx = context ?: return 0
        val server = serverDao.getById(serverId) ?: return 0
        serverDao.setTesting(listOf(serverId))
        try {
            val runner = ProbeCoreRunner(ctx)
            val target = ProbeCoreRunner.ProbeTarget(
                serverId = server.id,
                name = server.name,
                host = server.host,
                port = server.port,
                protocol = server.normalizedProtocol,
                uuid = server.uuid ?: "",
                password = server.password ?: server.uuid ?: "",
                method = server.method ?: "",
                network = server.network ?: "tcp",
                headerType = server.headerType ?: "",
                hostHeader = server.hostHeader ?: "",
                path = server.path ?: "",
                tls = (server.security?.lowercase() == "tls" || server.security?.lowercase() == "reality"),
                sni = server.sni ?: "",
                insecure = server.insecure || server.allowInsecure,
                alpn = server.alpnOverride ?: server.alpn ?: "",
                fingerprint = server.fingerprint ?: "",
                publicKey = server.publicKey ?: "",
                shortId = server.shortId ?: "",
                flow = server.flow ?: "",
                alterId = server.alterId,
                security = server.method?.takeIf { it.isNotEmpty() } ?: "auto",
                obfs = server.obfs ?: "",
                obfsPassword = server.obfsPassword ?: "",
                congestionControl = server.congestionControl ?: "",
                udpRelayMode = server.udpRelayMode ?: "",
            )
            val outcomes = runner.probe(listOf(target))
            val outcome = outcomes.firstOrNull() ?: return 0
            serverDao.updateProbeResult(outcome.serverId, outcome.delayMs, System.currentTimeMillis(), "probe-core")
            return outcome.delayMs
        } catch (e: Exception) {
            LogCollector.e("Repository", "single probe $serverId failed: ${e.message}")
            serverDao.updateProbeResult(serverId, 0, System.currentTimeMillis(), "probe-core")
            return 0
        } finally {
            serverDao.clearTesting(listOf(serverId))
        }
    }

    /**
     * Fast gate: parallel 3-sample SOCKS check on the Top-3 fastest alive
     * servers, returns them ranked (fewest FAILs, then lowest max delay).
     * Runs ~4-5s total instead of ~12s serial. Each candidate gets its own
     * core; one failing core never kills the others (supervisorScope).
     * If >=2 cores clash, falls back to one shared core, serially.
     */
    suspend fun gatedRanking(profileId: Long): List<Server> = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext emptyList()
        // Candidate pool ordered by persistent success rate first, then ping —
        // reliable servers float up, new ones (0.5 neutral) keep their chance.
        val top3 = serverDao.getByProfile(profileId)
            .filter { it.latencyMs > 0 && !it.isFakeInfo() }
            .sortedWith(compareByDescending<Server> { successRate(it) }.thenBy { it.latencyMs }.thenByDescending { it.lastWinAt })
            .take(3)
        if (top3.isEmpty()) return@withContext emptyList()
        val scored = supervisorScope {
            top3.map { s ->
                async {
                    try {
                        val target = ProbeCoreRunner.ProbeTarget(
                            serverId = s.id, name = s.name, host = s.host, port = s.port,
                            protocol = s.normalizedProtocol, uuid = s.uuid ?: "", password = s.password ?: s.uuid ?: "",
                            method = s.method ?: "", network = s.network ?: "tcp", headerType = s.headerType ?: "",
                            hostHeader = s.hostHeader ?: "", path = s.path ?: "",
                            tls = (s.security?.lowercase() == "tls" || s.security?.lowercase() == "reality"),
                            sni = s.sni ?: "", insecure = s.insecure || s.allowInsecure,
                            alpn = s.alpnOverride ?: s.alpn ?: "", fingerprint = s.fingerprint ?: "",
                            publicKey = s.publicKey ?: "", shortId = s.shortId ?: "", flow = s.flow ?: "",
                            alterId = s.alterId, security = s.method?.takeIf { it.isNotEmpty() } ?: "auto",
                            obfs = s.obfs ?: "", obfsPassword = s.obfsPassword ?: "",
                            congestionControl = s.congestionControl ?: "", udpRelayMode = s.udpRelayMode ?: "",
                        )
                        val deep = ProbeCoreRunner(ctx).deepInspect(target, durationSec = 3)
                        val fails = deep.samples.count { it.delayMs == 0 }
                        val maxD = deep.samples.filter { it.delayMs > 0 }.maxOfOrNull { it.delayMs } ?: Int.MAX_VALUE
                        Triple(s, fails, maxD)
                    } catch (e: Exception) {
                        LogCollector.e("Repository", "fast gate ${s.id} failed: ${e.message}")
                        Triple(s, Int.MAX_VALUE, Int.MAX_VALUE)
                    }
                }
            }.map { it.await() }
        }
        var scoredAll = scored
        val coreFails = scored.count { it.second == Int.MAX_VALUE }
        if (scoredAll.count { it.second <= 1 } < 2 && coreFails >= 2) {
            // Parallel cores clashed — serial fallback on one shared core
            LogCollector.w("Repository", "fast gate: $coreFails core failures, serial fallback")
            val runner = ProbeCoreRunner(ctx)
            scoredAll = top3.map { s ->
                try {
                    val deep = runner.deepInspect(targetOf(s), durationSec = 3)
                    val fails = deep.samples.count { it.delayMs == 0 }
                    val maxD = deep.samples.filter { it.delayMs > 0 }.maxOfOrNull { it.delayMs } ?: Int.MAX_VALUE
                    Triple(s, fails, maxD)
                } catch (e: Exception) {
                    LogCollector.e("Repository", "serial gate ${s.id} failed: ${e.message}")
                    Triple(s, Int.MAX_VALUE, Int.MAX_VALUE)
                }
            }
        }
        val ranked = scoredAll.filter { it.second <= 1 }.sortedWith(compareBy({ it.second }, { it.third })).map { it.first }
        // Score gate outcomes so success rate learns every auto run.
        val nowGate = System.currentTimeMillis()
        for ((s, fails, _) in scoredAll) {
            try { serverDao.recordOutcome(s.id, fails <= 1, nowGate) } catch (_: Exception) {}
        }
        LogCollector.i("Repository", "gate ranking: ${ranked.map { it.name }}")
        ranked
    }

    /** Back-compat single winner. */
    suspend fun fastGateTop3(profileId: Long): Server? = gatedRanking(profileId).firstOrNull()

    private fun targetOf(s: Server): ProbeCoreRunner.ProbeTarget = ProbeCoreRunner.ProbeTarget(
        serverId = s.id, name = s.name, host = s.host, port = s.port,
        protocol = s.normalizedProtocol, uuid = s.uuid ?: "", password = s.password ?: s.uuid ?: "",
        method = s.method ?: "", network = s.network ?: "tcp", headerType = s.headerType ?: "",
        hostHeader = s.hostHeader ?: "", path = s.path ?: "",
        tls = (s.security?.lowercase() == "tls" || s.security?.lowercase() == "reality"),
        sni = s.sni ?: "", insecure = s.insecure || s.allowInsecure,
        alpn = s.alpnOverride ?: s.alpn ?: "", fingerprint = s.fingerprint ?: "",
        publicKey = s.publicKey ?: "", shortId = s.shortId ?: "", flow = s.flow ?: "",
        alterId = s.alterId, security = s.method?.takeIf { it.isNotEmpty() } ?: "auto",
        obfs = s.obfs ?: "", obfsPassword = s.obfsPassword ?: "",
        congestionControl = s.congestionControl ?: "", udpRelayMode = s.udpRelayMode ?: "",
    )

    /** One-sample quick verify of a single server (current-server fast path). */
    suspend fun verifyServerQuick(serverId: Long): Boolean = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext false
        try {
            val s = serverDao.getById(serverId) ?: return@withContext false
            val deep = ProbeCoreRunner(ctx).deepInspect(targetOf(s), durationSec = 1)
            val won = deep.samples.count { it.delayMs == 0 } == 0
            try { serverDao.recordOutcome(serverId, won, System.currentTimeMillis()) } catch (_: Exception) {}
            won
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            LogCollector.e("Repository", "verify $serverId failed: ${e.message}")
            try { serverDao.recordOutcome(serverId, false, System.currentTimeMillis()) } catch (_: Exception) {}
            false
        }
    }

    /**
     * Download up to [maxBytes] through the server's own probe core.
     * Returns (bytesRead, elapsedMs, mbPerSec). Liveness proof (32KB) runs winner-only.
     */
    suspend fun proofFetchBytes(serverId: Long, maxBytes: Int, url: String = "https://speed.cloudflare.com/__down?bytes=$maxBytes"): Triple<Long, Long, Double> = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext Triple(0L, 0L, 0.0)
        try {
            val s = serverDao.getById(serverId) ?: return@withContext Triple(0L, 0L, 0.0)
            val (bytes, ms) = ProbeCoreRunner(ctx).fetchViaProxy(targetOf(s), url = url, maxBytes = maxBytes)
            val mbps = if (ms > 0 && bytes > 0) bytes.toDouble() / 1024.0 / 1024.0 / (ms.toDouble() / 1000.0) else 0.0
            LogCollector.i("Repository", "proof $serverId: $bytes bytes in ${ms}ms (${"%.2f".format(mbps)} MB/s)")
            // Score liveness proofs only (32KB) — 512KB speed re-tests would double-count wins.
            if (maxBytes <= 32 * 1024) {
                try { serverDao.recordOutcome(serverId, bytes > 0, System.currentTimeMillis()) } catch (_: Exception) {}
            }
            Triple(bytes, ms, mbps)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            LogCollector.e("Repository", "proof $serverId failed: ${e.message}")
            try { serverDao.recordOutcome(serverId, false, System.currentTimeMillis()) } catch (_: Exception) {}
            Triple(0L, 0L, 0.0)
        }
    }

    /** Persistent success rate 0..1; new servers (0 runs) get 0.5 neutral so they keep their chance. */
    fun successRate(s: Server): Double =
        if (s.probeRuns <= 0) 0.5 else s.probeWins.toDouble() / s.probeRuns.toDouble()

    /**
     * Stage 2 of the unified pipeline — quick 3-URL SOCKS check (one sample per
     * URL) for the Top-K fastest alive servers of a profile.
     * Dead servers never enter here; each check is ~4s with early exit.
     * Calls [onResult] progressively per server: (serverId, shortLabel, fullVerdict).
     */
    suspend fun testDeepForTopK(
        profileId: Long,
        topK: Int = 12,
        onResult: suspend (serverId: Long, label: String, verdict: String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext
        val alive = serverDao.getByProfile(profileId)
            .filter { it.latencyMs > 0 && !it.isFakeInfo() }
            .sortedBy { it.latencyMs }
            .take(topK)
        if (alive.isEmpty()) return@withContext
        val runner = ProbeCoreRunner(ctx)
        for (s in alive) {
            ensureActive()
            try {
                val target = ProbeCoreRunner.ProbeTarget(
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
                val deep = runner.deepInspect(target, durationSec = 3)
                val fails = deep.samples.count { it.delayMs == 0 }
                val byUrl = deep.samples.groupBy { it.url }
                val deadUrl = byUrl.any { (_, v) -> v.isNotEmpty() && v.all { it.delayMs == 0 } }
                val label = when {
                    fails == 0 -> "✅"
                    deadUrl || fails >= 2 -> "❌"
                    else -> "⚠️"
                }
                onResult(s.id, label, deep.verdict)
                try { serverDao.recordOutcome(s.id, fails <= 1, System.currentTimeMillis()) } catch (_: Exception) {}
            } catch (e: Exception) {
                LogCollector.e("Repository", "quick deep ${s.id} failed: ${e.message}")
            }
        }
    }

    // ── Helpers ─────────────────────────────────────────────────

    private fun extractHost(url: String): String =
        try { url.toHttpUrlOrNull()?.host ?: url } catch (_: Exception) { url }

    companion object {
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().build()
    }
}

// Room withTransaction via androidx.room.withTransaction is used directly
