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
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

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
                // Insert stub profile first
                val id = profileDao.insert(Profile(name = name.trim(), url = trimmedUrl))
                // Try to fetch and parse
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
                    // Keep profile even if fetch fails; user can retry via refresh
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
            // keep UI in sync — Room Flow will emit new list automatically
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

    // ── Real latency probe (⚡ button) ────────────────────────────────

    val probeResults = MutableStateFlow<List<ProbeResult>>(emptyList())
    private val _isProbing = MutableStateFlow(false)
    val isProbing: StateFlow<Boolean> = _isProbing

    // per-profile probing set for UI (shows spinner only on that card)
    private val _probingProfileIds = MutableStateFlow<Set<Long>>(emptySet())
    val probingProfileIds: StateFlow<Set<Long>> = _probingProfileIds

    private val _probeError = MutableStateFlow<String?>(null)
    val probeError: StateFlow<String?> = _probeError

    /**
     * Run a full latency probe sweep.
     *
     * The UI calls this from the ⚡ button. It reports:
     *  - per-server results via [probeResults] (live as each completes)
     *  - isProbing toggling to block the button while active
     *  - errors via [probeError]
     *
     * [vpnRunning] must reflect the actual state of the sing-box service so the
     * probe layer can decide between a real core url-test and a cold TCP ping.
     * [coreAccess] provides urlTest + outbounds stream (from LibboxRunner) when
     * vpnRunning == true; may be null to force the cold path.
     * [coreTags] maps server.id → outbound tag known to the running core config
     * (needed only when vpnRunning == true).
     */
    fun probeAllServers(
        vpnRunning: Boolean,
        coreAccess: LatencyProbeService.CoreAccess? = null,
        coreTags: Map<Long, String> = emptyMap(),
        timeoutMs: Long = 3_000,
    ) {
        if (_isProbing.value) return
        viewModelScope.launch {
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

    /**
     * Probe only servers belonging to [profileId] — used by the ⚡ button on each profile card.
     */
    fun probeProfileServers(
        profileId: Long,
        vpnRunning: Boolean,
        coreAccess: LatencyProbeService.CoreAccess? = null,
        coreTags: Map<Long, String> = emptyMap(),
        timeoutMs: Long = 3_000,
        autoSelectFastest: Boolean = false,
    ) {
        if (_probingProfileIds.value.contains(profileId)) return
        viewModelScope.launch {
            _probingProfileIds.value = _probingProfileIds.value + profileId
            _isProbing.value = true
            _probeError.value = null
            val repo = Repository(db)
            val results = mutableListOf<ProbeResult>()
            var errored: String? = null
            try {
                repo.testLatenciesForProfile(
                    profileId = profileId,
                    vpnRunning = vpnRunning,
                    coreAccess = coreAccess,
                    coreTags = coreTags,
                    timeoutMs = timeoutMs,
                ) { res ->
                    results.add(0, res)
                    probeResults.value = results.toList()
                }
                if (autoSelectFastest) {
                    val fastest = repo.getServersByProfile(profileId)
                        .filter { it.latencyMs > 0 }
                        .minByOrNull { it.latencyMs }
                    if (fastest != null) {
                        serverDao.clearSelection()
                        serverDao.selectById(fastest.id)
                    }
                }
            } catch (e: Exception) {
                errored = e.message ?: "Probe failed"
                _probeError.value = errored
            } finally {
                _probingProfileIds.value = _probingProfileIds.value - profileId
                _isProbing.value = _probingProfileIds.value.isNotEmpty()
                if (errored != null) _probeError.value = errored
                // keep merged results
                probeResults.value = (probeResults.value + results).distinctBy { it.serverId }
            }
        }
    }
}
