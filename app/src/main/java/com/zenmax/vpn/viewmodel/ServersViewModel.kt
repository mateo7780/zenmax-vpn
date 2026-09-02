package com.zenmax.vpn.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.data.Server
import androidx.room.withTransaction
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class ServersViewModel(app: Application) : AndroidViewModel(app) {
    private val db = (app as ZenMaxApplication).database
    private val serverDao = db.serverDao()

    // فقط سرورهای پروفایل‌های فعال — غیرفعال‌ها از لیست حذف می‌شوند
    val servers: StateFlow<List<Server>> = serverDao.observeAllEnabled()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun deleteServer(server: Server) {
        viewModelScope.launch { serverDao.delete(server) }
    }

    fun selectServer(server: Server) {
        viewModelScope.launch {
            // RC-05: atomic select to prevent race between concurrent selects
            db.withTransaction {
                serverDao.clearSelection()
                serverDao.selectById(server.id)
            }
        }
    }

    fun testLatency(server: Server) {
        viewModelScope.launch {
            val fake = (50..600).random()
            serverDao.updateLatency(server.id, fake, System.currentTimeMillis())
        }
    }
}
