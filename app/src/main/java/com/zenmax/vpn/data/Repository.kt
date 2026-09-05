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
import kotlinx.coroutines.currentCoroutineContext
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
        // Timeout-marked (not dead) servers get a patient second pass below.
        val undecidedIds = mutableSetOf<Long>()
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
                // Batch DB updates in one transaction per chunk — single Flow emission, no flicker.
                // Timeout ("unknown") marks failed-for-routing via updateProbeTimeout WITHOUT
                // touching success-rate counters; real deaths score a loss as before.
                db.withTransaction {
                    val nowT = System.currentTimeMillis()
                    for (o in outcomes) {
                        if (o.delayMs == 0 && isTimeoutish(o.error)) {
                            serverDao.updateProbeTimeout(o.serverId, nowT, "probe-core")
                            undecidedIds.add(o.serverId)
                        } else {
                            serverDao.updateProbeResult(
                                o.serverId, o.delayMs, nowT, "probe-core"
                            )
                            undecidedIds.remove(o.serverId)
                        }
                    }
                }
                for (o in outcomes) {
                    onProgress(ProbeResult(o.serverId, o.delayMs, true, o.error))
                }
                // clear spinner for this chunk before next chunk starts
                serverDao.clearTesting(chunk.map { it.id })
                LogCollector.i("Repository", "probe-core chunk ${chunk.size}: ${outcomes.count { it.delayMs > 0 }} alive")
            }
            // Patient second pass (weak-signal fix): undecided servers (timeout, NOT dead)
            // get one slow run — 12s deadline, NO adaptive exit. Pass-1 already delivered
            // fast results (early-connect fired from them), so this patience costs the
            // user nothing. Skipped entirely when pass-1 decided everything.
            if (undecidedIds.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                LogCollector.i("Repository", "probe: patient pass-2 for ${undecidedIds.size} undecided")
                val retryTargets = serverDao.getByProfile(profileId)
                    .filter { it.id in undecidedIds }
                    .map { targetOf(it) }
                serverDao.setTesting(undecidedIds.toList())
                try {
                    val retryOutcomes = runner.probe(retryTargets, timeoutMs = 12_000, adaptiveExit = false)
                    db.withTransaction {
                        val nowT = System.currentTimeMillis()
                        for (o in retryOutcomes) {
                            if (o.delayMs == 0 && isTimeoutish(o.error)) {
                                serverDao.updateProbeTimeout(o.serverId, nowT, "probe-core-pass2")
                            } else {
                                serverDao.updateProbeResult(o.serverId, o.delayMs, nowT, "probe-core-pass2")
                            }
                        }
                    }
                    for (o in retryOutcomes) {
                        onProgress(ProbeResult(o.serverId, o.delayMs, true, o.error))
                    }
                    LogCollector.i("Repository", "probe pass-2 done: ${retryOutcomes.count { it.delayMs > 0 }}/${retryOutcomes.size} revived")
                } finally {
                    serverDao.clearTesting(undecidedIds.toList())
                }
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
        // Per-candidate timeout-only flags for neutral scoring (weak-signal fix).
        val gateTimeoutOnly = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
        fun markGateTimeout(sid: Long, deep: ProbeCoreRunner.DeepInspection) {
            val f = deep.samples.filter { it.delayMs == 0 }
            gateTimeoutOnly[sid] = f.isNotEmpty() && f.all { isTimeoutish(it.error) }
        }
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
                        markGateTimeout(s.id, deep)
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
                    markGateTimeout(s.id, deep)
                    Triple(s, fails, maxD)
                } catch (e: Exception) {
                    LogCollector.e("Repository", "serial gate ${s.id} failed: ${e.message}")
                    Triple(s, Int.MAX_VALUE, Int.MAX_VALUE)
                }
            }
        }
        val strict = scoredAll.filter { it.second <= 1 }.sortedWith(compareBy({ it.second }, { it.third })).map { it.first }
        // Best-effort fallback (weak-signal fix): a strict-empty gate must not mean "no
        // server" while slow-but-usable ones exist — return fewest-fails ordering and let
        // the 32KB proof (final bar in the caller) decide. Core-crashed entries excluded.
        val ranked = if (strict.isNotEmpty()) {
            strict
        } else {
            val effort = scoredAll.filter { it.second != Int.MAX_VALUE }.sortedWith(compareBy({ it.second }, { it.third })).map { it.first }
            if (effort.isNotEmpty()) LogCollector.i("Repository", "gate: strict empty — best-effort fallback ${effort.map { it.name }}")
            effort
        }
        // Score gate outcomes so success rate learns every auto run — except
        // timeout-only failures ("unknown", neutral).
        val nowGate = System.currentTimeMillis()
        for ((s, fails, _) in scoredAll) {
            if (fails > 1 && gateTimeoutOnly[s.id] == true) {
                LogCollector.i("Repository", "gate ${s.id} timeout-only — neutral")
            } else {
                try { serverDao.recordOutcome(s.id, fails <= 1, nowGate) } catch (_: Exception) {}
            }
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
            // Timeout-only is "unknown": fail the path but don't punish the rate.
            val failed = deep.samples.filter { it.delayMs == 0 }
            if (failed.isNotEmpty() && failed.all { isTimeoutish(it.error) }) {
                LogCollector.i("Repository", "verify $serverId timeout-only — neutral, rate untouched")
            } else {
                try { serverDao.recordOutcome(serverId, won, System.currentTimeMillis()) } catch (_: Exception) {}
            }
            won
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            LogCollector.e("Repository", "verify $serverId failed: ${e.message}")
            if (!isTimeoutish(e.message)) {
                try { serverDao.recordOutcome(serverId, false, System.currentTimeMillis()) } catch (_: Exception) {}
            } else {
                LogCollector.i("Repository", "verify $serverId timeout exception — neutral")
            }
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
            // Score wins only (32KB) — a failed proof is ambiguous (slow link vs dead
            // server); stage-1/gate/deep already punish real deaths. 512KB speed
            // re-tests never scored (would double-count wins).
            if (maxBytes <= 32 * 1024 && bytes > 0) {
                try { serverDao.recordOutcome(serverId, true, System.currentTimeMillis()) } catch (_: Exception) {}
            }
            Triple(bytes, ms, mbps)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            LogCollector.e("Repository", "proof $serverId failed: ${e.message}")
            if (!isTimeoutish(e.message)) {
                try { serverDao.recordOutcome(serverId, false, System.currentTimeMillis()) } catch (_: Exception) {}
            }
            Triple(0L, 0L, 0.0)
        }
    }

    /**
     * CAREFUL-SPEED: verify + proof on ONE core (one startup instead of two).
     * Scoring is identical to verifyServerQuick + proofFetchBytes called in
     * sequence: verify win recorded, proof win recorded only for <=32KB wins,
     * verify loss recorded, timeout-only stays neutral. Same verdicts, less wait.
     * Returns (verified, proofBytes).
     */
    suspend fun verifyAndProof(serverId: Long, maxBytes: Int = 32 * 1024): Pair<Boolean, Long> = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext false to 0L
        try {
            val s = serverDao.getById(serverId) ?: return@withContext false to 0L
            val nowV = System.currentTimeMillis()
            val (verified, bytes, verr) = ProbeCoreRunner(ctx).verifyAndProof(targetOf(s))
            if (!verified) {
                if (verr != null && isTimeoutish(verr)) {
                    LogCollector.i("Repository", "verifyAndProof $serverId timeout-only — neutral, rate untouched")
                } else {
                    try { serverDao.recordOutcome(serverId, false, nowV) } catch (_: Exception) {}
                }
                return@withContext false to 0L
            }
            try { serverDao.recordOutcome(serverId, true, nowV) } catch (_: Exception) {}
            LogCollector.i("Repository", "verifyAndProof $serverId: verified + $bytes proof bytes on one core")
            if (maxBytes <= 32 * 1024 && bytes > 0) {
                try { serverDao.recordOutcome(serverId, true, nowV) } catch (_: Exception) {}
            }
            true to bytes
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            LogCollector.e("Repository", "verifyAndProof $serverId failed: ${e.message}")
            if (!isTimeoutish(e.message)) {
                try { serverDao.recordOutcome(serverId, false, System.currentTimeMillis()) } catch (_: Exception) {}
            } else {
                LogCollector.i("Repository", "verifyAndProof $serverId timeout exception — neutral")
            }
            false to 0L
        }
    }

    /** Persistent success rate 0..1; new servers (0 runs) get 0.5 neutral so they keep their chance. */
    fun successRate(s: Server): Double =
        if (s.probeRuns <= 0) 0.5 else s.probeWins.toDouble() / s.probeRuns.toDouble()

    /** Timeout means "unknown", not dead. RST/refused/failed-connect means dead.
     * NOTE: deepInspect rewrites pure timeouts as "timeout/RST" and refusals as
     * "RST/timeout" — word order is the signal. */
    private fun isTimeoutish(err: String?): Boolean {
        if (err == null) return false
        val e = err.lowercase()
        if (e.contains("refused") || e.contains("failed to connect")) return false
        if (e == "rst/timeout") return false
        return e.contains("timeout") || e.contains("timed out") || e.contains("no result")
    }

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
                // Timeout-only failures are "unknown": skip scoring so slow weak-signal
                // servers don't accumulate losses. Real deaths (refused/RST) score a loss.
                val failedDeep = deep.samples.filter { it.delayMs == 0 }
                val timeoutsOnly = failedDeep.isNotEmpty() && failedDeep.all { isTimeoutish(it.error) }
                if (fails <= 1 || !timeoutsOnly) {
                    try { serverDao.recordOutcome(s.id, fails <= 1, System.currentTimeMillis()) } catch (_: Exception) {}
                } else {
                    LogCollector.i("Repository", "quick deep ${s.id} timeout-only — neutral")
                }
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
