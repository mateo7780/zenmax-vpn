package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.data.Repository
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.engine.LatencyProbeService
import com.zenmax.vpn.engine.LatencyProbeService.ProbeResult
import com.zenmax.vpn.parser.SubscriptionParser
import kotlinx.coroutines.*
import androidx.room.withTransaction
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    // RC-04: per-profile jobs + global lock to prevent overwrite race
    private val probeMutex = Mutex()
    private var activeProbeJob: Job? = null
    private val activeJobs = ConcurrentHashMap<Long, Job>()

    fun probeAllServers(
        vpnRunning: Boolean,
        coreAccess: LatencyProbeService.CoreAccess? = null,
        coreTags: Map<Long, String> = emptyMap(),
        timeoutMs: Long = 3_000,
    ) {
        if (_isProbing.value) return
        // Use Application scope so probe survives navigation / ViewModel clearing
        activeProbeJob = ProbeScope.scope.launch {
            _isProbing.value = true
            _probeError.value = null
            val repo = Repository(db)
            val results = mutableListOf<ProbeResult>()
            var errored: String? = null
            try {
                repo.testAllLatenciesReal(
                    vpnRunning = vpnRunning,
                    coreAccess = coreAccess,
                    coreTags = coreTags,
                    timeoutMs = timeoutMs,
                ) { res ->
                    results.add(0, res)
                    probeResults.value = results.toList()
                }
            } catch (e: CancellationException) {
                // Probe was cancelled — don't treat as error
            } catch (e: Exception) {
                errored = e.message ?: "Probe failed"
                _probeError.value = errored
            } finally {
                _isProbing.value = false
                if (errored != null) _probeError.value = errored
                probeResults.value = results.toList()
            }
        }
    }

    fun probeProfileServers(
        profileId: Long,
        vpnRunning: Boolean,
        coreAccess: LatencyProbeService.CoreAccess? = null,
        coreTags: Map<Long, String> = emptyMap(),
        timeoutMs: Long = 3_000,
        autoSelectFastest: Boolean = false,
    ) {
        if (_probingProfileIds.value.contains(profileId)) return
        val job = ProbeScope.scope.launch {
            _probingProfileIds.value = _probingProfileIds.value + profileId
            _isProbing.value = true
            _probeError.value = null
            val app = getApplication<Application>() as ZenMaxApplication
            val repo = Repository(db, app)
            val results = mutableListOf<ProbeResult>()
            var errored: String? = null
            try {
                // Tunnel-only probing: ProbeCoreRunner does real protocol handshakes
                // via a temp sing-box core (no cold TCP fallback). If it fails,
                // we surface the error instead of returning fake TCP pings.
                // When VPN is running, probeViaCore (urlTest via active tunnel)
                // is used elsewhere — both paths are tunnel/real-protocol only.
                try {
                    repo.testLatenciesForProfileReal(
                        profileId = profileId,
                        timeoutMs = timeoutMs,
                    ) { res ->
                        results.add(0, res)
                        probeResults.value = results.toList()
                    }
                } catch (e: Exception) {
                    // ProbeCoreRunner failed — no cold fallback. Surface error.
                    // If caller provided active tunnel access, try tunnel urlTest
                    // as alternative before giving up.
                    if (vpnRunning && coreAccess != null && coreTags.isNotEmpty()) {
                        repo.testLatenciesForProfile(
                            profileId = profileId,
                            vpnRunning = true,
                            coreAccess = coreAccess,
                            coreTags = coreTags,
                            timeoutMs = timeoutMs,
                        ) { res ->
                            results.add(0, res)
                            probeResults.value = results.toList()
                        }
                    } else {
                        // Surface the real libbox error (e.g. cache-file timeout) instead of generic VPN message
                        val msg = e.message ?: "probe failed"
                        if (msg.contains("cache-file", ignoreCase = true) || msg.contains("timeout", ignoreCase = true)) {
                            throw IllegalStateException("Probe core خطا: $msg — دوباره تلاش کنید یا VPN را یکبار روشن/خاموش کنید", e)
                        } else {
                            throw IllegalStateException(
                                "تست فقط از داخل تونل انجام می‌شود — ابتدا VPN را روشن کنید. ($msg)",
                                e
                            )
                        }
                    }
                }
                if (autoSelectFastest) {
                    val fastest = repo.getServersByProfile(profileId)
                        .filter { it.latencyMs > 0 }
                        .minByOrNull { it.latencyMs }
                    if (fastest != null) {
                        db.withTransaction {
                            serverDao.clearSelection()
                            serverDao.selectById(fastest.id)
                        }
                    }
                }
            } catch (e: CancellationException) {
                // Probe was cancelled — don't treat as error
            } catch (e: Exception) {
                errored = e.message ?: "Probe failed"
                _probeError.value = errored
            } finally {
                activeJobs.remove(profileId)
                _probingProfileIds.value = _probingProfileIds.value - profileId
                _isProbing.value = _probingProfileIds.value.isNotEmpty()
                if (errored != null) _probeError.value = errored
                probeResults.value = (probeResults.value + results).distinctBy { it.serverId }
            }
        }
        activeJobs[profileId] = job
        activeProbeJob = job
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
