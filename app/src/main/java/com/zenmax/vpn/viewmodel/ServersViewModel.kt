package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Server
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class ServersViewModel(app: Application) : AndroidViewModel(app) {
    private val repository = (app as ZenMaxApplication).repository

    // فقط سرورهای پروفایل‌های فعال — غیرفعال‌ها از لیست حذف می‌شوند
    val servers: StateFlow<List<Server>> = repository.observeEnabledServers()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun deleteServer(server: Server) {
        viewModelScope.launch { repository.deleteServer(server.id) }
    }

    fun selectServer(server: Server) {
        viewModelScope.launch { repository.selectServer(server.id) }
    }

    fun testLatency(server: Server) {
        viewModelScope.launch { repository.testLatency(server.id) }
    }
}
