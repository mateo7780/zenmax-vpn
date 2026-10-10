package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.engine.LatencyProbeService
import com.zenmax.vpn.engine.LatencyProbeService.ProbeResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * Application-scoped CoroutineScope for probe operations.
 * Survives ViewModel clearing / navigation changes.
 */
object ProbeScope {
    private val supervisorJob = SupervisorJob()
    val scope: CoroutineScope = CoroutineScope(Dispatchers.Main + supervisorJob)
}

class ProfilesViewModel(app: Application) : AndroidViewModel(app) {
    private val repository = (app as ZenMaxApplication).repository

    val profiles: StateFlow<List<Profile>> = repository.observeProfiles()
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
                // Create first so a failed initial fetch remains visible and can
                // be retried from the profile screen.
                val id = repository.addProfile(name.trim(), trimmedUrl)
                val result = repository.syncSubscription(trimmedUrl, profileId = id)
                if (result.isFailure) {
                    _error.value = "Added but fetch failed: " +
                        (result.exceptionOrNull()?.message ?: "unknown")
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
                repository.updateProfile(profile.copy(name = newName.trim(), url = newUrl.trim()))
            } catch (e: Exception) { _error.value = e.message }
        }
    }

    fun deleteProfile(profile: Profile) {
        viewModelScope.launch {
            repository.deleteProfile(profile.id)
        }
    }

    fun toggleProfileEnabled(profile: Profile) {
        viewModelScope.launch {
            val newVal = !profile.isEnabled
            repository.setProfileEnabled(profile.id, newVal)
        }
    }

    fun refreshProfile(profile: Profile) {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val result = repository.syncSubscription(profile.url, profile.id)
                if (result.isFailure) {
                    _error.value = "Refresh failed: " + (result.exceptionOrNull()?.message ?: "unknown")
                }
            } catch (e: Exception) {
                _error.value = "Refresh failed: " + (e.message ?: "unknown")
            } finally { _isLoading.value = false }
        }
    }

    fun clearError() { _error.value = null }
    fun clearProbeError() { _probeError.value = null }

    // ── Real latency probe (⚡ button) — runs on Application scope ────────

    val probeResults = MutableStateFlow<List<ProbeResult>>(emptyList())
    private val _isProbing = MutableStateFlow(false)
    val isProbing: StateFlow<Boolean> = _isProbing

    private val _probingProfileIds = MutableStateFlow<Set<Long>>(emptySet())
    val probingProfileIds: StateFlow<Set<Long>> = _probingProfileIds

    private val _probeError = MutableStateFlow<String?>(null)
    val probeError: StateFlow<String?> = _probeError

    // Track active probe job for cancellation
    private var activeProbeJob: Job? = null

    fun probeAllServers(
        vpnRunning: Boolean,
        coreAccess: LatencyProbeService.CoreAccess? = null,
        coreTags: Map<Long, String> = emptyMap(),
        timeoutMs: Long = 3_000,
    ) {
        if (_isProbing.value) return
        // Use Application scope so probe survives navigation / ViewModel clearing
        _isProbing.value = true
        activeProbeJob = ProbeScope.scope.launch {
            _probeError.value = null
            val results = mutableListOf<ProbeResult>()
            var errored: String? = null
            try {
                repository.testAllLatenciesReal(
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
        // The libbox probe core is process-wide. One sweep at a time makes
        // cancellation and UI state unambiguous.
        if (_isProbing.value || _probingProfileIds.value.contains(profileId)) return
        // Use Application scope so probe survives navigation / ViewModel clearing.
        _probingProfileIds.value = _probingProfileIds.value + profileId
        _isProbing.value = true
        activeProbeJob = ProbeScope.scope.launch {
            _probeError.value = null
            val results = mutableListOf<ProbeResult>()
            var errored: String? = null
            try {
                // Tunnel-only probing: ProbeCoreRunner does real protocol handshakes
                // via a temp sing-box core (no cold TCP fallback). If it fails,
                // we surface the error instead of returning fake TCP pings.
                // When VPN is running, probeViaCore (urlTest via active tunnel)
                // is used elsewhere — both paths are tunnel/real-protocol only.
                try {
                    repository.testLatenciesForProfileReal(
                        profileId = profileId,
                        timeoutMs = timeoutMs,
                    ) { res ->
                        results.add(0, res)
                        probeResults.value = results.toList()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // ProbeCoreRunner failed — no cold fallback. Surface error.
                    // If caller provided active tunnel access, try tunnel urlTest
                    // as alternative before giving up.
                    if (vpnRunning && coreAccess != null && coreTags.isNotEmpty()) {
                        repository.testLatenciesForProfile(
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
                        throw IllegalStateException(
                            "تست فقط از داخل تونل انجام می‌شود — ابتدا VPN را روشن کنید. (${e.message})",
                            e
                        )
                    }
                }
                if (autoSelectFastest) {
                    repository.selectFastestReachableForProfile(profileId)
                }
            } catch (e: CancellationException) {
                // Probe was cancelled — don't treat as error
            } catch (e: Exception) {
                errored = e.message ?: "Probe failed"
                _probeError.value = errored
            } finally {
                _probingProfileIds.value = _probingProfileIds.value - profileId
                _isProbing.value = _probingProfileIds.value.isNotEmpty()
                if (errored != null) _probeError.value = errored
                probeResults.value = (probeResults.value + results).distinctBy { it.serverId }
            }
        }
    }

    /**
     * Explicitly cancel any running probe.
     */
    fun cancelProbe() {
        activeProbeJob?.cancel()
        activeProbeJob = null
        _isProbing.value = false
        _probingProfileIds.value = emptySet()
    }
}
