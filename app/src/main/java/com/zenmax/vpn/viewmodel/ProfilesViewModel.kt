package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.data.Repository
import com.zenmax.vpn.data.isAliveFresh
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
    // Item 3: probe orchestration runs on IO, never on the UI thread — with
    // giant subs the Main dispatcher stayed busy for minutes and the
    // connect/disconnect button hung. StateFlow updates stay thread-safe.
    val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + supervisorJob)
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
                        if (servers.isEmpty()) {
                            _error.value = "Added but subscription is empty"
                        } else {
                            db.withTransaction {
                                serverDao.deleteByProfile(id)
                                serverDao.insertAll(servers)
                                profileDao.update(Profile(id = id, name = name.trim(), url = trimmedUrl, lastUpdated = System.currentTimeMillis(), serverCount = servers.size, contentHash = servers.hashCode().toString()))
                            }
                        }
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
                    if (servers.isEmpty()) {
                        _error.value = "سابسکریپشن خالی برگشت — لیست قبلی حفظ شد"
                    } else {
                        db.withTransaction {
                            serverDao.deleteByProfile(profile.id)
                            serverDao.insertAll(servers)
                            profileDao.update(profile.copy(lastUpdated = System.currentTimeMillis(), serverCount = servers.size, contentHash = servers.hashCode().toString()))
                        }
                    }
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

    /**
     * Connect-pending fill join (Home basket path). Survives rotation and
     * tab-switch — unlike a composable remember flag — so the button lock +
     * progress can't be lost mid-probe. Set by Home, cleared when the tunnel
     * lands, the fill ends, auto turns off, or the user cancels.
     */
    private val _isFilling = MutableStateFlow(false)
    val isFilling: StateFlow<Boolean> = _isFilling.asStateFlow()
    fun setFilling(v: Boolean) { _isFilling.value = v }

    private val _probeError = MutableStateFlow<String?>(null)
    val probeError: StateFlow<String?> = _probeError

    /** Auto-probe verified target — Navigation auto-starts VPN when disconnected. Set only for auto probes. */
    private val _autoTarget = MutableStateFlow<com.zenmax.vpn.data.Server?>(null)
    val autoTarget: StateFlow<com.zenmax.vpn.data.Server?> = _autoTarget
    fun clearAutoTarget() { _autoTarget.value = null }
    /** Last probe start (any kind) — AutoProbe scenarios skip when fresh (<30s). */
    @Volatile var lastProbeStartMs: Long = 0L
        private set

    /** Last probe start per profile — auto round-robins least-recent first. */
    private val lastProbeAtMap = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /** Least-recently-probed enabled profile (null when none enabled). */
    fun nextAutoProfileId(): Long? {
        val enabled = try { profiles.value.filter { it.isEnabled } } catch (_: Exception) { emptyList() }
        if (enabled.isEmpty()) return null
        return enabled.minByOrNull { lastProbeAtMap[it.id] ?: 0L }?.id
    }

    companion object {
        /** Shared basket: below MIN fill once up to CAP, 5..20 is fine, one pass only. */
        const val BASKET_MIN = 5
        const val BASKET_CAP = 20
        const val FRESH_WINDOW_MS = 600_000L
    }

    /**
     * Unified background engine: one shared basket. If global fresh count < target,
     * probe the stalest enabled profile (oldest probe time). No per-sub quota.
     */
    fun ensureCoverage(reason: String) {
        val enabled = try { profiles.value.filter { it.isEnabled } } catch (_: Exception) { emptyList() }
        if (enabled.isEmpty()) return
        if (probingProfileIds.value.isNotEmpty()) {
            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "ensureCoverage ($reason): probe running — skip")
            return
        }
        ProbeScope.scope.launch {
            try {
                // Fresh-alive only: a latencyMs>0 from hours ago is a rumor —
                // count via isAliveFresh (same helper as pool/rate lane).
                val now = System.currentTimeMillis()
                var globalFresh = 0
                for (p in enabled) {
                    try { globalFresh += serverDao.getByProfile(p.id).count { it.isAliveFresh(now) } } catch (_: Exception) {}
                }
                if (globalFresh >= BASKET_MIN) {
                    com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "ensureCoverage ($reason): basket ok ($globalFresh, min=$BASKET_MIN) — sleep")
                    return@launch
                }
                // Stalest profile first — no quota, just oldest probe age.
                val target = enabled.minByOrNull { lastProbeAtMap[it.id] ?: 0L }
                if (target != null) {
                    com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "ensureCoverage ($reason): basket low ($globalFresh<$BASKET_MIN) — one fill on ${target.name}")
                    probeProfileServers(target.id, autoSelectFastest = true, isAuto = true)
                }
            } catch (e: Exception) {
                com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "ensureCoverage failed: ${e.message}")
            }
        }
    }

    // RC-04: per-profile job map — no shared mutable Job refs
    private var activeProbeJob: Job? = null
    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private val probeGuardMutex = Mutex()
    @Volatile private var currentProbeIsAuto: Boolean = false
    // Home needs to tell auto-counting (locks button) from a manual test
    // (must NOT touch the button). Synced with currentProbeIsAuto below.
    private val _probeIsAuto = MutableStateFlow(false)
    val probeIsAuto: StateFlow<Boolean> = _probeIsAuto.asStateFlow()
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
        chainedIds: Set<Long> = emptySet(),
        fastHead: Int = 0,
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
                    _probeIsAuto.value = isAuto
                    shouldRun = true
                } else if (isAuto && isManualRunning) {
                    // Manual is boss: auto waits, will reuse manual's fresh results after it finishes
                    _probeError.value = "تست دستی در حال اجراست — خودکار صبر می‌کند"
                    shouldRun = false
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
                kotlinx.coroutines.delay(300)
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
            _autoTarget.value = null
            lastProbeStartMs = System.currentTimeMillis()
            lastProbeAtMap[profileId] = System.currentTimeMillis()
            val app = getApplication<Application>() as ZenMaxApplication
            val repo = Repository(db, app)
            val results = mutableListOf<ProbeResult>()
            var errored: String? = null
            var completedOk = false
            try {
                // Auto fast path: current server FIRST, before stage-1.
                // If the previously selected server still passes quick verify +
                // 32KB proof, keep it — skip the heavy full-probe entirely.
                // Cache (15s) still applies to the full path below.
                var currentKept: com.zenmax.vpn.data.Server? = null
                // Manual lightning always runs FULL (no shortcuts): the user asked
                // for a complete test + basket fill, not a quick verdict.
                if (autoSelectFastest && isAuto) {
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
                if (autoSelectFastest && isAuto && currentKept == null) {
                    try {
                        val selId = repo.getSelectedServer()?.id
                        val nowLane = System.currentTimeMillis()
                        val cands = repo.getServersByProfile(profileId)
                            .filter { !it.isFakeInfo() && it.isAliveFresh(nowLane) && it.id != selId }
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
                // Repeated attempts: every 3+ new alive servers re-try (max 3) —
                // one failed attempt must not waste the rest of the probe.
                // Item 2: callbacks now arrive concurrently (verify runs outside
                // the streaming lock), so this state is guarded by earlyLock —
                // the lock only claims a candidate, the seconds-long verify
                // runs outside it.
                var earlyWinner: com.zenmax.vpn.data.Server? = null
                val earlyAttempts = java.util.concurrent.atomic.AtomicInteger(0)
                val earlyAttemptedAt = java.util.concurrent.atomic.AtomicInteger(0)
                val earlyLock = Any()
                // Only one verify at a time — single-lane leaves exactly one
                // free slot for it; a second overlap would need a 3rd core.
                val earlyVerifying = java.util.concurrent.atomic.AtomicBoolean(false)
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
                        fastHead = fastHead,
                    ) { res ->
                        synchronized(results) { results.add(res) }
                        // Publish incrementally but thread-safe — copy under lock
                        val copy = synchronized(results) { results.toList() }
                        probeResults.value = copy
                        // Cloud live report: every verdict counts even if the
                        // probe is cancelled later. Fire-and-forget, never blocks.
                        try { com.zenmax.vpn.cloud.ReportSync.pushLive(getApplication(), profileId, res.serverId, res.latencyMs) } catch (_: Exception) {}
                        // Early-connect (sequential-safe, zero race): this callback runs
                        // AFTER each chunk's probe() returned, while the stage-1 core
                        // is idle — verify + 32KB proof below never overlap the bulk
                        // core. Two tiers: (A) fast networks — first 5 alive with best
                        // ping <=2000ms wins immediately; (B) weak-signal — after 12s
                        // with >=3 alive, the best available wins regardless of ping.
                        // The rest of stage-1 keeps streaming and the full-path gate
                        // below only replaces this winner if it fades. Bounded retries —
                        // on repeated failure the normal full path decides.
                        // Item 2: claim under the small lock, verify OUTSIDE it.
                        var claimedAlive: Set<Long>? = null
                        val claimOk = synchronized(earlyLock) {
                            if (!(autoSelectFastest && isAuto && currentKept == null && rateWinner == null)) false
                            else if (earlyAttempts.get() >= 3 || earlyWinner != null || earlyVerifying.get()) false
                            else {
                                val aliveIds = synchronized(results) { results.filter { it.latencyMs > 0 }.map { it.serverId }.toSet() }
                                if (aliveIds.isEmpty() || aliveIds.size < earlyAttemptedAt.get() + 1) false
                                else if (!earlyVerifying.compareAndSet(false, true)) false
                                else { claimedAlive = aliveIds; earlyAttemptedAt.set(aliveIds.size); earlyAttempts.incrementAndGet(); true }
                            }
                        }
                        if (claimOk) {
                            val snapshot = claimedAlive ?: emptySet()
                            val best = repo.getServersByProfile(profileId)
                                .filter { it.id in snapshot }
                                .minByOrNull { it.latencyMs }
                            if (best != null) {
                                try {
                                    coroutineContext.ensureActive()
                                    // Verify lane is separate from bulk, so
                                    // this never starves behind bulk chunks.
                                    val (ok, pb) = repo.verifyAndProof(best.id)
                                        if (ok && pb > 0) {
                                            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "early-connect: ${best.name} ${best.latencyMs}ms verified mid-probe — publishing, rest continues")
                                            earlyWinner = best
                                            if (isAuto) _autoTarget.value = best
                                        } else if (!ok) {
                                            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "early-connect: ${best.name} failed verify — full path decides")
                                        } else {
                                            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "early-connect: ${best.name} failed proof — full path decides")
                                        }
                                    } catch (e: CancellationException) { earlyVerifying.set(false); throw e } catch (e: Exception) {
                                        com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "early-connect failed: ${e.message}")
                                        earlyVerifying.set(false)
                                    }
                                    if (earlyWinner == null) earlyVerifying.set(false)
                                } else {
                                    earlyVerifying.set(false)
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
                // ranked gate + 32KB proof per candidate. Auto only: manual needs
                // no winner (nothing connects/selects from it), stage-1 already
                // tested everything for the basket.
                if (autoSelectFastest && isAuto && currentKept == null && rateWinner == null) {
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
                            // One parallel gate round (verify+proof); first proven in ranking wins.
                            winner = repo.gateWinner(profileId)
                            if (winner == null) com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: no gate candidate proven — staying")
                        } else {
                            // Current kept — still prove liveness cheaply
                            val (bytes, _, _) = repo.proofFetchBytes(winner.id, 32 * 1024)
                            if (bytes <= 0) {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: current failed proof — gating")
                                winner = null
                                winner = repo.gateWinner(profileId)
                            }
                        }
                        if (winner != null && !earlyStands) {
                            if (winner.id == selected?.id) com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: winner is current — no select needed")
                            // Auto-probe target publishes even when it equals current —
                            // Navigation auto-starts the VPN from it when disconnected.
                            if (isAuto) _autoTarget.value = winner
                        } else if (earlyStands) {
                            // Item B: no-republish assumes a LIVE tunnel (avoids
                            // a double switch). Tunnel DOWN + standing verified
                            // winner + nobody auto-starting = silence with a
                            // healthy basket — republish so the standard
                            // auto-start flow fires.
                            val tunnelUpB = try {
                                com.zenmax.vpn.service.ZenVpnService.isRunning(getApplication())
                            } catch (_: Exception) { true }
                            if (!tunnelUpB && isAuto) {
                                earlyWinner?.let { _autoTarget.value = it }
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: tunnel down — republishing early winner for auto-start")
                            } else {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: early winner stands — no republish, no second switch")
                            }
                        }
                        } // end if (!earlyStands) — early winner keeps its mid-probe publish
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "verified auto failed: ${e.message}")
                    }
                }
                } // end full-probe skip when current kept (fast path)
                if (autoSelectFastest) {
                    // Smart-Connect: DB selection is NOT touched here. While
                    // connected the core-side urltest pool owns switching;
                    // while disconnected the autoTarget effect starts the VPN
                    // (its config carries the pool, so launch lands on the
                    // best member without an app-level switch).
                }
                completedOk = true
                // Cloud live reports already flowed per-verdict via pushLive
                // (+flushLive in finally). No end-of-probe sample: it would
                // double-report every success (worker 5-min dedupe hid it).
                // Manual reuse for auto: if this was manual and auto is ON and global basket now has alive, publish winner
                if (!isAuto && completedOk) {
                    try {
                        // Enabled profiles + fresh-alive only: a disabled sub
                        // or a stale ping must never become the auto target.
                        val nowReuse = System.currentTimeMillis()
                        val enabledIds = try { profiles.value.filter { it.isEnabled }.map { it.id }.toSet() } catch (_: Exception) { emptySet() }
                        val aliveReuse = repo.getAllServers().filter { it.profileId in enabledIds && !it.isFakeInfo() && it.isAliveFresh(nowReuse) }
                        if (aliveReuse.isNotEmpty()) {
                            val bestReuse = aliveReuse.minByOrNull { it.latencyMs }
                            if (bestReuse != null) {
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "manual reuse: ${bestReuse.name} fresh for auto")
                                // A manual test fills the basket but must NEVER connect a
                                // disconnected tunnel (user asked for a test, not a VPN).
                                // Publish the target only while the tunnel is UP, where
                                // Navigation may use it for rescue-in-place. Coverage
                                // reuse still works via DB freshness (no target needed).
                                val tunnelUp = try { com.zenmax.vpn.service.ZenVpnService.isRunning(getApplication()) } catch (_: Exception) { false }
                                if (tunnelUp) {
                                    // Only set autoTarget if auto is still enabled and tunnel not connected (let Navigation decide)
                                    try { _autoTarget.value = bestReuse } catch (_: Exception) {}
                                } else {
                                    com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "manual reuse: tunnel down — target NOT published (test only)")
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            } catch (e: CancellationException) {
                // Probe was cancelled — don't treat as error
            } catch (e: Exception) {
                errored = e.message ?: "Probe failed"
                _probeError.value = errored
            } finally {
                activeJobs.remove(profileId)
                // Cloud live flush: send whatever verdicts arrived, even on
                // error/cancel paths. (Cancel tapped by user clears via cancelLive.)
                try { com.zenmax.vpn.cloud.ReportSync.flushLive(getApplication()) } catch (_: Exception) {}
                ProbeScope.groupProbing = false
                probeGuardMutex.withLock {
                    _probingProfileIds.value = _probingProfileIds.value - profileId
                    if (_probingProfileIds.value.isEmpty()) { currentProbeIsAuto = false; _probeIsAuto.value = false }
                }
                _isProbing.value = _probingProfileIds.value.isNotEmpty()
                if (errored != null) _probeError.value = errored
                // Merge final results atomically — fresh results first so
                // distinctBy keeps the latest per serverId (old code kept stale).
                synchronized(results) {
                    probeResults.value = (results + probeResults.value).distinctBy { it.serverId }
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
                        probeProfileServers(profileId, timeoutMs, autoSelectFastest, isAuto, chainedIds)
                    } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                }
                // Single pass only: one fill per trigger, whatever it finds is accepted.
                // No chaining — a dead round just ends, next trigger retries later.
                if (completedOk && isAuto && errored == null && _autoTarget.value == null) {
                    com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto fill done on $profileId — single pass, no chain")
                    // Item G (consumer side of B): tunnel DOWN + auto ON +
                    // standing results but no target (fast-path keep or an
                    // early-stands case B missed) — publish the best verified
                    // so the standard auto-start flow fires within seconds.
                    try {
                        val appCtx = getApplication<Application>()
                        val downG = try {
                            !com.zenmax.vpn.service.ZenVpnService.isRunning(appCtx)
                        } catch (_: Exception) { false }
                        val autoOnG = try {
                            com.zenmax.vpn.ui.AppSettings.isAutoConnectEnabled(appCtx)
                        } catch (_: Exception) { false }
                        if (downG && autoOnG) {
                            val nowG = System.currentTimeMillis()
                            val enabledG = try {
                                profiles.value.filter { it.isEnabled }.map { it.id }.toSet()
                            } catch (_: Exception) { emptySet() }
                            val bestG = repo.getAllServers()
                                .filter { it.profileId in enabledG && !it.isFakeInfo() && it.isAliveFresh(nowG) }
                                .sortedWith(
                                    compareByDescending<com.zenmax.vpn.data.Server> { repo.successRate(it) }
                                        .thenBy { it.latencyMs }
                                )
                                .firstOrNull()
                            if (bestG != null) {
                                _autoTarget.value = bestG
                                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "auto: tunnel down — publishing best verified ${bestG.name} for auto-start")
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
            }
            activeJobs[profileId] = job
            activeProbeJob = job
            job.invokeOnCompletion { activeJobs.remove(profileId) }
        }
    }

    /**
     * Explicitly cancel any running probe.
     */
    fun cancelProbe() {
        try { com.zenmax.vpn.cloud.ReportSync.cancelLive() } catch (_: Exception) {}
        activeProbeJob?.cancel()
        activeProbeJob = null
        for ((_, j) in activeJobs) j.cancel()
        activeJobs.clear()
        ProbeScope.cancelAll()
        ProbeScope.groupProbing = false
        // Root fix items 1+4: one owner for testing state. The tap clears
        // the run state NOW (UI instant); the heavy teardown (core stop +
        // stuck testing flags = ghost spinners) runs in background and is
        // non-cancellable, so cancel can never strand half-cleaned state.
        viewModelScope.launch(Dispatchers.IO) {
            try { com.zenmax.vpn.service.ProbeCoreRunner.closeAll() } catch (_: Exception) {}
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    serverDao.clearAllTesting()
                }
            } catch (_: Exception) {}
        }
        _isProbing.value = false
        _probingProfileIds.value = emptySet()
        currentProbeIsAuto = false
        _probeIsAuto.value = false
        autoRetryUsed = false
        retryInFlight = false
    }

    /**
     * Item 3 — joinable cancel for the probe->VPN handoff. Same teardown as
     * [cancelProbe] but awaited: jobs are cancelled AND joined, then pooled
     * cores are closed and testing flags cleared, all under the probe guard
     * mutex so no new probe sneaks in mid-teardown. The caller (engine start)
     * resumes only when the CommandServer socket is free — no more
     * "bind: address already in use" on the first tap after a probe.
     */
    suspend fun cancelProbeAndJoin() {
        try { com.zenmax.vpn.cloud.ReportSync.cancelLive() } catch (_: Exception) {}
        val jobs = probeGuardMutex.withLock {
            val js = activeJobs.values.toList() + listOfNotNull(activeProbeJob)
            activeJobs.clear()
            activeProbeJob = null
            _isProbing.value = false
            _probingProfileIds.value = emptySet()
            currentProbeIsAuto = false
            _probeIsAuto.value = false
            autoRetryUsed = false
            retryInFlight = false
            js
        }
        jobs.forEach { try { it.cancel() } catch (_: Exception) {} }
        try { ProbeScope.cancelAll() } catch (_: Exception) {}
        ProbeScope.groupProbing = false
        jobs.forEach { try { it.join() } catch (_: Exception) {} }
        try { com.zenmax.vpn.service.ProbeCoreRunner.closeAll() } catch (_: Exception) {}
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                serverDao.clearAllTesting()
            }
        } catch (_: Exception) {}
    }

    override fun onCleared() {
        cancelProbe()
        super.onCleared()
    }
}