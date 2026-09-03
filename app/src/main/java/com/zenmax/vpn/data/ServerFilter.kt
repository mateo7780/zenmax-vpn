package com.zenmax.vpn.data

/**
 * Fake/info nodes: subscription providers often inject 1-2 non-connectable
 * entries to display subscription info via the node name, e.g.
 * "剩余流量: 52.3 GB" / "套餐到期: 2026-09-30" / "Expire: 2026-09-03".
 * These have a dummy host (127.0.0.1) or a valid host but should NEVER be
 * selected, probed, or auto-swapped — connecting to them shows "Connected"
 * but no traffic flows.
 */
private val FAKE_HOST_SET = setOf("127.0.0.1", "0.0.0.0", "::1", "::", "localhost")

// Keywords that appear in info-node names (lowercase for case-insensitive match)
private val FAKE_NAME_KEYWORDS = listOf(
    // Chinese
    "剩余", "流量", "到期", "过期", "时间", "套餐", "用量", "有效期", "期限", "重置", "已用",
    // English
    "expire", "expiry", "expired", "traffic", "remaining", "reset",
    // Persian
    "حجم", "باقی", "مانده", "انقضا", "انقضای", "تاریخ انقضا", "مصرف", "باقیمانده",
    // Generic info markers
    "gb", "mb", "tb"
)

private fun nameLooksFake(name: String): Boolean {
    if (name.isBlank()) return false
    val lower = name.lowercase()
    // Host-based dummy is always fake
    // For name: if it contains obvious info keywords -> fake
    for (kw in FAKE_NAME_KEYWORDS) {
        // For very short keywords like "gb" require surrounding context to avoid
        // false-positive on server names like "GB-1" — only flag GB when combined
        // with another info keyword or when name is short and looks like "52.3 GB"
        if (kw.length <= 2) continue
        if (lower.contains(kw)) return true
    }
    // GB/MB/TB + digit pattern is typical for traffic display nodes:
    // "52.3GB", "52.3 GB remaining", "流量: 52GB"
    // If name contains GB/MB/TB together with a digit and is short (<40) -> likely info
    if (lower.matches(Regex(".*\\d+\\.?\\d*\\s*[gmk]b.*", RegexOption.IGNORE_CASE))) {
        // Only flag if also contains an info word OR is very short info-like line
        // e.g. "52.3 GB" alone is still info; "Server-GB-1" should NOT be flagged
        // Heuristic: if GB line contains ":", "剩余", "流量", "expire", "traffic", "remaining", "حجم" etc -> fake
        // Otherwise if name is JUST "X GB" with no other identifier -> fake
        val hasInfoContext = lower.contains(":") || lower.contains("：") || lower.contains("剩余") || lower.contains("流量") || lower.contains("expire") || lower.contains("traffic") || lower.contains("حجم") || lower.contains("باقی")
        val isJustGbNumber = lower.trim().matches(Regex("^[\\d.\\s]+[gmk]b.*", RegexOption.IGNORE_CASE)) && lower.length < 30
        if (hasInfoContext || isJustGbNumber) return true
    }
    return false
}

fun Server.isFakeInfo(): Boolean {
    // 1) Dummy host -> always fake
    if (host.trim().lowercase() in FAKE_HOST_SET) return true
    // 2) Name-based info node
    if (nameLooksFake(name)) return true
    // 3) Also check rawUri tag part (some parsers keep raw tag)
    if (nameLooksFake(rawUri.substringAfter("#", ""))) return true
    return false
}

fun Server.isConnectable(): Boolean = !isFakeInfo()

