package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.data.Repository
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

    // RC-04: per-profile job map — no shared mutable Job refs
    private var activeProbeJob: Job? = null
    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private val probeGuardMutex = Mutex()

    fun probeProfileServers(
        profileId: Long,
        timeoutMs: Long = 3_000,
        autoSelectFastest: Boolean = false,
    ) {
        // Guard 6 — serialized via mutex to prevent concurrent probes on same profile
        ProbeScope.scope.launch {
            var shouldRun = false
            probeGuardMutex.withLock {
                if (!_probingProfileIds.value.contains(profileId)) {
                    _probingProfileIds.value = _probingProfileIds.value + profileId
                    shouldRun = true
                }
            }
            if (!shouldRun) {
                com.zenmax.vpn.log.LogCollector.i("ProfilesViewModel", "Guard 6: already probing $profileId — skip")
                return@launch
            }
            val job = launch {
            _isProbing.value = true
            _probeError.value = null
            val app = getApplication<Application>() as ZenMaxApplication
            val repo = Repository(db, app)
            val results = mutableListOf<ProbeResult>()
            var errored: String? = null
            try {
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
                    }
                } catch (e: Exception) {
                    // ProbeCoreRunner failed — no cold fallback. Surface the real libbox error.
                    val msg = e.message ?: "probe failed"
                    if (msg.contains("cache-file", ignoreCase = true) || msg.contains("timeout", ignoreCase = true)) {
                        throw IllegalStateException("Probe core خطا: $msg — دوباره تلاش کنید", e)
                    } else {
                        throw IllegalStateException("Server test failed: $msg", e)
                    }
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
                probeGuardMutex.withLock {
                    _probingProfileIds.value = _probingProfileIds.value - profileId
                }
                _isProbing.value = _probingProfileIds.value.isNotEmpty()
                if (errored != null) _probeError.value = errored
                // Merge final results atomically — keep latest per serverId
                synchronized(results) {
                    probeResults.value = (probeResults.value + results).distinctBy { it.serverId }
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
        activeProbeJob?.cancel()
        activeProbeJob = null
        for ((_, j) in activeJobs) j.cancel()
        activeJobs.clear()
        ProbeScope.cancelAll()
        _isProbing.value = false
        _probingProfileIds.value = emptySet()
    }
    override fun onCleared() {
        cancelProbe()
        super.onCleared()
    }
}
