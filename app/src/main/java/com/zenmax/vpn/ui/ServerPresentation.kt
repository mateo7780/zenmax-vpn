package com.zenmax.vpn.ui

import com.zenmax.vpn.data.Server
import java.net.URLDecoder
import java.util.Base64

/**
 * Produces a safe, human-readable server name from imperfect subscription data.
 *
 * Some providers double-encode URI fragments or publish mojibake. Keeping the
 * repair rules in one place makes Home and Servers show the same node name.
 */
fun Server.displayName(): String {
    val name = name.trim()
    if (name.isEmpty()) return address

    val looksGarbled = name.contains("&") || name.contains("{") || name.contains("}") ||
        name.contains("�") || name.contains("⬧") ||
        name.any { it.code < 0x20 && it != '\n' && it != '\r' && it != '\t' } ||
        name.any { it.code in 0x7F..0x9F } ||
        (name.length > 16 && !name.contains(" ") && name.matches(Regex("^[A-Za-z0-9+/_\\-=]{10,}$")))

    if (name.contains("ð") || name.contains("Ã") || name.contains("Â")) {
        repairMojibake(name)?.let { return it }

        val stripped = name.replace("ð", "").replace("Ã", "").replace("Â", "").trim()
        val cleaned = stripped.cleanName()
        if (cleaned.length >= 2) return cleaned
        if (stripped.length >= 2 && stripped.isUsableName()) return stripped
    }

    if (!looksGarbled) return name

    decodeRawFragmentName()?.let { return it }

    return name.cleanName().takeIf { it.length >= 2 } ?: address
}

private fun Server.decodeRawFragmentName(): String? {
    val rawTag = rawUri.substringAfter("#", missingDelimiterValue = "")
    if (rawTag.isEmpty()) return null

    return try {
        val decoded = URLDecoder.decode(rawTag.replace("+", "%2B"), "UTF-8").trim()
        if (!decoded.isUsableName()) return null

        if (decoded.length in 4..64 && decoded.matches(Regex("^[A-Za-z0-9+/_-]+=*$"))) {
            decodeBase64Name(decoded)?.let { return it }
        }

        repairMojibake(decoded) ?: decoded
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun repairMojibake(value: String): String? = try {
    String(value.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        .trim()
        .takeIf { it.isUsableName() }
} catch (_: Exception) {
    null
}

private fun decodeBase64Name(value: String): String? {
    val padded = value + "=".repeat((4 - value.length % 4) % 4)
    val bytes = sequenceOf(Base64.getDecoder(), Base64.getUrlDecoder())
        .mapNotNull { decoder -> runCatching { decoder.decode(padded) }.getOrNull() }
        .firstOrNull()
        ?: return null
    return String(bytes, Charsets.UTF_8).trim().takeIf { it.isUsableName() }
}

private fun String.cleanName(): String = filter {
    it.code >= 0x20 && it.code !in 0x7F..0x9F && it != '\uFFFD' && it != '\u25A7'
}.replace("�", "").replace("⬧", "").trim()

private fun String.isUsableName(): Boolean =
    isNotEmpty() && !contains("�") && !contains("⬧") &&
        all { it.code >= 0x20 && it.code !in 0x7F..0x9F }
