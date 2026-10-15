package com.zenmax.vpn.data

/**
 * Fake/info nodes: dummy hosts that can never carry traffic (127.0.0.1 etc).
 * Name-based info (剩余流量 / Expire / حجم) is NOT hard-filtered here —
 * the root selection bug is in stableTag/dedupe, not names. Name info is
 * only used for UI sorting, not for blocking connections.
 */
private val FAKE_HOST_SET = setOf("127.0.0.1", "0.0.0.0", "::1", "::", "localhost")

fun Server.isFakeInfo(): Boolean {
    val h = host.trim().lowercase()
    if (h in FAKE_HOST_SET) return true
    if (h.startsWith("127.") || h.startsWith("::ffff:127.") || h == "localhost" || h.endsWith(".localhost") || h == "localhost.localdomain") return true
    if (h.startsWith("10.") && host.count { it == '.' } == 3) {
        // 10/8 is private but routable — NOT fake; keep as connectable
    }
    // 0.0.0.0/:: already in set; keep strict
    return false
}

// Soft helper for UI sorting only — not used to block selection
fun Server.isInfoName(): Boolean {
    val lower = name.lowercase()
    val keywords = listOf("剩余", "流量", "到期", "过期", "时间", "套餐", "用量", "有效期", "expire", "traffic", "remaining", "حجم", "باقی", "انقضا")
    for (kw in keywords) if (lower.contains(kw.lowercase())) return true
    return false
}

fun Server.isConnectable(): Boolean = !isFakeInfo()

/**
 * Alive means BOTH reachable AND recently proven. A stale ping is a rumor,
 * not a fact — auto decisions must use this, never a bare null-blind check.
 * NULL (untested) is never alive. Display counters may keep explicit checks.
 */
fun Server.isAliveFresh(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 600_000): Boolean {
    val l = latencyMs ?: return false
    return l > 0 && nowMs - latencyTestedAt < maxAgeMs
}

/** Ping legend owns ONE place (latencyLabel): alive "Nms", timeout "timeout",
 * untested blank, dead "failed". List ORDER owns [sortedForRows] below. */

/** Latency rank for sorts: alive ms first, dead/timeout next, NULL last. */
fun latencyRank(s: Server): Int {
    val l = s.latencyMs
    return when {
        l == null -> Int.MAX_VALUE // untested — blanks last, explicit
        l <= 0 -> Int.MAX_VALUE - 1 // dead/timeout after alive
        else -> l
    }
}

/**
 * Phase-2 row sort (fixed, no toggle): proven ping-asc, then blanks
 * (NULL), then timeout (-2), then failed (-1) last. Tie-break id.
 */
fun List<Server>.sortedForRows(): List<Server> =
    sortedWith(
        compareBy<Server> {
            val l = it.latencyMs
            when {
                l != null && l > 0 -> 0 // proven — ping-asc below
                l == null -> 1 // blanks
                l == -2 -> 2 // timeout
                else -> 3 // failed
            }
        }
            .thenBy { it.latencyMs ?: Int.MAX_VALUE }
            .thenBy { it.id }
    )

/**
 * Stable dedupe identity (F1/F0): rawUri when present, else
 * protocol|host|port|uuid-or-password. Two rows with the same key are the
 * same config — collapse and log, never test twice.
 */
fun Server.dedupeKey(): String {
    val raw = rawUri.trim()
    if (raw.isNotEmpty()) return "uri:$raw"
    return "hp:" + protocol.lowercase() + "|" + host.trim().lowercase() + "|" + port +
        "|" + (uuid?.ifEmpty { null } ?: password?.ifEmpty { null } ?: "")
}

fun List<Server>.sortedByScore(rateOf: (Server) -> Double): List<Server> =
    sortedWith(
        compareByDescending<Server> { rateOf(it) }
            .thenBy { latencyRank(it) }
            .thenBy { it.id }
    )

/** Compact age of the last ping ("45s", "12m", "2h", "3d") for stale badges. */
fun Server.pingAge(nowMs: Long = System.currentTimeMillis()): String {
    val d = (nowMs - latencyTestedAt).coerceAtLeast(0)
    return when {
        d < 60_000 -> "${d / 1000}s"
        d < 3_600_000 -> "${d / 60_000}m"
        d < 86_400_000 -> "${d / 3_600_000}h"
        else -> "${d / 86_400_000}d"
    }
}
