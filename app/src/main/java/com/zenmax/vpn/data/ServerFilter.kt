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
 * Alive means BOTH reachable AND recently proven. A latencyMs>0 from an hour
 * ago is a rumor, not a fact — auto decisions (fastest pick, pool building,
 * rate lane) must use this, never the bare `latencyMs > 0`. Display counters
 * may keep the bare check.
 */
fun Server.isAliveFresh(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 600_000): Boolean =
    latencyMs > 0 && nowMs - latencyTestedAt < maxAgeMs
