package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Server
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class ServersViewModel(app: Application) : AndroidViewModel(app) {
    private val db = (app as ZenMaxApplication).database
    private val serverDao = db.serverDao()

    val servers: StateFlow<List<Server>> = serverDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun deleteServer(server: Server) {
        viewModelScope.launch { serverDao.delete(server) }
    }

    fun selectServer(server: Server) {
        viewModelScope.launch {
            serverDao.clearSelection()
            serverDao.selectById(server.id)
        }
    }

    // Stub latency test — sets random for MVP; replace with real TCP/HTTP test
    fun testLatency(server: Server) {
        viewModelScope.launch {
            val fake = (50..600).random()
            serverDao.updateLatency(server.id, fake, System.currentTimeMillis())
        }
    }
}
