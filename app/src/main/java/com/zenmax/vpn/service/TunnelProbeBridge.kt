package com.zenmax.vpn.service

import com.zenmax.vpn.log.LogCollector

/**
 * TunnelProbeBridge — process-local handle to the LIVE tunnel runner.
 *
 * The service sets [runner] on connect and clears it on stop; UI-side code
 * (Navigation's confirm chain) reads it to ask the core itself for health
 * ([LibboxRunner.refreshProxyHealth]) and to read the core's current pick.
 *
 * Ownership reminder: the app owns POOL MEMBERSHIP, the core owns the instant
 * IN-POOL switch. This bridge only observes — it never switches.
 */
object TunnelProbeBridge {
    private const val TAG = "TunnelProbeBridge"

    @Volatile var runner: LibboxRunner? = null
        private set

    fun attach(r: LibboxRunner?) {
        runner = r
    }

    fun detach(r: LibboxRunner?) {
        if (r == null || runner === r) runner = null
    }

    /** Core-side health (~0.5-1s). Failure = caller falls back to verify lane. */
    suspend fun refreshProxyHealth(): Result<LibboxRunner.ProxyHealth> {
        val r = runner
            ?: return Result.failure(IllegalStateException("no live tunnel"))
        return try {
            r.refreshProxyHealth()
        } catch (e: Exception) {
            LogCollector.w(TAG, "refreshProxyHealth threw: ${e.message}")
            Result.failure(e)
        }
    }

    /** The core's current pick inside the `proxy` group, if any. */
    fun selectedTag(): String? = try {
        runner?.selectedTag?.value
    } catch (_: Exception) {
        null
    }
}
