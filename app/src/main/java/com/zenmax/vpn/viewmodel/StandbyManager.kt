package com.zenmax.vpn.viewmodel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.data.isAliveFresh
import com.zenmax.vpn.data.isFakeInfo
import com.zenmax.vpn.data.latencyRank
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * StandbyManager — keeps ONE verified replacement node ready.
 *
 * The standby is the best [ServersViewModel.buildPool] candidate besides the
 * active node, on a DIFFERENT host, alive-fresh, high success rate. It is
 * re-verified on the isolated verify lane ([ServersViewModel.verifyAndScore]
 * → ProbeCoreRunner.useVerify, never bulk slots), at most one verify per
 * several minutes — intentionally stingy (battery + mobile data).
 *
 * Switching to the standby is always reload-in-place (TUN kept, ~1s); after
 * a switch a new standby is picked + verified in the background.
 */
class StandbyManager(
    private val app: Application,
    private val servers: ServersViewModel,
) {
    companion object {
        private const val TAG = "StandbyManager"
        private const val VERIFY_INTERVAL_MS = 5 * 60 * 1000L
        private const val VERIFY_INTERVAL_SAVER_MS = 10 * 60 * 1000L
    }

    @Volatile private var standbyId: Long? = null
    @Volatile private var lastVerifyMs = 0L

    /** Best replacement for [activeId] right now (no I/O, snapshot only). */
    fun pickStandby(serversSnapshot: List<Server>, activeId: Long): Server? {
        val now = System.currentTimeMillis()
        val active = serversSnapshot.firstOrNull { it.id == activeId }
        return try {
            serversSnapshot.asSequence()
                .filter { it.id != activeId && !it.isFakeInfo() && it.isAliveFresh(now) }
                .filter { active == null || it.host != active.host }
                .sortedWith(
                    compareByDescending<Server> { servers.successRate(it) }
                        .thenBy { latencyRank(it) }
                )
                .firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Return a verified standby for [activeId], verifying (verify lane) when
     * the cached one is stale/missing. Never throws; null = no standby.
     * At most one verify per [VERIFY_INTERVAL_MS] (longer when saving power).
     */
    suspend fun ensureStandby(activeId: Long, serversSnapshot: List<Server>): Server? =
        withContext(Dispatchers.IO) {
            try {
                val now = System.currentTimeMillis()
                val cached = serversSnapshot.firstOrNull { it.id == standbyId }
                val picked = pickStandby(serversSnapshot, activeId)
                if (picked == null) {
                    standbyId = null
                    return@withContext null
                }
                if (cached?.id == picked.id && cached.isAliveFresh(now) &&
                    now - lastVerifyMs < VERIFY_INTERVAL_MS
                ) {
                    return@withContext cached
                }
                standbyId = picked.id
                val interval =
                    if (isPowerSaver()) VERIFY_INTERVAL_SAVER_MS else VERIFY_INTERVAL_MS
                if (now - lastVerifyMs < interval) {
                    // Fresh enough — trust the alive-fresh stamp, no extra radio.
                    return@withContext picked
                }
                lastVerifyMs = now
                // Isolated verify lane (useVerify, never bulk) via the shared
                // confirm path — same honesty rules as the watchdog.
                val verified = try {
                    servers.verifyAndScore(picked.id)
                } catch (_: Exception) {
                    false
                }
                if (verified) {
                    LogCollector.i(TAG, "standby verified: ${picked.name}")
                    serversSnapshot.firstOrNull { it.id == picked.id } ?: picked
                } else {
                    val fresh = try {
                        servers.servers.value.firstOrNull { it.id == picked.id }
                    } catch (_: Exception) { null }
                    // Timeout-ambiguous (card untouched, latency still set) is
                    // NOT dead — keep as standby. Clean fail (card -1) drops it.
                    if (fresh != null && (fresh.latencyMs ?: -1) > 0) picked
                    else {
                        LogCollector.w(TAG, "standby ${picked.name} failed verify — dropping")
                        standbyId = null
                        pickStandby(serversSnapshot, activeId)
                    }
                }
            } catch (e: Exception) {
                LogCollector.w(TAG, "ensureStandby failed: ${e.message}")
                null
            }
        }

    /** Forget the cached standby (e.g. after it became active). */
    fun invalidate() {
        standbyId = null
    }

    /** Best-effort power saver: low battery, or metered mobile data + idle tunnel. */
    private fun isPowerSaver(): Boolean {
        return try {
            val bm = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            if (bm != null && bm.isCharging) false
            else {
                val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
                val metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
                val cellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                metered && cellular
            }
        } catch (_: Exception) {
            false
        }
    }
}
