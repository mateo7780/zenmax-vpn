package com.zenmax.vpn.ui

import android.content.Context
import com.zenmax.vpn.ZenMaxApplication
import com.zenmax.vpn.cloud.ConfigCloud
import com.zenmax.vpn.data.Repository

/**
 * CloudProfileHelper — ensures one Room Profile per operator (☁ name, worker URL).
 *
 * No schema change: a cloud list is just a Profile row whose url points at
 * /api/configs?op=... Sync reuses Repository.syncSubscription (same code path
 * as normal subs, so parsing/filtering behave identically).
 *
 * Switching operator = enable picked profile, disable other cloud profiles.
 * User's own profiles are never touched.
 */
object CloudProfileHelper {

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
            val base = ConfigCloud.baseUrl(ctx)
            for (p in repo.getAllProfiles()) {
                if (p.url.startsWith(base) && p.url.contains("/api/configs?op=") && p.id != activeId && p.isEnabled) {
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
            // Prefix match: stored URLs carry &device=...&appv=... suffixes;
            // exact also matches legacy pre-device rows, &op=... never collides
            // because op is always the first query param (?op= comes first).
            val prefix = "${ConfigCloud.baseUrl(ctx)}/api/configs?op=${ConfigCloud.getOperator(ctx)}"
            repo.getAllProfiles().firstOrNull { it.url == prefix || it.url.startsWith("$prefix&") }?.id
        } catch (_: Exception) { null }
    }
}
