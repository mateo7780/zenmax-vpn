package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.data.Repository
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.engine.ProbeResult
import com.zenmax.vpn.parser.SubscriptionParser
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.room.withTransaction
import kotlinx.coroutines.flow.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Application-scoped CoroutineScope for probe operations.
 * Survives ViewModel clearing / navigation changes.
 */
object ProbeScope {
    private val supervisorJob = SupervisorJob()
    val scope: CoroutineScope = CoroutineScope(Dispatchers.Main + supervisorJob)
    fun cancelAll() { supervisorJob.cancelChildren() }
    /** True while a group probe runs — single tests must wait (shared core). */
    @Volatile var groupProbing: Boolean = false
}

class ProfilesViewModel(app: Application) : AndroidViewModel(app) {
    private val db = (app as ZenMaxApplication).database
    private val profileDao = db.profileDao()
    private val serverDao = db.serverDao()

    val profiles: StateFlow<List<Profile>> = profileDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    fun addProfile(name: String, url: String) {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val trimmedUrl = url.trim()
                require(trimmedUrl.startsWith("http")) { "URL must start with http(s)" }
                require(name.isNotBlank()) { "Name required" }
                val dup = profileDao.getByUrl(trimmedUrl)
                require(dup == null) { "این سابسکریپشن قبلاً اضافه شده (${dup?.name})" }
                val id = profileDao.insert(Profile(name = name.trim(), url = trimmedUrl))
                try {
                    val parser = SubscriptionParser()
                    val result = parser.fetchAndParse(trimmedUrl)
                    if (result.isSuccess) {
                        val servers = result.getOrNull().orEmpty().map { it.copy(profileId = id) }
                        serverDao.deleteByProfile(id)
                        if (servers.isNotEmpty()) serverDao.insertAll(servers)
                        profileDao.update(Profile(id = id, name = name.trim(), url = trimmedUrl, lastUpdated = System.currentTimeMillis(), serverCount = servers.size, contentHash = servers.hashCode().toString()))
                    } else {
                        _error.value = "Added but fetch failed: " + (result.exceptionOrNull()?.message ?: "unknown")
                    }
                } catch (e: Exception) {
                    _error.value = "Added but fetch failed: " + (e.message ?: "unknown")
                }
            } catch (e: Exception) {
                _error.value = e.message
            } finally { _isLoading.value = false }
        }
    }

    fun updateProfile(profile: Profile, newName: String, newUrl: String) {
        viewModelScope.launch {
            _error.value = null
            try {
                require(newName.isNotBlank()) { "Name required" }
                require(newUrl.trim().startsWith("http")) { "Invalid URL" }
                val clash = profileDao.getByUrl(newUrl.trim())
                require(clash == null || clash.id == profile.id) { "این لینک مال پروفایل «${clash?.name}» است" }
                profileDao.update(profile.copy(name = newName.trim(), url = newUrl.trim()))
            } catch (e: Exception) { _error.value = e.message }
        }
    }

    fun deleteProfile(profile: Profile) {
        viewModelScope.launch {
            serverDao.deleteByProfile(profile.id)
            profileDao.delete(profile)
        }
    }

    fun toggleProfileEnabled(profile: Profile) {
        viewModelScope.launch {
            val newVal = !profile.isEnabled
            profileDao.setEnabled(profile.id, newVal)
        }
    }

    fun refreshProfile(profile: Profile) {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val parser = SubscriptionParser()
                val result = parser.fetchAndParse(profile.url)
                if (result.isSuccess) {
                    val servers = result.getOrNull().orEmpty().map { it.copy(profileId = profile.id) }
                    serverDao.deleteByProfile(profile.id)
                    if (servers.isNotEmpty()) serverDao.insertAll(servers)
                    profileDao.update(profile.copy(lastUpdated = System.currentTimeMillis(), serverCount = servers.size, contentHash = servers.hashCode().toString()))
                } else {
                    _error.value = "Refresh failed: " + (result.exceptionOrNull()?.message ?: "unknown")
                }
            } catch (e: Exception) {
                _error.value = "Refresh failed: " + (e.message ?: "unknown")
            } finally { _isLoading.value = false }
        }
    }

    fun clearError() { _error.value = null }
    fun setProbeError(msg: String) { _probeError.value = msg }
    fun clearProbeError() { _probeError.value = null }

    // ── Real latency probe (⚡ button) — runs on Application scope ────────

    val probeResults = MutableStateFlow<List<ProbeResult>>(emptyList())
    private val _isProbing = MutableStateFlow(false)
    val isProbing: StateFlow<Boolean> = _isProbing

    private val _probingProfileIds = MutableStateFlow<Set<Long>>(emptySet())
    val probingProfileIds: StateFlow<Set<Long>> = _probingProfileIds

    private val _probeError = MutableStateFlow<String?>(null)
    val probeError: StateFlow<String?> = _probeError

    /** Stage-2 quick verdicts: serverId -> ✅/⚠️/❌ (Top-K of the last bulk probe). */
    private val _deepLabels = MutableStateFlow<Map<Long, String>>(emptyMap())
    val deepLabels: StateFlow<Map<Long, String>> = _deepLabels

    /** Fast-gate winner (verified) — Navigation auto-selects it. */
    private val _gatedWinner = MutableStateFlow<com.zenmax.vpn.data.Server?>(null)
    val gatedWinner: StateFlow<com.zenmax.vpn.data.Server?> = _gatedWinner
    fun clearGatedWinner() { _gatedWinner.value = null }
    /** Auto-probe verified target — Navigation auto-starts VPN when disconnected. Set only for auto probes. */
    private val _autoTarget = MutableStateFlow<com.zenmax.vpn.data.Server?>(null)
    val autoTarget: StateFlow<com.zenmax.vpn.data.Server?> = _autoTarget
    fun clearAutoTarget() { _autoTarget.value = null }
    /** Last probe start (any kind) — AutoProbe scenarios skip when fresh (<30s). */
    @Volatile var lastProbeStartMs: Long = 0L
        private set

    // RC-04: per-profile job map — no shared mutable Job refs
    private var activeProbeJob: Job? = null
    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private val probeGuardMutex = Mutex()
    @Volatile private var currentProbeIsAuto: Boolean = false
    // Auto retry-once: a failed AUTO probe retries itself a single time so one
    // transient core error doesn't strand the user on Home with no winner.
    // Manual probes never retry (user is watching and decides).
    @Volatile private var autoRetryUsed = false
    // Marks a retry run so its start doesn't reopen the retry budget (one retry ever per failure).
    @Volatile private var retryInFlight = false

    fun probeProfileServers(
        profileId: Long,
        timeoutMs: Long = 3_000,
        autoSelectFastest: Boolean = false,
        isAuto: Boolean = autoSelectFastest,
    ) {
        // Single-test globally — atomic with priority: auto can cancel manual
        ProbeScope.scope.launch {
            var shouldRun = false
            var shouldCancelManual = false
            var manualJobToCancel: Job? = null
            probeGuardMutex.withLock {
                val currentlyProbing = _probingProfileIds.value.isNotEmpty()
                val isManualRunning = currentlyProbing && !currentProbeIsAuto
                if (!currentlyProbing) {
                    _probingProfileIds.value = _probingProfileIds.value + profileId
                    currentProbeIsAuto = isAuto
                    shouldRun = true
                } else if (isAuto && isManualRunning) {
                    // Auto preempts manual
                    shouldCancelManual = true
                    manualJobToCancel = activeProbeJob ?: activeJobs.values.firstOrNull()
                    _probingProfileIds.value = _probingProfileIds.value + profileId
                    currentProbeIsAuto = true
                    shouldRun = true
                } else if (_probingProfileIds.value.contains(profileId)) {
                    // Same profile already probing
                    shouldRun = false
                } else {
                    // Different profile, single-test limit
                    _probeError.value = "تستی در حال اجراست — اول تست قبلی را لغو کنید"
                    shouldRun = false
                }
            }
            if (shouldCancelManual) {
                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "Auto preempts manual — cancelling previous")
                try { manualJobToCancel?.cancel() } catch (_: Exception) {}
                // Clear previous probing set except new one, and clear testing flags
                try { serverDao.clearAllTesting() } catch (_: Exception) {}
                // Give core 150ms to stop
                kotlinx.coroutines.delay(150)
            }
            if (!shouldRun) {
                if (!shouldCancelManual) {
                    val msg = if (_probingProfileIds.value.contains(profileId)) "Guard 6: already probing $profileId — skip" else "Single-test: blocked $profileId while ${_probingProfileIds.value} running"
                    com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", msg)
                }
                return@launch
            }
            val job = launch {
            _isProbing.value = true
            ProbeScope.groupProbing = true
            _probeError.value = null
            // A retry run consumes the budget; only a fresh run reopens it.
            if (retryInFlight) retryInFlight = false else autoRetryUsed = false
            _deepLabels.value = emptyMap()
            _gatedWinner.value = null
            _autoTarget.value = null
            lastProbeStartMs = System.currentTimeMillis()
            val app = getApplication<Application>() as ZenMaxApplication
            val repo = Repository(db, app)
            val results = mutableListOf<ProbeResult>()
            var errored: String? = null
            try {
                // Auto fast path: current server FIRST, before stage-1.
                // If the previously selected server still passes quick verify +
                // 32KB proof, keep it — skip the heavy full-probe entirely.
                // Cache (15s) still applies to the full path below.
                var currentKept: com.zenmax.vpn.data.Server? = null
                if (autoSelectFastest) {
                    try {
                        val pre = repo.getSelectedServer()
                        if (pre != null && pre.profileId == profileId) {
                            // One core for verify+proof (was two sequential cores).
                            val (ok, pb) = repo.verifyAndProof(pre.id)
                            if (ok && pb > 0) {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto fast path: current ${pre.name} healthy — keep, skip full probe")
                                currentKept = pre
                            } else if (!ok) {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto fast path: current ${pre.name} failed verify — full probe")
                            } else {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto fast path: current ${pre.name} failed proof — full probe")
                            }
                        }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "auto fast path failed: ${e.message}")
                    }
                }
                if (isAuto && currentKept != null) _autoTarget.value = currentKept
                // Success-rate fast lane: current failed — try Top-5 by persistent
                // success rate (verify + 32KB proof each) BEFORE the heavy full
                // probe. First passing candidate wins immediately (~5-10s).
                // Every try scores via verify/proof, so the rate keeps updating
                // even when the full probe is skipped. Stage-2 Top-12 below
                // refines the rest in background.
                var rateWinner: com.zenmax.vpn.data.Server? = null
                if (autoSelectFastest && currentKept == null) {
                    try {
                        val selId = repo.getSelectedServer()?.id
                        val cands = repo.getServersByProfile(profileId)
                            .filter { !it.isFakeInfo() && it.latencyMs > 0 && it.id != selId }
                            .sortedWith(compareByDescending<com.zenmax.vpn.data.Server> { repo.successRate(it) }.thenBy { it.latencyMs }.thenByDescending { it.lastWinAt })
                            .take(5)
                        for (cand in cands) {
                            ensureActive()
                            // One core per candidate (was two sequential cores).
                            val (ok, bytes) = repo.verifyAndProof(cand.id)
                            if (!ok) {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "rate lane: ${cand.name} failed verify — next")
                                continue
                            }
                            if (bytes > 0) {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "rate lane winner: ${cand.name} — skip full probe")
                                rateWinner = cand
                                _gatedWinner.value = cand
                                if (isAuto) _autoTarget.value = cand
                                break
                            } else {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "rate lane: ${cand.name} failed proof — next")
                            }
                        }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "rate lane failed: ${e.message}")
                    }
                }
                if (currentKept == null && rateWinner == null) {
                // Early-connect state: published mid-probe, stands unless it fades.
                var earlyWinner: com.zenmax.vpn.data.Server? = null
                var earlyAttempted = false
                val stage1StartMs = System.currentTimeMillis()
                // Real protocol probing: ProbeCoreRunner does full handshakes via a
                // temp sing-box core. Works with VPN on or off (see v1.0.45 notes).
                try {
                    // Probe works clean even with VPN ON: app traffic is excluded from TUN
                    // (addDisallowedApplication in LibboxRunner) and probe cache is isolated
                    // (probe-cache-<ts>.db, 1.0.42) — probe core connects DIRECTLY to each server.
                    repo.testLatenciesForProfileReal(
                        profileId = profileId,
                        timeoutMs = timeoutMs,
                    ) { res ->
                        synchronized(results) { results.add(res) }
                        // Publish incrementally but thread-safe — copy under lock
                        val copy = synchronized(results) { results.toList() }
                        probeResults.value = copy
                        // Early-connect (sequential-safe, zero race): this callback runs
                        // AFTER each chunk's probe() returned, while the stage-1 core
                        // is idle — verify + 32KB proof below never overlap the bulk
                        // core. Two tiers: (A) fast networks — first 5 alive with best
                        // ping <=2000ms wins immediately; (B) weak-signal — after 12s
                        // with >=3 alive, the best available wins regardless of ping.
                        // The rest of stage-1 keeps streaming and the full-path gate
                        // below only replaces this winner if it fades. Single attempt —
                        // on failure the normal full path decides (no retry loops).
                        if (autoSelectFastest && currentKept == null && rateWinner == null &&
                            !earlyAttempted && earlyWinner == null) {
                            val aliveIds = synchronized(results) { results.filter { it.latencyMs > 0 }.map { it.serverId }.toSet() }
                            val best = if (aliveIds.size >= 3) {
                                repo.getServersByProfile(profileId)
                                    .filter { it.id in aliveIds }
                                    .minByOrNull { it.latencyMs }
                            } else null
                            val nowMs = System.currentTimeMillis()
                            val tierA = best != null && aliveIds.size >= 5 && best.latencyMs <= 2000
                            val tierB = best != null && aliveIds.size >= 3 && nowMs - stage1StartMs > 12_000
                            if (best != null && (tierA || tierB)) {
                                    earlyAttempted = true
                                    try {
                                        coroutineContext.ensureActive()
                                        // One core mid-probe (bulk core is idle here — still serial).
                                        val (ok, pb) = repo.verifyAndProof(best.id)
                                        if (ok && pb > 0) {
                                            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "early-connect (${if (tierA) "fast" else "slow-network"} tier): ${best.name} ${best.latencyMs}ms verified mid-probe — publishing, rest continues")
                                            earlyWinner = best
                                            _gatedWinner.value = best
                                            if (isAuto) _autoTarget.value = best
                                        } else if (!ok) {
                                            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "early-connect: ${best.name} failed verify — full path decides")
                                        } else {
                                            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "early-connect: ${best.name} failed proof — full path decides")
                                        }
                                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                                        com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "early-connect failed: ${e.message}")
                                    }
                            }
                        }
                    }
                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    // ProbeCoreRunner failed — no cold fallback. Surface the real libbox error.
                    val msg = e.message ?: "probe failed"
                    if (msg.contains("cache-file", ignoreCase = true) || msg.contains("timeout", ignoreCase = true)) {
                        throw IllegalStateException("Probe core خطا: $msg — دوباره تلاش کنید", e)
                    } else {
                        throw IllegalStateException("Server test failed: $msg", e)
                    }
                }
                // Verified auto flow (full path only — skipped on fast-path keep):
                // ranked gate + 32KB proof per candidate.
                if (autoSelectFastest && currentKept == null && rateWinner == null) {
                    try {
                        val selected = repo.getSelectedServer()
                        var winner: com.zenmax.vpn.data.Server? = null
                        // Early-connect published mid-probe — re-verify cheaply. Healthy =
                        // stands with NO republish (Navigation consume-and-clears; re-emitting
                        // the same id would cause a second switch/start).
                        var earlyStands = false
                        val earlyId = earlyWinner?.id
                        if (earlyId != null) {
                            try {
                                ensureActive()
                                // One core for re-verify+proof.
                                val (ok, b) = repo.verifyAndProof(earlyId)
                                if (ok && b > 0) {
                                    com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: early winner still healthy — keep, no republish")
                                    winner = earlyWinner
                                    earlyStands = true
                                }
                                if (!earlyStands) com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: early winner faded — gating")
                            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                                com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "auto: early re-verify failed: ${e.message}")
                            }
                        }
                        if (!earlyStands) {
                        if (selected != null && selected.profileId == profileId && selected.latencyMs > 0) {
                            if (repo.verifyServerQuick(selected.id)) {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: current ${selected.name} still healthy — keep, no switch")
                                winner = selected
                            } else {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: current ${selected.name} failed verify — gating")
                            }
                        }
                        if (winner == null) {
                            // Parallel proofs (one round, fastest proven wins).
                            winner = parallelFirstProven(repo, repo.gatedRanking(profileId))
                            if (winner == null) com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: no gate candidate proven — staying")
                        } else {
                            // Current kept — still prove liveness cheaply
                            val (bytes, _, _) = repo.proofFetchBytes(winner.id, 32 * 1024)
                            if (bytes <= 0) {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: current failed proof — gating")
                                winner = null
                                winner = parallelFirstProven(repo, repo.gatedRanking(profileId))
                            }
                        }
                        if (winner != null && !earlyStands) {
                            if (winner.id != selected?.id) _gatedWinner.value = winner
                            else com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: winner is current — no select needed")
                            // Auto-probe target publishes even when it equals current —
                            // Navigation auto-starts the VPN from it when disconnected.
                            if (isAuto && winner != null) _autoTarget.value = winner
                        } else if (earlyStands) {
                            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: early winner stands — no republish, no second switch")
                        }
                        } // end if (!earlyStands) — early winner keeps its mid-probe publish
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "verified auto failed: ${e.message}")
                    }
                }
                } // end full-probe skip when current kept (fast path)
                // Stage 2 (background refine): quick 3-URL check for Top-12 alive.
                // Stage-1 latencies are already visible; labels refine progressively.
                try {
                    repo.testDeepForTopK(profileId = profileId, topK = 12) { id, label, _ ->
                        _deepLabels.value = _deepLabels.value + (id to label)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "stage-2 quick deep failed: ${e.message}")
                }
                if (autoSelectFastest) {
                    // Smart-Connect: DO NOT touch DB selection here — let NavigationRoot's
                    // AutoSwap (reactive fastestReachable -> serversVm.selectServer) handle
                    // the REAL tunnel switch. Previous code did clearSelection+selectById
                    // which marked target.isSelected=true, causing AutoSwap to skip and
                    // the tunnel to stay on the old server forever (root cause).
                    val fastest = repo.getServersByProfile(profileId)
                        .filter { it.latencyMs > 0 }
                        .minByOrNull { it.latencyMs }
                    if (fastest != null) {
                        com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "probe done -> fastest ${fastest.name} ${fastest.latencyMs}ms, deferring switch to AutoSwap")
                    }
                }
            } catch (e: CancellationException) {
                // Probe was cancelled — don't treat as error
            } catch (e: Exception) {
                errored = e.message ?: "Probe failed"
                _probeError.value = errored
            } finally {
                activeJobs.remove(profileId)
                ProbeScope.groupProbing = false
                probeGuardMutex.withLock {
                    _probingProfileIds.value = _probingProfileIds.value - profileId
                    if (_probingProfileIds.value.isEmpty()) currentProbeIsAuto = false
                }
                _isProbing.value = _probingProfileIds.value.isNotEmpty()
                if (errored != null) _probeError.value = errored
                // Merge final results atomically — keep latest per serverId
                synchronized(results) {
                    probeResults.value = (probeResults.value + results).distinctBy { it.serverId }
                }
                // One automatic retry for AUTO probes only: a transient core
                // failure shouldn't strand Home with no winner and no error path.
                // Cancelled runs (errored == null) and manual runs never retry.
                if (errored != null && isAuto && !autoRetryUsed) {
                    autoRetryUsed = true
                    retryInFlight = true
                    com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto probe failed ($errored) — one retry")
                    try {
                        kotlinx.coroutines.delay(1000)
                        probeProfileServers(profileId, timeoutMs, autoSelectFastest, isAuto)
                    } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                }
            }
            }
            activeJobs[profileId] = job
            activeProbeJob = job
            job.invokeOnCompletion { activeJobs.remove(profileId) }
        }
    }

    /**
     * CAREFUL-SPEED: gate proofs in parallel — one round over the ranked
     * candidates (≤3), each on its OWN core with a reserved SOCKS port.
     * Fastest proven candidate wins (better than old first-pass-wins and
     * ~2-4s faster). Scoring is unchanged: proofFetchBytes scores
     * internally, serial or parallel.
     * Safety (same precedent as the Top-3 gate): >=2 core/start errors
     * (not clean proof fails) in one round means the parallel cores
     * clashed → serial fallback over the same list.
     */
    private suspend fun parallelFirstProven(
        repo: Repository,
        cands: List<com.zenmax.vpn.data.Server>,
    ): com.zenmax.vpn.data.Server? {
        if (cands.isEmpty()) return null
        data class P(val s: com.zenmax.vpn.data.Server, val bytes: Long, val ms: Long, val coreError: Boolean)
        val tried = supervisorScope {
            cands.map { cand ->
                async {
                    try {
                        val (bytes, ms, _) = repo.proofFetchBytes(cand.id, 32 * 1024)
                        P(cand, bytes, ms, false)
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "parallel proof ${cand.name} core error: ${e.message}")
                        P(cand, 0L, Long.MAX_VALUE, true)
                    }
                }
            }.map { it.await() }
        }
        tried.filter { it.bytes > 0 }.minByOrNull { it.ms }?.let {
            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "parallel gate proof winner: ${it.s.name} (${it.ms}ms)")
            return it.s
        }
        if (tried.count { it.coreError } >= 2) {
            com.zenmax.vpn.log.LogCollector.w("ProfilesViewModel", "parallel proofs clashed — serial fallback")
            for (cand in cands) {
                currentCoroutineContext().ensureActive()
                val (bytes, _, _) = repo.proofFetchBytes(cand.id, 32 * 1024)
                if (bytes > 0) return cand
                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: proof failed for ${cand.name} — next")
            }
        } else {
            for (t in tried) {
                if (!t.coreError) com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: proof failed for ${t.s.name} — skip")
            }
        }
        return null
    }

    /**
     * Explicitly cancel any running probe.
     */
    fun cancelProbe() {
        activeProbeJob?.cancel()
        activeProbeJob = null
        for ((_, j) in activeJobs) j.cancel()
        activeJobs.clear()
        ProbeScope.cancelAll()
        ProbeScope.groupProbing = false
        // Persistent pool: user cancel stops the warm cores too.
        try { com.zenmax.vpn.service.ProbeCoreRunner.closeAll() } catch (_: Exception) {}
        _isProbing.value = false
        _probingProfileIds.value = emptySet()
        autoRetryUsed = false
        retryInFlight = false
    }
    override fun onCleared() {
        cancelProbe()
        super.onCleared()
    }
}
