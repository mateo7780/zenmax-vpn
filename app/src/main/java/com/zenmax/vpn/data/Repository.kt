package com.zenmax.vpn.data

import android.content.Context
import com.zenmax.vpn.engine.ProbeResult
import com.zenmax.vpn.log.LogCollector
import com.zenmax.vpn.data.isAliveFresh
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.cloud.ConfigCloud
import com.zenmax.vpn.parser.SubscriptionParser
import com.zenmax.vpn.service.ProbeCoreRunner
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

// Serializes the syncSubscription resolve-or-create phase (getByUrl + insert)
// across concurrent syncs so two racers can't insert duplicate profiles.
private val syncResolveMutex = Mutex()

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

    // ── Server CRUD ────────────────────────────────────────────
    /** Ordered DoH providers for dial-time hostname resolution (auto → race winner). Fail-safe default. */
    private suspend fun dialProviders(): List<DnsBootstrap.Provider> = try {
        val c = context
        if (c != null) DnsBootstrap.dialProviders(c) else listOf(DnsBootstrap.CLOUDFLARE)
    } catch (_: Exception) { listOf(DnsBootstrap.CLOUDFLARE) }

    suspend fun getServer(id: Long): Server? = withContext(Dispatchers.IO) { serverDao.getById(id) }
    suspend fun getAllServers(): List<Server> = withContext(Dispatchers.IO) { serverDao.getAll() }
    suspend fun getServersByProfile(profileId: Long): List<Server> = withContext(Dispatchers.IO) { serverDao.getByProfile(profileId) }

    suspend fun addServer(server: Server): Long = withContext(Dispatchers.IO) { serverDao.insert(server) }

    suspend fun deleteServer(serverId: Long) = withContext(Dispatchers.IO) {
        serverDao.getById(serverId)?.let { serverDao.delete(it) }
    }

    suspend fun selectServer(serverId: Long) = withContext(Dispatchers.IO) { serverDao.selectById(serverId) }
    suspend fun getSelectedServer(): Server? = withContext(Dispatchers.IO) { serverDao.getSelected() }

    // A6: getFastestServer deleted (zero callers) — the ONE pick is
    // pickByScore in ServerFilter (score order, alive-fresh gated).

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
        val servers = rawServers

        // Empty fetch must NOT wipe existing servers + syncMeta.
        if (servers.isEmpty()) return@withContext Result.failure(
            IllegalStateException("empty subscription result — keeping existing servers")
        )

        // Resolve or create profile (serialized: getByUrl + insert must be atomic)
        val pid: Long = syncResolveMutex.withLock {
            when {
                profileId != null -> profileId
                else -> {
                    val existing = profileDao.getByUrl(url)
                    if (existing != null) existing.id else profileDao.insert(
                        Profile(name = profileName ?: extractHost(url), url = url)
                    )
                }
            }
        }

        // RC-06: serialize concurrent syncs on same profile
        // F0 score-preserving merge: match incoming rows to stored rows by
        // dedupeKey and CARRY scores/latency/selection — a refresh must never
        // wipe proof. Vanished rows are deleted (+ stats die with the row).
        val syncRes = syncProfileServers(pid, servers)
        LogCollector.i(
            "Repository",
            "sync $pid: kept=${syncRes.kept} added=${syncRes.added} removed=${syncRes.removed}"
        )

        Result.success(serverDao.getByProfile(pid))
    }

    /** Score-preserving merge of a fresh fetch into a profile (F0). */
    data class SyncResult(val kept: Int, val added: Int, val removed: Int)

    suspend fun syncProfileServers(profileId: Long, incoming: List<Server>): SyncResult =
        withContext(Dispatchers.IO) {
            mutexFor(profileId).withLock {
                val existing = serverDao.getByProfile(profileId)
                val byKey = existing.associateBy { it.dedupeKey() }
                var kept = 0
                val merged = incoming.map { inc ->
                    val old = byKey[inc.dedupeKey()]
                    if (old == null) {
                        inc.copy(profileId = profileId, id = 0)
                    } else {
                        kept++
                        inc.copy(
                            profileId = profileId, id = old.id,
                            latencyMs = old.latencyMs,
                            latencyTestedAt = old.latencyTestedAt,
                            lastProbeSource = old.lastProbeSource,
                            latencyDirty = old.latencyDirty,
                            probeRuns = old.probeRuns,
                            probeWins = old.probeWins,
                            lastWinAt = old.lastWinAt,
                            isSelected = old.isSelected
                        )
                    }
                }
                val incomingKeys = incoming.map { it.dedupeKey() }.toSet()
                val removed = existing.count { it.dedupeKey() !in incomingKeys }
                db.withTransaction {
                    serverDao.deleteByProfile(profileId)
                    if (merged.isNotEmpty()) serverDao.insertAll(merged)
                    val hash = merged.hashCode().toString()
                    profileDao.updateSyncMeta(profileId, System.currentTimeMillis(), merged.size, hash)
                }
                SyncResult(kept, merged.size - kept, removed)
            }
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
     * REAL protocol-level probe (Karing-style): boots a temporary sing-box core
     * (no TUN, no VPN permission needed) with one outbound per server and issues
     * real urlTest() calls. A server only gets a delay if the FULL protocol
     * handshake succeeds through the proxy — exactly what auto-connect needs.
     *
     * No fallback — if the probe core fails, the error is propagated so the UI
     * can show "VPN required" instead of silently returning fake TCP pings.
     */
    /**
     * TCP pre-screen: raw socket connect (no core, no TLS) with bounded
     * concurrency. Returns (open ids, refused ids). Cheap negative filter —
     * never used as a positive verdict (TCP-open still needs the real
     * handshake in stage-1). Refused = actively dead; anything else
     * non-open (timeout/filtered) stays neutral.
     */
    private suspend fun tcpPrescreen(
        servers: List<Server>,
        timeoutMs: Int = 3000,
        concurrency: Int = 128,
        // Live sweep visibility: flushed with swept ids as the sweep runs,
        // so the UI spinner (⏳) climbs during the sweep instead of staying
        // dark for tens of seconds on big subs.
        markSwept: (suspend (List<Long>) -> Unit)? = null,
    ): Pair<Set<Long>, Set<Long>> = withContext(Dispatchers.IO) {
        if (servers.isEmpty()) return@withContext emptySet<Long>() to emptySet()
        // DoH bootstrap: resolve via pinned-provider DoH (never system DNS),
        // so poisoned DNS can't sink the sweep. Bounded by the socket sem
        // below; results cached per process. Fail-open per host.
        val providers = dialProviders()
        val sem = kotlinx.coroutines.sync.Semaphore(concurrency)
        val open = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val refused = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val sweptCount = java.util.concurrent.atomic.AtomicInteger(0)
        val sweptBatch = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        suspend fun flushSwept() {
            val batch = mutableListOf<Long>()
            while (true) { batch.add(sweptBatch.poll() ?: break) }
            if (batch.isNotEmpty()) try { markSwept?.invoke(batch) } catch (_: Exception) {}
        }
        supervisorScope {
            servers.map { s ->
                async {
                    sem.withPermit {
                        try {
                            ensureActive()
                            val dialHost = DnsBootstrap.resolveHost(s.host, providers)
                            java.net.Socket().use { sock ->
                                sock.connect(java.net.InetSocketAddress(dialHost, s.port), timeoutMs)
                                open.add(s.id)
                            }
                        } catch (e: Exception) {
                            // Actively refused (RST) = dead; timeouts/filtered stay
                            // neutral and are decided later (pass-2 / next run).
                            if ((e.message ?: "").contains("refused", ignoreCase = true)) refused.add(s.id)
                            Unit // statement, not expression: try-value feeds withPermit
                        } finally {
                            sweptBatch.add(s.id)
                            if (sweptCount.incrementAndGet() % 100 == 0) flushSwept()
                        }
                    }
                }
            }.forEach {
                try { it.await() } catch (_: Exception) {}
            }
        }
        flushSwept()
        open to refused
    }

    /**
     * TCP ping sweep (F1/F0): raw socket connect timing per server, bounded
     * concurrency, cancellable, with n/N progress. Returns one row per
     * server: tcpMs = connect ms, null = refused/timeout/filtered.
     * NEVER a verdict — TCP-open still needs the real handshake; it only
     * ORDERS verification (tcping-fastest first).
     */
    data class TcpingResult(val serverId: Long, val tcpMs: Int?)

    suspend fun tcping(
        servers: List<Server>,
        timeoutMs: Int = 3000,
        concurrency: Int = 64,
        onSwept: (suspend (done: Int, total: Int) -> Unit)? = null,
    ): List<TcpingResult> = withContext(Dispatchers.IO) {
        if (servers.isEmpty()) return@withContext emptyList()
        val providers = dialProviders()
        val sem = kotlinx.coroutines.sync.Semaphore(concurrency)
        val out = java.util.concurrent.ConcurrentHashMap<Long, Int?>()
        val swept = java.util.concurrent.atomic.AtomicInteger(0)
        val total = servers.size
        supervisorScope {
            servers.map { s ->
                async {
                    sem.withPermit {
                        try {
                            ensureActive()
                            val dialHost = DnsBootstrap.resolveHost(s.host, providers)
                            val start = System.nanoTime()
                            try {
                                java.net.Socket().use { sock ->
                                    sock.connect(java.net.InetSocketAddress(dialHost, s.port), timeoutMs)
                                }
                                out[s.id] = ((System.nanoTime() - start) / 1_000_000).toInt().coerceAtLeast(1)
                            } catch (_: Exception) {
                                out[s.id] = null
                            }
                        } catch (e: CancellationException) { throw e } catch (_: Exception) {
                            out[s.id] = null
                        } finally {
                            val d = swept.incrementAndGet()
                            try { onSwept?.invoke(d, total) } catch (_: Exception) {}
                        }
                    }
                }
            }.forEach {
                try { it.await() } catch (_: Exception) {}
            }
        }
        servers.map { TcpingResult(it.id, out[it.id]) }
    }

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
        // Smart cache: proven winners stay fresh minutes, everything else seconds.
        // A winner that died is caught by fast-path verify (self-healing) —
        // it just costs one check, while skipping hundreds of re-tests.
        val nowMs = System.currentTimeMillis()
        // The selected server is NEVER replayed as fresh — it is always
        // re-tested (one server, cheap). Otherwise a dead connected server
        // keeps its old ping forever and auto trusts the rumor.
        val selId = try { serverDao.getSelected()?.id } catch (_: Exception) { null }
        val (fresh, stale) = realServers.partition { s ->
            if (s.id == selId) false
            else if ((s.latencyMs ?: 0) <= 0) false
            else if (s.probeWins >= 2 && successRate(s) >= 0.6 && nowMs - s.latencyTestedAt < 60_000) true
            else nowMs - s.latencyTestedAt < 15_000
        }
        for (f in fresh) {
            // Fresh implies a stored positive ping (partition above).
            onProgress(ProbeResult(f.id, f.latencyMs ?: 0, true, null))
        }
        if (fresh.isNotEmpty()) {
            LogCollector.i("Repository", "probe: reused ${fresh.size} fresh results, probing ${stale.size} stale")
        }
        if (stale.isEmpty()) return true
        // Timeout-marked (not dead) servers get a patient second pass below.
        val undecidedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        // Core-trouble flag (#2): if any chunk's core failed to start, sibling
        // chunks' all-dead verdicts are suspect (broken core, not dead servers)
        // -> written neutral (no loss scored), never as dead.
        val coreTroubled = java.util.concurrent.atomic.AtomicBoolean(false)
        // A1: no fast-head special-case — every stale server takes the same
        // chunked path below (per-chunk screen + core + pass-2). The unified
        // early trigger fires from the streamed results instead.
        val remaining = stale
        if (remaining.isEmpty() && undecidedIds.isEmpty()) return true
        // Chunked TCP prescreen — NO full upfront sweep: each chunk screens
        // its own members right before its core test, so the first real chunk
        // starts in seconds instead of after a ~1797-wide sweep. A 3s TCP
        // failure means the sing-box dial would fail too — TCP-dead is marked
        // timeout-neutral (undecided, pass-2 decides), no core spent.
        // DO NOT reset latencies up-front — if probe fails mid-way all pings would
        // become 0 and the unified winner would stay null forever. Each outcome
        // overwrites its own slot via updateProbeResult (including 0 for dead).
        // Adaptive chunk: 2 cores x 30 = light for 1GB/500MB (was 3x60)
        val CHUNK = when {
            remaining.size > 1200 -> 60
            remaining.size > 600 -> 40
            else -> 30
        }
        val runner = ProbeCoreRunner(ctx)
        // (undecidedIds declared above — head timeouts already feed pass-2.)
        // Callbacks may arrive from 2 parallel chunks — the unified early
        // trigger claims with a single atomic (one verify per probe max);
        // chunks run 2-way parallel on the pooled bulk cores. Verify work
        // (early/winner/watchdog) owns a separate lane (useVerify), so bulk
        // never starves it and no lane juggling is needed.
        val chunkSlots = kotlinx.coroutines.sync.Semaphore(2)
        try {
            supervisorScope {
                remaining.chunked(CHUNK).map { chunk ->
                    async {
                        chunkSlots.withPermit {
                            try {
                                // per-chunk spinner — never mark 2000 servers as testing at once
                                serverDao.setTesting(chunk.map { it.id })
                                // Per-chunk TCP screen (chunked prescreen): this chunk's
                                // own members are screened right before its core test.
                                // 64 sockets per chunk — two parallel chunks share the
                                // old 128-wide socket budget (1GB-phone safe).
                                val (openIds, refusedIds) = tcpPrescreen(chunk, concurrency = 64,
                                    markSwept = { ids -> try { serverDao.setTesting(ids) } catch (_: Exception) {} }
                                )
                                val tcpDeadChunk = chunk.filter { it.id !in openIds }
                                if (tcpDeadChunk.isNotEmpty()) {
                                    val nowD = System.currentTimeMillis()
                                    // Refused (RST) is dead now; true timeouts stay
                                    // neutral in undecidedIds for pass-2 / next run.
                                    val (tcpRefused, tcpTimeout) = tcpDeadChunk.partition { it.id in refusedIds }
                                    db.withTransaction {
                                        for (d in tcpRefused) {
                                            serverDao.updateProbeResult(d.id, -1, nowD, "tcp-screen-refused")
                                            // F: same verdict per-net (same outer transaction).
                                            try { netKeyNow()?.let { netStatDao.recordOutcome(d.id, it, false, nowD) } } catch (_: Exception) {}
                                            undecidedIds.remove(d.id)
                                        }
                                        for (d in tcpTimeout) {
                                            serverDao.updateProbeTimeout(d.id, nowD, "tcp-screen")
                                            undecidedIds.add(d.id)
                                        }
                                    }
                                    for (d in tcpRefused) {
                                        onProgress(ProbeResult(d.id, 0, true, "connection refused"))
                                    }
                                    for (d in tcpTimeout) {
                                        onProgress(ProbeResult(d.id, 0, true, "no result (timeout)"))
                                    }
                                    kotlinx.coroutines.yield()
                                }
                                val screened = chunk.filter { it.id in openIds }
                                if (screened.isEmpty()) {
                                    LogCollector.i("Repository", "probe-core chunk ${chunk.size}: all TCP-dead — core skipped")
                                    try { serverDao.clearTesting(chunk.map { it.id }) } catch (_: Exception) {}
                                } else {
                                // DoH bootstrap for core dials (fail-open per host; cache shared with prescreen).
                                val chunkProvs = dialProviders()
                                val dialHosts = coroutineScope {
                                    screened.map { s -> async { s.id to DnsBootstrap.resolveHost(s.host, chunkProvs) } }.awaitAll().toMap()
                                }
                                val targets = screened.map { s ->
                                    ProbeCoreRunner.ProbeTarget(
                                        serverId = s.id,
                                        name = s.name,
                                        host = dialHosts[s.id] ?: s.host,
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
                                        rawUri = s.rawUri,
                                    )
                                }
                                // Pass-1 deadline 3s (was 5s): pass-2 catches timeouts.
                                // Live streaming: alive results accumulate and flush
                                // to the DB in batches (1s / 20 ids, ONE
                                // transaction per batch = one Flow emission) —
                                // no per-server emission storm on 1000+ subs.
                                // Chunk-end below skips already-streamed ids (no
                                // double scoring: updateProbeResult bumps
                                // probeRuns/probeWins).
                                val streamedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
                                val pendingLive = HashMap<Long, Int>()
                                var lastLiveFlushMs = 0L
                                suspend fun flushLive(force: Boolean = false) {
                                    if (pendingLive.isEmpty()) return
                                    val nowF = System.currentTimeMillis()
                                    if (!force && pendingLive.size < 20 && nowF - lastLiveFlushMs < 1_000) return
                                    // F: batch scores global AND per-net.
                                    recordBulkBatch(pendingLive.toMap(), nowF, "probe-core-live")
                                    pendingLive.clear()
                                    lastLiveFlushMs = nowF
                                }
                                val outcomes = runner.probe(targets, timeoutMs = timeoutMs,
                                    onFirstSeen = { sid, d ->
                                        streamedIds.add(sid)
                                        undecidedIds.remove(sid)
                                        pendingLive[sid] = d
                                        try { flushLive() } catch (_: Exception) {}
                                        // Verify runs on its own lane — safe
                                        // to notify inline here.
                                        onProgress(ProbeResult(sid, d, true, null))
                                    }
                                )
                                // Drain the batch BEFORE chunk-end: streamed ids
                                // are skipped there, so an unflushed batch would
                                // be lost silently.
                                try { flushLive(force = true) } catch (_: Exception) {}
                                // Batch DB updates in one transaction per chunk — single Flow emission, no flicker.
                                // Timeout ("unknown") marks failed-for-routing via updateProbeTimeout WITHOUT
                                // touching success-rate counters; real deaths score a loss as before.
                                // Already-streamed alive ids are skipped (written live above).
                                db.withTransaction {
                                    val nowT = System.currentTimeMillis()
                                    val troubled = coreTroubled.get()
                                for (o in outcomes) {
                                        if (o.serverId in streamedIds) continue
                                        if (o.delayMs == 0 && (isTimeoutish(o.error) || troubled)) {
                                            serverDao.updateProbeTimeout(o.serverId, nowT, "probe-core")
                                            undecidedIds.add(o.serverId)
                                        } else {
                                            serverDao.updateProbeResult(
                                                o.serverId, o.delayMs, nowT, "probe-core"
                                            )
                                            // F: same verdict per-net (same outer transaction).
                                            try { netKeyNow()?.let { netStatDao.recordOutcome(o.serverId, it, o.delayMs > 0, nowT) } } catch (_: Exception) {}
                                            undecidedIds.remove(o.serverId)
                                        }
                                    }
                                }
                                // Notify inline: verify work runs on its own
                                // lane, so this never wedges the bulk slots.
                                for (o in outcomes) {
                                    if (o.serverId in streamedIds) continue
                                    onProgress(ProbeResult(o.serverId, o.delayMs, true, o.error))
                                }
                                // clear spinner for this chunk
                                serverDao.clearTesting(chunk.map { it.id })
                                val cAlive = outcomes.count { it.delayMs > 0 }
                                val cTimeout = outcomes.count { it.delayMs == 0 && isTimeoutish(it.error) }
                                LogCollector.i("Repository", "probe-core chunk ${screened.size}/${chunk.size}: $cAlive alive (timeout=$cTimeout dead=${screened.size - cAlive - cTimeout})")
                                } // end screened non-empty (else: all TCP-dead, already cleared)
                            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                                // One bad chunk never kills the run (bad-apple isolation).
                                // But a core-level failure poisons verdicts run-wide -> neutral.
                                coreTroubled.set(true)
                                LogCollector.e("Repository", "probe chunk failed isolated: ${e.message}")
                                try { serverDao.clearTesting(chunk.map { it.id }) } catch (_: Exception) {}
                            }
                        }
                    }
                }.forEach {
                    try { it.await() } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                }
            }
            // Patient second pass DISABLED for speed on large subs (was 5s, now off).
            // Undecided stays neutral and will be retried as stale next run.
            // get one slow run — 5s deadline, NO adaptive exit. Pass-1 already delivered
            // fast results (early-connect fired from them), so this patience costs the
            // user nothing. Skipped entirely when pass-1 decided everything.
            if (false && undecidedIds.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                LogCollector.i("Repository", "probe: patient pass-2 for ${undecidedIds.size} undecided")
                val retryTargets = serverDao.getByProfile(profileId)
                    .filter { it.id in undecidedIds }
                    .map { targetOf(it) }
                serverDao.setTesting(undecidedIds.toList())
                try {
                    val retryOutcomes = runner.probe(retryTargets, timeoutMs = 5_000, adaptiveExit = false)
                    db.withTransaction {
                        val nowT = System.currentTimeMillis()
                        val troubled2 = coreTroubled.get()
                        for (o in retryOutcomes) {
                            if (o.delayMs == 0 && (isTimeoutish(o.error) || troubled2)) {
                                serverDao.updateProbeTimeout(o.serverId, nowT, "probe-core-pass2")
                            } else {
                                serverDao.updateProbeResult(o.serverId, o.delayMs, nowT, "probe-core-pass2")
                            }
                        }
                    }
                    for (o in retryOutcomes) {
                        onProgress(ProbeResult(o.serverId, o.delayMs, true, o.error))
                    }
                    val revived = retryOutcomes.count { it.delayMs > 0 }
                    val stillTimeout = retryOutcomes.count { it.delayMs == 0 && isTimeoutish(it.error) }
                    LogCollector.i("Repository", "probe pass-2 done: $revived/${retryOutcomes.size} revived (timeout=$stillTimeout dead=${retryOutcomes.size - revived - stillTimeout} troubled=${coreTroubled.get()})")
                } finally {
                    serverDao.clearTesting(undecidedIds.toList())
                }
            }
            val total = serverDao.getByProfile(profileId)
            LogCollector.i("Repository", "probe-core done: ${total.count { (it.latencyMs ?: 0) > 0 }}/${total.size} alive")
            return true
        } catch (e: Exception) {
            LogCollector.e("Repository", "probe-core FAILED: ${e.message} — no fallback (tunnel-only)")
            throw e
        } finally {
            // Root fix item 4: cleanup must survive cancellation — a
            // cancelled scope would abort this suspend call and leave ghost
            // spinners (stuck testing flags) behind.
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    serverDao.clearAllTesting()
                }
            } catch (_: Exception) {}
        }
    }

    // A1: gate round deleted — winner selection is explicit now (F1/F0
    // sheets and manager rows verify on demand). No auto publish machines.

    private fun targetOf(s: Server, dialHost: String? = null): ProbeCoreRunner.ProbeTarget = ProbeCoreRunner.ProbeTarget(
        serverId = s.id, name = s.name, host = dialHost ?: s.host, port = s.port,
        protocol = s.normalizedProtocol, uuid = s.uuid ?: "", password = s.password ?: s.uuid ?: "",
        method = s.method ?: "", network = s.network ?: "tcp", headerType = s.headerType ?: "",
        hostHeader = s.hostHeader ?: "", path = s.path ?: "",
        tls = (s.security?.lowercase() == "tls" || s.security?.lowercase() == "reality"),
        sni = s.sni ?: "", insecure = s.insecure || s.allowInsecure,
        alpn = s.alpnOverride ?: s.alpn ?: "", fingerprint = s.fingerprint ?: "",
        publicKey = s.publicKey ?: "", shortId = s.shortId ?: "", flow = s.flow ?: "",
        alterId = s.alterId, security = s.method?.takeIf { it.isNotEmpty() } ?: "auto",
        obfs = s.obfs ?: "", obfsPassword = s.obfsPassword ?: "",
        congestionControl = s.congestionControl ?: "", udpRelayMode = s.udpRelayMode ?: "", rawUri = s.rawUri,
    )

    /** One-sample quick verify of a single server (current-server fast path). */
    suspend fun verifyServerQuick(serverId: Long): Boolean = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext false
        try {
            val s = serverDao.getById(serverId) ?: return@withContext false
            val deep = ProbeCoreRunner(ctx).deepInspect(targetOf(s, DnsBootstrap.resolveHost(s.host, dialProviders())), durationSec = 1)
            val won = deep.samples.count { it.delayMs == 0 } == 0
            // Timeout-only is "unknown": fail the path but don't punish the rate.
            val failed = deep.samples.filter { it.delayMs == 0 }
            if (failed.isNotEmpty() && failed.all { isTimeoutish(it.error) }) {
                LogCollector.i("Repository", "verify $serverId timeout-only — neutral, rate untouched")
            } else {
                scoreOutcome(serverId, won)
            }
            won
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            LogCollector.e("Repository", "verify $serverId failed: ${e.message}")
            if (!isTimeoutish(e.message)) {
                scoreOutcome(serverId, false)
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
            val (bytes, ms) = ProbeCoreRunner(ctx).fetchViaProxy(targetOf(s, DnsBootstrap.resolveHost(s.host, dialProviders())), url = url, maxBytes = maxBytes)
            val mbps = if (ms > 0 && bytes > 0) bytes.toDouble() / 1024.0 / 1024.0 / (ms.toDouble() / 1000.0) else 0.0
            LogCollector.i("Repository", "proof $serverId: $bytes bytes in ${ms}ms (${"%.2f".format(mbps)} MB/s)")
            // Score wins only (32KB) — a failed proof is ambiguous (slow link vs dead
            // server); stage-1/gate/deep already punish real deaths. 512KB speed
            // re-tests never scored (would double-count wins).
            if (maxBytes <= 32 * 1024 && bytes > 0) {
                scoreOutcome(serverId, true)
            }
            Triple(bytes, ms, mbps)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            LogCollector.e("Repository", "proof $serverId failed: ${e.message}")
            if (!isTimeoutish(e.message)) {
                scoreOutcome(serverId, false)
            }
            Triple(0L, 0L, 0.0)
        }
    }

    /**
     * CAREFUL-SPEED: verify + proof on ONE core (one startup instead of two).
     * Scoring records exactly ONE win (no fresh latency sample is stamped),
     * verify loss recorded, timeout-only stays neutral. Same verdicts, less wait.
     * Returns (verified, proofBytes).
     */
    suspend fun verifyAndProof(serverId: Long, maxBytes: Int = 32 * 1024): Pair<Boolean, Long> = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext false to 0L
        try {
            val s = serverDao.getById(serverId) ?: return@withContext false to 0L
            val nowV = System.currentTimeMillis()
            val (verified, bytes, verr, delayMs) = ProbeCoreRunner(ctx).verifyAndProof(targetOf(s, DnsBootstrap.resolveHost(s.host, dialProviders())))
            if (!verified) {
                if (verr != null && isTimeoutish(verr)) {
                    LogCollector.i("Repository", "verifyAndProof $serverId timeout-only — neutral, rate untouched")
                } else {
                    scoreOutcome(serverId, false, nowV)
                    // Card honesty: clean fail shows failed immediately (recordOutcome
                    // never touches latencyMs, so without this the card keeps the old ping).
                    // Sec A: clean fail shows failed immediately — recordOutcome
                    // never touches latencyMs, so without this the card keeps
                    // the old ping. Dead writers emit -1, never 0.
                    try { serverDao.touchLatency(serverId, -1, nowV, "verify") } catch (_: Exception) {}
                }
                return@withContext false to 0L
            }
            // Single win: write the verify sample to the card (touchLatency does
            // NOT touch success-rate counters — recordOutcome below already scored,
            // updateProbeResult here would double-count). Only with proof bytes:
            // reachable-but-no-traffic must not look alive-fresh.
            scoreOutcome(serverId, true, nowV)
            if (bytes > 0 && delayMs > 0) {
                try { serverDao.touchLatency(serverId, delayMs, nowV, "verify-single") } catch (_: Exception) {}
            }
            LogCollector.i("Repository", "verifyAndProof $serverId: verified + $bytes proof bytes on one core")
            true to bytes
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            LogCollector.e("Repository", "verifyAndProof $serverId failed: ${e.message}")
            if (!isTimeoutish(e.message)) {
                scoreOutcome(serverId, false)
            } else {
                LogCollector.i("Repository", "verifyAndProof $serverId timeout exception — neutral")
            }
            false to 0L
        }
    }

    /** Persistent success rate 0..1; new servers (0 runs) get 0.45 neutral — slightly below failed-once, above dead. */
    fun successRate(s: Server): Double =
        if (s.probeRuns <= 0) 0.45 else s.probeWins.toDouble() / s.probeRuns.toDouble()

    private val netStatDao get() = db.netStatDao()

    /** Active per-net key (`cell/<MNC>` | `wifi`), or null on cold/ambiguous keys. */
    private fun netKeyNow(): String? = try { ConfigCloud.netKeyNow() } catch (_: Exception) { null }

    /**
     * F: score one verify/proof verdict GLOBALLY and PER-NET.
     * Timeout-neutral paths skip both (same honesty rule either side).
     */
    private suspend fun scoreOutcome(serverId: Long, won: Boolean, at: Long = System.currentTimeMillis()) {
        try { serverDao.recordOutcome(serverId, won, at) } catch (_: Exception) {}
        try { netKeyNow()?.let { netStatDao.recordOutcome(serverId, it, won, at) } } catch (_: Exception) {}
    }

    /**
     * F: bulk verdict write — the global probe-result write PLUS the per-net
     * upsert when a key is active (one transaction). Timeout-unknown outcomes
     * must use updateProbeTimeout instead (neutral, no counters either side).
     */
    private suspend fun recordBulkBatch(writes: Map<Long, Int>, testedAt: Long, probeSource: String) {
        val key = netKeyNow()
        try {
            if (key == null) {
                serverDao.updateProbeResultsBatch(writes, testedAt, probeSource)
            } else {
                db.withTransaction {
                    for ((id, latency) in writes) {
                        serverDao.updateProbeResult(id, latency, testedAt, probeSource)
                        try { netStatDao.recordOutcome(id, key, latency > 0, testedAt) } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {}
    }

    /**
     * F: net-aware rate for RANKING — per-net wins/runs when the key is
     * qualified (cell: runs>=3, wifi: runs>=5, last win within 30d), else
     * the global rate. Cold/ambiguous keys behave exactly like today.
     * Tie-breaks (fresh latency, id) stay with the caller.
     */
    suspend fun rateFor(s: Server): Double {
        return try {
            val key = netKeyNow()
            if (key != null) {
                val row = try { netStatDao.get(s.id, key) } catch (_: Exception) { null }
                val need = if (key == "wifi") 5 else 3
                val cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000
                if (row != null && row.runs >= need && row.runs > 0 && row.lastWinAt >= cutoff) {
                    return row.wins.toDouble() / row.runs.toDouble()
                }
            }
            successRate(s)
        } catch (_: Exception) {
            successRate(s)
        }
    }

    /** Timeout means "unknown", not dead. RST/refused/failed-connect means dead.
     * NOTE: deepInspect rewrites pure timeouts as "timeout/RST" and refusals as
     * "RST/timeout" — word order is the signal. */
    private fun isTimeoutish(err: String?): Boolean {
        if (err == null) return false
        val e = err.lowercase()
        if (e.contains("refused") || e.contains("failed to connect")) return false
        if (e == "rst/timeout") return false
        // "deadline", "context deadline" are Go timeout signals — treat as unknown, not dead
        return e.contains("timeout") || e.contains("timed out") || e.contains("no result") || e.contains("deadline") || e.contains("context canceled")
    }

    // ── Helpers ─────────────────────────────────────────────────

    private fun extractHost(url: String): String =
        try { url.toHttpUrlOrNull()?.host ?: url } catch (_: Exception) { url }

    companion object {
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder().build()
    }
}

// Room withTransaction via androidx.room.withTransaction is used directly
