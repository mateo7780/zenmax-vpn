package com.zenmax.vpn.ui

import android.content.Context
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.cloud.ConfigCloud
import com.zenmax.vpn.data.Repository
import com.zenmax.vpn.log.LogCollector

/**
 * CloudProfileHelper — keeps ONE Room Profile row pointing at the worker's
 * mix URL for the CURRENT operator (☁ name).
 *
 * No schema change: a cloud list is just a Profile row whose url points at
 * /api/mix?op=...&format=text. Sync reuses Repository.syncSubscription (same
 * code path as normal subs, so parsing/filtering behave identically), which is
 * why the mix distribution (proven healthy for the operator + a few untested)
 * reaches the app through one ordinary "دریافت سرورها" press.
 *
 * Switching operator = re-point that one row. The user's own profiles are
 * never touched.
 */
object CloudProfileHelper {

    /** The ONE cloud profile URL for the CURRENT operator (mix contract). */
    fun currentUrl(ctx: Context): String {
        val base = ConfigCloud.baseUrl(ctx)
        return ConfigCloud.mixUrlFor(
            base,
            ConfigCloud.getOperator(ctx),
            ConfigCloud.deviceIdOrNull(ctx),
            ConfigCloud.appVersion(ctx),
        )
    }

    /** Name for a profile row carrying the current operator's URL. */
    fun currentName(ctx: Context): String {
        val op = ConfigCloud.getOperator(ctx)
        val hit = ConfigCloud.cachedOperators(ctx).firstOrNull { it.id == op }
        return ConfigCloud.profileNameFor(hit ?: ConfigCloud.Operator(op, ConfigCloud.faNameFor(op), true, 99))
    }

    /** Any cloud profile row, whatever operator it currently points at. */
    private fun isCloudUrl(url: String): Boolean =
        url.contains("/api/configs?op=") || url.contains("/api/mix?op=")

    /**
     * Create/update the cloud profile so its URL matches the CURRENT
     * operator. NO network call — the caller decides when to sync (F0 syncs
     * right after; first-run syncs explicitly). Returns the profile id.
     */
    suspend fun repoint(ctx: Context): Long {
        val app = ctx.applicationContext as ZenMaxApplication
        val repo = Repository(app.database, ctx.applicationContext)
        val url = currentUrl(ctx)
        val existing = repo.getAllProfiles().firstOrNull { isCloudUrl(it.url) }
        return if (existing != null) {
            repo.updateProfile(existing.copy(name = currentName(ctx), url = url, isEnabled = true))
            existing.id
        } else {
            repo.addProfile(currentName(ctx), url)
        }.also {
            try { setActiveCloudProfile(ctx, it) } catch (_: Exception) {}
            LogCollector.i("CloudProfile", "repoint -> ${ConfigCloud.getOperator(ctx)} (mix)")
        }
    }

    suspend fun ensureCloudProfile(ctx: Context, op: ConfigCloud.Operator, url: String): Long {
        val app = ctx.applicationContext as ZenMaxApplication
        val repo = Repository(app.database, ctx.applicationContext)
        val basePrefix = url.substringBefore("&device=")
        val existing = repo.getAllProfiles().firstOrNull {
            it.url == url || it.url == basePrefix || it.url.startsWith("$basePrefix&")
        }
        val pid = if (existing != null) {
            repo.updateProfile(existing.copy(name = ConfigCloud.profileNameFor(op), url = url))
            existing.id
        } else {
            repo.addProfile(ConfigCloud.profileNameFor(op), url)
        }
        // initial sync (throws on failure so UI can show the error)
        val result = repo.syncSubscription(url, profileId = pid)
        if (result.isFailure) {
            val e = result.exceptionOrNull()
            // Blocked device: worker answered 403 — surface a clear Persian
            // message and do NOT wipe anything (syncSubscription already keeps old servers).
            if (e?.message?.contains("403") == true)
                throw IllegalStateException("⛔ دسترسی این دستگاه توسط مدیر قطع شده است")
            throw e ?: IllegalStateException("sync failed")
        }
        // W3: log the worker distribution contract version serving us.
        try {
            com.zenmax.vpn.parser.SubscriptionParser.lastPolicyRev?.let {
                com.zenmax.vpn.log.LogCollector.i("CloudProfile", "policy_rev=$it (worker distribution contract)")
            }
        } catch (_: Exception) {}
        setActiveCloudProfile(ctx, pid)
        return pid
    }

    /** Enable [activeId], disable other ☁ profiles. Returns silently on error. */
    suspend fun setActiveCloudProfile(ctx: Context, activeId: Long) {
        try {
            val app = ctx.applicationContext as ZenMaxApplication
            val repo = Repository(app.database, ctx.applicationContext)
            for (p in repo.getAllProfiles()) {
                if (isCloudUrl(p.url) && p.id != activeId && p.isEnabled) {
                    repo.updateProfile(p.copy(isEnabled = false))
                }
            }
            repo.getProfile(activeId)?.let {
                if (!it.isEnabled) repo.updateProfile(it.copy(isEnabled = true))
            }
        } catch (_: Exception) { }
    }

    /** Active cloud profile id for the CURRENT operator selection, or null. */
    suspend fun activeProfileForCurrentOperator(ctx: Context): Long? {
        return try {
            val app = ctx.applicationContext as ZenMaxApplication
            val repo = Repository(app.database, ctx.applicationContext)
            val prefix = currentUrl(ctx).substringBefore("&device=")
            repo.getAllProfiles().firstOrNull { it.url == prefix || it.url.startsWith("$prefix&") }?.id
        } catch (_: Exception) { null }
    }

    /**
     * First-run path: repoint to the chosen operator and pull its first mix
     * batch (proven healthy + untested). Failure is REPORTED, never fatal —
     * the user must still be able to reach Home and retry with دریافت سرورها.
     */
    suspend fun syncCurrent(ctx: Context): Result<Int> {
        return try {
            val pid = repoint(ctx)
            val app = ctx.applicationContext as ZenMaxApplication
            val repo = Repository(app.database, ctx.applicationContext)
            val r = repo.syncSubscription(currentUrl(ctx), profileId = pid)
            r.fold(
                onSuccess = { list ->
                    LogCollector.i("CloudProfile", "first mix sync: ${ConfigCloud.getOperator(ctx)} ok=${list.size}")
                    Result.success(list.size)
                },
                onFailure = { e ->
                    LogCollector.w("CloudProfile", "first mix sync failed: ${e.message}")
                    Result.failure(e)
                },
            )
        } catch (e: Exception) {
            LogCollector.w("CloudProfile", "syncCurrent threw: ${e.message}")
            Result.failure(e)
        }
    }
}
