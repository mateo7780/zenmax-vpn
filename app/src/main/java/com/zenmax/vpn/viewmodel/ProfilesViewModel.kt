package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.data.Repository
import com.zenmax.vpn.data.isAliveFresh
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.data.dedupeKey
import com.zenmax.vpn.data.sortedByScore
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
                            // F0: score-preserving merge (never a blind wipe).
                            val repo = Repository(db, getApplication())
                            val r = repo.syncProfileServers(id, servers)
                            profileDao.update(Profile(id = id, name = name.trim(), url = trimmedUrl, lastUpdated = System.currentTimeMillis(), serverCount = servers.size, contentHash = servers.hashCode().toString()))
                            com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "add $id: kept=${r.kept} added=${r.added}")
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
                        // F0: score-preserving merge (never a blind wipe).
                        val repo = Repository(db, getApplication())
                        val r = repo.syncProfileServers(profile.id, servers)
                        profileDao.update(profile.copy(lastUpdated = System.currentTimeMillis(), serverCount = servers.size, contentHash = servers.hashCode().toString()))
                        com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "refresh ${profile.id}: kept=${r.kept} added=${r.added} removed=${r.removed}")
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

    /** Last probe start — informational only (logs). */
    @Volatile var lastProbeStartMs: Long = 0L
        private set

    // RC-04: per-profile job map — no shared mutable Job refs
    private var activeProbeJob: Job? = null
    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private val probeGuardMutex = Mutex()

    /** Batch chain (Home «تست واقعی») state: which profiles are still to run
     * + the cancel latch the two cancel paths set. */
    @Volatile private var batchProbeCancelled = false
    private val _batchProbeIds = MutableStateFlow<List<Long>>(emptyList())
    val batchProbeIds: StateFlow<List<Long>> = _batchProbeIds

    /**
     * Manual probe of one profile (explicit ⚡ tap or F1/F0 engine).
     * Single-test globally: a second tap while one runs is refused with
     * an honest message — never queued, never merged.
     */
    fun probeProfileServers(
        profileId: Long,
        timeoutMs: Long = 3_500,
    ) {
        // Offline first: same rule as the batch — a route-less probe only
        // paints rows red and lies about the servers. Checked OUTSIDE the
        // guard so a refused tap never occupies the single-test slot.
        if (isOfflineNow()) {
            _probeError.value = "آفلاین هستی — اینترنت را وصل کن بعد ⚡ را بزن"
            com.zenmax.vpn.log.LogCollector.w("ProfilesViewModel", "single-test: offline — honest stop")
            return
        }
        // Single-test globally: a second tap while one runs is refused
        // with an honest message — never queued, never merged.
        ProbeScope.scope.launch {
            var shouldRun = false
            probeGuardMutex.withLock {
                if (_probingProfileIds.value.isEmpty()) {
                    _probingProfileIds.value = _probingProfileIds.value + profileId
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
            if (!shouldRun) {
                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "single-test: blocked $profileId while ${_probingProfileIds.value} running")
                return@launch
            }
            val job = launch {
            _isProbing.value = true
            ProbeScope.groupProbing = true
            _probeError.value = null
            lastProbeStartMs = System.currentTimeMillis()
            val app = getApplication<Application>() as ZenMaxApplication
            val repo = Repository(db, app)
            val results = mutableListOf<ProbeResult>()
            var errored: String? = null
            var completedOk = false
            try {
                // Manual bulk test: streams results + crowd verdicts. No
                // winner lanes, no target publishes — the sheets (F1/F0)
                // and the manager rows consume DB freshness explicitly.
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
                        // Cloud live report: every verdict counts even if the
                        // probe is cancelled later. Fire-and-forget, never blocks.
                        try { com.zenmax.vpn.cloud.ReportSync.pushLive(getApplication(), profileId, res.serverId, res.latencyMs) } catch (_: Exception) {}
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
                // Manual probes touch no selection: the manager rows and the
                // F1/F0 sheets read DB freshness explicitly. While connected
                // the core-side urltest pool owns switching; while
                // disconnected the user taps an explicit row.
                completedOk = true
                // Cloud live reports already flowed per-verdict via pushLive
                // (+flushLive in finally). No end-of-probe sample: it would
                // double-report every success (worker 5-min dedupe hid it).
                // A1: manual-reuse publish deleted — a manual test fills the
                // basket (DB freshness, reused by coverage) but never
                // publishes a target and never touches the tunnel.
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
                }
                _isProbing.value = _probingProfileIds.value.isNotEmpty()
                if (errored != null) _probeError.value = errored
                // Merge final results atomically — fresh results first so
                // distinctBy keeps the latest per serverId (old code kept stale).
                synchronized(results) {
                    probeResults.value = (results + probeResults.value).distinctBy { it.serverId }
                }
                // Single pass only: one test per tap, whatever it finds is accepted.
                // No chaining, no retry — a dead round just ends, the user taps again.
                if (completedOk && errored == null) {
                    com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "probe done on $profileId — single pass, no chain")
                }
            }
            }
            activeJobs[profileId] = job
            activeProbeJob = job
            job.invokeOnCompletion { activeJobs.remove(profileId) }
        }
    }

    // C: unified-winner machinery deleted with the auto publish
    // machines — the explicit sheets (F1/F0) and manager rows verify
    // on demand instead.

    /**
     * Home's «تست واقعی» — the SAME engine the per-profile ⚡ uses (real
     * sing-box core handshakes), applied to every ENABLED profile, one after
     * another. Sequential by design: probe cores are a ≤2-core budget and
     * [probeProfileServers] already enforces one run at a time, so chaining
     * (never parallel) is the only safe way to cover the whole list.
     *
     * Home has no per-profile context, so "test everything" is the honest
     * translation of the ⚡ tap. A running test refuses the batch with a
     * message instead of queueing; cancel (Home's bar) stops the chain.
     */
    fun probeAllEnabledProfiles(timeoutMs: Long = 3_500) {
        if (_probingProfileIds.value.isNotEmpty()) {
            _probeError.value = "تستی در حال اجراست — اول تست قبلی را لغو کنید"
            return
        }
        // Same honesty as the fetch button: testing with no route only
        // paints every row red, which looks like "all servers are dead"
        // when the truth is "there is no internet". Stop before starting.
        if (isOfflineNow()) {
            _probeError.value = "آفلاین هستی — اینترنت را وصل کن بعد ⚡ را بزن"
            com.zenmax.vpn.log.LogCollector.w("ProfilesViewModel", "batch probe: offline — honest stop")
            return
        }
        val ids = try {
            profiles.value.filter { it.isEnabled && it.url.isNotBlank() }.map { it.id }
        } catch (_: Exception) { emptyList() }
        if (ids.isEmpty()) {
            _probeError.value = "پروفایل فعالی نیست — اول «دریافت سرورها» را بزن"
            return
        }
        batchProbeCancelled = false
        _batchProbeIds.value = ids
        com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "batch probe: ${ids.size} enabled profile(s)")
        ProbeScope.scope.launch {
            try {
                for (id in ids) {
                    if (batchProbeCancelled) break
                    // Nothing may have started in between (another tab, an
                    // engine start): then stop rather than fight the guard.
                    if (_probingProfileIds.value.isNotEmpty()) break
                    probeProfileServers(id, timeoutMs)
                    // Fire-and-forget inside: wait for THIS profile to leave
                    // the probing set before starting the next one.
                    probingProfileIds.first { set -> !set.contains(id) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                com.zenmax.vpn.log.LogCollector.w("ProfilesViewModel", "batch probe stopped: ${e.message}")
            } finally {
                _batchProbeIds.value = emptyList()
            }
        }
    }

    // ── F0 FETCH (explicit refresh, merged inline to the SAME list) ──

    /** F0 completion: sync counts + the ids to auto-slice with F1. */
    data class FetchDone(
        val kept: Int,
        val added: Int,
        val removed: Int,
        val sliceIds: Set<Long>,
    )

    /** F0 state: Idle → Running → Done(counts+slice) / Failed(honest message). */
    sealed interface FetchState {
        data object Idle : FetchState
        data class Running(val label: String) : FetchState
        data class Done(val done: FetchDone) : FetchState
        data class Failed(val msg: String) : FetchState
    }

    private val _fetchState = MutableStateFlow<FetchState>(FetchState.Idle)
    val fetchState: StateFlow<FetchState> = _fetchState
    fun clearFetch() { _fetchState.value = FetchState.Idle }
    private var fetchJob: Job? = null
    fun cancelFetch() {
        fetchJob?.cancel()
        fetchJob = null
    }

    private fun isOfflineNow(): Boolean = try {
        val cm = getApplication<Application>()
            .getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        cm.activeNetwork == null
    } catch (_: Exception) { false }

    /**
     * F0 `دریافت سرورها`: score-preserving sync of every enabled profile,
     * merged into the SAME list. Offline → honest message. Fetch ONLY
     * downloads — it never searches, never judges health, never
     * auto-connects, never publishes a target. Testing is the user's
     * explicit next step (the ⚡ real-core probe).
     */
    fun fetchServers() {
        if (_fetchState.value is FetchState.Running) return
        fetchJob = viewModelScope.launch(Dispatchers.IO) {
            _fetchState.value = FetchState.Running("sync")
            val repo = Repository(db, getApplication())
            try {
                if (isOfflineNow()) {
                    _fetchState.value = FetchState.Failed("آفلاین هستی — اینترنت را وصل کن")
                    com.zenmax.vpn.log.LogCollector.w("ProfilesViewModel", "fetch: offline — honest stop")
                    return@launch
                }
                // The cloud profile must carry THIS operator's mix URL before
                // any sync runs: proven-healthy configs for the operator plus
                // a few untested ones. Best-effort — a failure here must not
                // block the user's own subscriptions.
                try {
                    val pid = com.zenmax.vpn.ui.CloudProfileHelper.repoint(getApplication())
                    com.zenmax.vpn.log.LogCollector.i(
                        "ProfilesViewModel",
                        "cloud repoint: op=${com.zenmax.vpn.cloud.ConfigCloud.getOperator(getApplication())} pid=$pid"
                    )
                } catch (e: Exception) {
                    com.zenmax.vpn.log.LogCollector.w(
                        "ProfilesViewModel",
                        "cloud repoint failed (${e.message}) — own subs still fetched"
                    )
                }
                val enabled = try { profiles.value.filter { it.isEnabled && it.url.isNotBlank() } }
                catch (_: Exception) { emptyList() }
                if (enabled.isEmpty()) {
                    _fetchState.value = FetchState.Failed("پروفایل فعالی نیست — اول اشتراک اضافه کن")
                    return@launch
                }
                var kept = 0; var added = 0; var removed = 0
                var synced = 0; var failed = 0
                val sliceIds = LinkedHashSet<Long>()
                for (p in enabled) {
                    try {
                        ensureActive()
                        val before = repo.getServersByProfile(p.id).map { it.dedupeKey() }.toSet()
                        val r = repo.syncSubscription(p.url, p.id)
                        if (r.isFailure) {
                            failed++
                            com.zenmax.vpn.log.LogCollector.w("ProfilesViewModel", "fetch: ${p.name} failed (${r.exceptionOrNull()?.message}) — old rows kept")
                        } else {
                            synced++
                            val after = repo.getServersByProfile(p.id)
                            val afterKeys = after.map { it.dedupeKey() }.toSet()
                            kept += after.count { it.dedupeKey() in before }
                            val fresh = after.filter { it.dedupeKey() !in before || it.latencyMs == null }
                            added += after.count { it.dedupeKey() !in before }
                            removed += before.count { it !in afterKeys }
                            fresh.forEach { sliceIds.add(it.id) }
                        }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        failed++
                        com.zenmax.vpn.log.LogCollector.w("ProfilesViewModel", "fetch: ${p.name} threw (${e.message}) — old rows kept")
                    }
                }
                if (synced == 0) {
                    _fetchState.value = FetchState.Failed("دریافت ناموفق بود — اشتراک‌ها را بررسی کن")
                    return@launch
                }
                com.zenmax.vpn.log.LogCollector.i(
                    "ProfilesViewModel",
                    "fetch done: synced=$synced failed=$failed kept=$kept added=$added removed=$removed slice=${sliceIds.size}"
                )
                _fetchState.value = FetchState.Done(FetchDone(kept, added, removed, sliceIds))
            } catch (e: CancellationException) {
                _fetchState.value = FetchState.Idle
            } catch (e: Exception) {
                com.zenmax.vpn.log.LogCollector.e("ProfilesViewModel", "fetch failed: ${e.message}")
                _fetchState.value = FetchState.Failed("دریافت ناموفق بود — دوباره تلاش کن")
            } finally {
                fetchJob = null
            }
        }
    }

    /**
     * Explicitly cancel any running probe.
     */
    fun cancelProbe() {
        try { com.zenmax.vpn.cloud.ReportSync.cancelLive() } catch (_: Exception) {}
        batchProbeCancelled = true
        _batchProbeIds.value = emptyList()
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
        batchProbeCancelled = true
        _batchProbeIds.value = emptyList()
        val jobs = probeGuardMutex.withLock {
            val js = activeJobs.values.toList() + listOfNotNull(activeProbeJob)
            activeJobs.clear()
            activeProbeJob = null
            _isProbing.value = false
            _probingProfileIds.value = emptySet()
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