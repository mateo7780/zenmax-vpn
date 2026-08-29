package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Profile
import com.zenmax.vpn.data.Server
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
}
