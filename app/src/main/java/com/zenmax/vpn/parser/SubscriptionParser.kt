package com.zenmax.vpn.parser

import android.util.Base64
import com.zenmax.vpn.cloud.TunnelProxy
import com.zenmax.vpn.data.Server
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Subscription parsing engine.
 *
 * Handles:
 *  - vless://uuid@host:port?query#tag
 *  - vmess://base64(json)  — JSON fields: ps, add, port, id, aid, net, type, host, path, tls, sni, fp, pbk, sid, spx, alpn
 *  - trojan://password@host:port?query#tag
 *  - ss:// SIP002 (base64(method:password)@host:port#tag) + SIP022 plain userinfo fallback
 *  - hy2:// / hysteria2://auth@host:port?params#tag
 *  - tuic://uuid:password@host:port?params#tag
 *  - Subscription container: base64-encoded newline list (V2RayN) or plain URLLine
 *  - Network fetch with base64 auto-detection
 *  - Latency test via http://www.gstatic.com/generate_204 (TCP + HTTP)
 */
class SubscriptionParser(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()
) {

    // ── Public API ──────────────────────────────────────────────

    /**
     * Parse raw subscription text (already fetched). Auto-detects base64 wrapping.
     */
    fun parseContent(raw: String): List<Server> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()

        // Try base64 decode detection: only use decoded if it looks like a real subscription (contains :// and has multiple lines or is longer)
        val decoded = tryBase64Decode(text)
        val candidate = if (decoded != null && containsShareLink(decoded) && decoded.length > 50 && decoded.contains("://")) decoded else text

        // Split into lines, parse each
        val lines = candidate.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }

        // If only one line but contains no scheme separator, maybe it's still a single link
        if (lines.isEmpty() && candidate.contains("://")) {
            // Info nodes (127.0.0.1 usage/expiry) stay visible/selectable by user request.
            return listOfNotNull(parseLine(candidate.trim()))
        }

        val parsed = lines.mapNotNull { parseLine(it) }
        // NOTE: fake/info nodes (127.0.0.1 usage/expiry rows) are intentionally
        // kept visible, testable and selectable by user request. Auto modes
        // (fastest/basket/winner) ignore them downstream; only manual picks them.
        return parsed
    }

    /**
     * Parse a single share link into a [Server] entity. Returns null on unsupported / malformed.
     */
    fun parseLine(line: String): Server? {
        val trimmed = line.trim()
        return when {
            trimmed.startsWith("vmess://", ignoreCase = true) -> parseVmess(trimmed)
            trimmed.startsWith("vless://", ignoreCase = true) -> parseVless(trimmed)
            trimmed.startsWith("trojan://", ignoreCase = true) -> parseTrojan(trimmed)
            trimmed.startsWith("ss://", ignoreCase = true) -> parseSs(trimmed)
            trimmed.startsWith("hysteria2://", ignoreCase = true) -> parseHysteria2(trimmed)
            trimmed.startsWith("hy2://", ignoreCase = true) -> parseHysteria2(trimmed)
            trimmed.startsWith("tuic://", ignoreCase = true) -> parseTuic(trimmed)
            else -> null
        }
    }

    /**
     * Fetch subscription URL and parse. Handles base64-encoded V2RayN format.
     * Sets a known UA to avoid provider filtering.
     */
    suspend fun fetchAndParse(url: String): Result<List<Server>> = withContext(Dispatchers.IO) {
        val direct = fetchOnce(url, client)
        if (direct.isSuccess) return@withContext direct
        // Direct path blocked? Live-observed on an Irancell hotspot: the
        // operator resets TLS handshakes whose SNI is on its block list.
        // Payload encryption cannot help — HTTPS already hides the body, so
        // what leaks is the HOSTNAME. Our own tunnel is up → fetch the list
        // THROUGH it: the operator then sees one encrypted stream to our
        // server and nothing else. OkHttp hands a SOCKS proxy the target
        // hostname unresolved (RouteSelector) and sing-box passes destination
        // domains to the proxy outbound, so the lookup happens abroad too —
        // never on the poisoned local resolver.
        val proxy = TunnelProxy.proxy()
        if (proxy != null) {
            try {
                val hidden = fetchOnce(url, client.newBuilder().proxy(proxy).build())
                if (hidden.isSuccess) {
                    LogCollector.i("SubscriptionParser", "list delivered INSIDE the tunnel (direct path is blocked)")
                    return@withContext hidden
                }
                LogCollector.w("SubscriptionParser", "hidden fetch failed too: ${hidden.exceptionOrNull()?.message?.take(80)}")
            } catch (e: Exception) {
                LogCollector.w("SubscriptionParser", "hidden fetch threw: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
            }
        }
        direct
    }

    /** One fetch attempt on [cl] — same caps and guards for both paths. */
    private fun fetchOnce(url: String, cl: OkHttpClient): Result<List<Server>> {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "v2rayN/6.50")
                .header("Accept", "*/*")
                .get()
                .build()
            // Bonus: .use{} closes on every path (old code leaked error/null
            // bodies) + 5MB cap before parse/insertAll (unbounded .string()
            // on a hostile giant body = OOM).
            cl.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return Result.failure(Exception("HTTP ${resp.code}: ${resp.message}"))
                }
                notePolicyRev(resp)
                val declared = resp.header("Content-Length")?.toLongOrNull()
                if (declared != null && declared > MAX_SUB_BYTES) {
                    return Result.failure(Exception("Subscription too large ($declared bytes)"))
                }
                val body = try {
                    readCapped(resp)
                } catch (e: TooLargeException) {
                    return Result.failure(e)
                }
                if (body.isEmpty()) return Result.failure(Exception("Empty response"))
                Result.success(parseContent(body))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        /** Refuse subscription bodies larger than this (parse + insertAll guard). */
        const val MAX_SUB_BYTES = 5L * 1024 * 1024

        /**
         * W3: last `x-policy-rev` seen on any subscription fetch (worker
         * distribution contract version). Written on every fetch, read by
         * the cloud-profile path which logs it. Unknown headers/fields
         * elsewhere are ignored by construction (opt-parsing everywhere).
         */
        @Volatile var lastPolicyRev: String? = null
            private set

        internal fun notePolicyRev(resp: okhttp3.Response) {
            try {
                resp.header("x-policy-rev")?.takeIf { it.isNotBlank() }?.let { lastPolicyRev = it }
            } catch (_: Exception) {}
        }
    }

    /** Stream the body with a hard cap; empty string on empty/error. */
    private fun readCapped(resp: okhttp3.Response): String {
        return try {
            val source = resp.body?.source() ?: return ""
            val buf = okio.Buffer()
            var total = 0L
            while (!source.exhausted()) {
                val read = source.read(buf, 8192)
                if (read == -1L) break
                total += read
                if (total > MAX_SUB_BYTES) throw TooLargeException()
            }
            buf.readUtf8()
        } catch (e: TooLargeException) {
            throw e
        } catch (_: Exception) {
            ""
        }
    }

    private class TooLargeException : java.io.IOException("Subscription body exceeds 5MB")

    // ── Latency ─────────────────────────────────────────────────

    /**
     * Latency probe via https://www.gstatic.com/generate_204
     * Returns latency in ms, or -1 on failure. Uses a lightweight GET.
     */
    suspend fun testGenerate204(
        httpClient: OkHttpClient = client,
        timeoutMs: Long = 5000
    ): Int = withContext(Dispatchers.IO) {
        val probeClient = httpClient.newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 1000, TimeUnit.MILLISECONDS)
            .build()
        val req = Request.Builder()
            .url("https://www.gstatic.com/generate_204")
            .header("Cache-Control", "no-cache")
            .get()
            .build()
        val start = System.nanoTime()
        try {
            val resp = probeClient.newCall(req).execute()
            val elapsed = ((System.nanoTime() - start) / 1_000_000).toInt()
            val ok = resp.code == 204 || resp.code == 200
            resp.close()
            if (ok) elapsed else -1
        } catch (_: Exception) {
            -1
        }
    }

    // ── Protocol parsers ────────────────────────────────────────

    private fun parseVmess(uri: String): Server? {
        // vmess://base64(json)
        val b64 = uri.substringAfter("://").trim()
        if (b64.isEmpty()) return null
        val jsonStr = try {
            val decoded = base64DecodeToString(b64) ?: return null
            decoded
        } catch (_: Exception) { return null }

        return try {
            val o = JSONObject(jsonStr)
            val host = o.optString("add", "").ifEmpty { return null }
            val port = o.optString("port", "443").toIntOrNull() ?: 443
            val rawTag = o.optString("ps", "$host:$port").ifEmpty { "$host:$port" }
            val rawDecoded = if (rawTag.contains("%")) decodeTag(rawTag) else rawTag
            val tag = sanitizeTag(rawDecoded, "$host:$port")
            // Item D: same chunk-killer guard as vless (reality keys).
            val vmessPk = sanitizeRealityKey(o.optString("pbk", ""))
            val vmessSid = o.optString("sid", "").ifEmpty { null }
            if (!validRealityKey(vmessPk)) {
                LogCollector.w("SubscriptionParser", "Dropping vmess $host:$port — bad reality public_key")
                return null
            }
            if (!validHexId(vmessSid)) {
                LogCollector.w("SubscriptionParser", "Dropping vmess $host:$port — bad reality short_id")
                return null
            }
            Server(
                protocol = Server.PROTOCOL_VMESS,
                name = tag,
                host = host,
                port = port,
                uuid = o.optString("id", ""),
                alterId = o.optString("aid", "0").toIntOrNull() ?: 0,
                network = o.optString("net", "tcp").ifEmpty { "tcp" },
                headerType = o.optString("type", "none"),
                hostHeader = o.optString("host", "").ifEmpty { null },
                path = o.optString("path", "").ifEmpty { null },
                security = o.optString("tls", "").ifEmpty { "none" },
                sni = o.optString("sni", "").ifEmpty { o.optString("host", "").ifEmpty { null } },
                alpn = o.optString("alpn", "").ifEmpty { null },
                fingerprint = o.optString("fp", "").ifEmpty { null },
                publicKey = vmessPk,
                shortId = vmessSid,
                spiderX = o.optString("spx", "").ifEmpty { null },
                rawUri = uri
            )
        } catch (_: Exception) { null }
    }

    private fun parseVless(uri: String): Server? {
        // vless://uuid@host:port?params#tag
        return try {
            val withoutScheme = uri.substringAfter("://")
            val tag = decodeTag(withoutScheme.substringAfter("#", ""))
            val beforeFragment = withoutScheme.substringBefore("#")
            val queryPart = beforeFragment.substringAfter("?", "")
            val authorityAndPath = beforeFragment.substringBefore("?")
            // authority is uuid@host:port
            val uuid = authorityAndPath.substringBefore("@")
            val hostPort = authorityAndPath.substringAfter("@")
            if (uuid.isEmpty() || hostPort.isEmpty()) return null
            val (host, port) = splitHostPort(hostPort, 443) ?: return null
            val params = parseQuery(queryPart)
            // Item D: undecodable reality keys kill the whole chunk at
            // checkConfig — drop this node here with a log instead.
            val vlessPk = sanitizeRealityKey(params["pbk"])
            val vlessSid = params["sid"]
            if (!validRealityKey(vlessPk)) {
                LogCollector.w("SubscriptionParser", "Dropping vless $host:$port — bad reality public_key")
                return null
            }
            if (!validHexId(vlessSid)) {
                LogCollector.w("SubscriptionParser", "Dropping vless $host:$port — bad reality short_id")
                return null
            }

            Server(
                protocol = Server.PROTOCOL_VLESS,
                name = sanitizeTag(tag, "$host:$port"),
                host = host,
                port = port,
                uuid = uuid,
                network = params["type"],
                security = params["security"],
                sni = params["sni"],
                fingerprint = params["fp"],
                publicKey = vlessPk,
                shortId = vlessSid,
                spiderX = params["spx"],
                flow = params["flow"],
                encryption = params["encryption"],
                hostHeader = params["host"],
                path = params["path"],
                headerType = params["headerType"] ?: params["type"],
                alpn = params["alpn"],
                rawUri = uri
            )
        } catch (_: Exception) { null }
    }

    private fun parseTrojan(uri: String): Server? {
        // trojan://password@host:port?params#tag
        return try {
            val withoutScheme = uri.substringAfter("://")
            val tag = decodeTag(withoutScheme.substringAfter("#", ""))
            val beforeFragment = withoutScheme.substringBefore("#")
            val queryPart = beforeFragment.substringAfter("?", "")
            val authority = beforeFragment.substringBefore("?")
            val password = decodeComponent(authority.substringBefore("@"))
            val hostPort = authority.substringAfter("@")
            if (password.isEmpty() || hostPort.isEmpty()) return null
            val (host, port) = splitHostPort(hostPort, 443) ?: return null
            val params = parseQuery(queryPart)

            Server(
                protocol = Server.PROTOCOL_TROJAN,
                name = sanitizeTag(tag, "$host:$port"),
                host = host,
                port = port,
                password = password,
                uuid = password,
                sni = params["sni"] ?: params["peer"],
                network = params["type"],
                hostHeader = params["host"],
                path = params["path"],
                security = params["security"],
                alpn = params["alpn"],
                fingerprint = params["fp"],
                encryption = params["encryption"],
                rawUri = uri
            )
        } catch (_: Exception) { null }
    }

    private fun parseSs(uri: String): Server? {
        // SIP002: ss://base64(method:password)@host:port/?plugin=...#tag
        // SIP022 / plain: ss://method:password@host:port#tag (userInfo NOT base64)
        return try {
            val withoutScheme = uri.substringAfter("://")
            val tag = decodeTag(withoutScheme.substringAfter("#", ""))
            val beforeFragment = withoutScheme.substringBefore("#")
            val queryPart = beforeFragment.substringAfter("?", "")
            val params = parseQuery(queryPart)
            val mainPart = beforeFragment.substringBefore("?")

            // mainPart is either base64(method:password)@host:port or method:password@host:port (AEAD-2022)
            val atIdx = mainPart.lastIndexOf('@')
            if (atIdx == -1) {
                // Old single-base64 form: ss://base64(method:password@host:port)
                val decoded = base64DecodeToString(mainPart) ?: return null
                // decoded is method:password@host:port
                val dAt = decoded.lastIndexOf('@')
                if (dAt == -1) return null
                val methodPass = decoded.substring(0, dAt)
                val hostPort = decoded.substring(dAt + 1)
                val colonIdx = methodPass.indexOf(':')
                if (colonIdx == -1) return null
                val method = methodPass.substring(0, colonIdx)
                val password = methodPass.substring(colonIdx + 1)
                val (host, port) = splitHostPort(hostPort, 8388) ?: return null
                return Server(
                    protocol = Server.PROTOCOL_SS,
                    name = sanitizeTag(tag, "$host:$port"),
                    host = host,
                    port = port,
                    method = method,
                    password = password,
                    plugin = params["plugin"]?.substringBefore(";"),
                    pluginOpts = params["plugin"],
                    rawUri = uri
                )
            }

            val userInfo = mainPart.substring(0, atIdx)
            val hostPort = mainPart.substring(atIdx + 1)

            val (host, port) = splitHostPort(hostPort, 8388) ?: return null

            // Try SIP002 base64 decode; fallback to plain SIP022.
            // Item 7: a decoded blob is only method:password when the method
            // is a KNOWN SS cipher — any base64 can decode to garbage with a
            // ':' (e.g. plain "aes-256-gcm" userInfos), which previously
            // produced a wrong method/password and a silently dead server.
            val decoded = base64DecodeToString(userInfo)
            val decodedMethod = decoded?.substringBefore(':')?.takeIf { decoded.contains(':') }?.lowercase()
            val (method, password) = if (decoded != null && decodedMethod in KNOWN_SS_METHODS) {
                val c = decoded.indexOf(':')
                decoded.substring(0, c) to decoded.substring(c + 1)
            } else {
                // Plain SIP022: URL-decode userInfo
                val plain = decodeComponent(userInfo)
                val c = plain.indexOf(':')
                if (c == -1) return null
                plain.substring(0, c) to plain.substring(c + 1)
            }

            Server(
                protocol = Server.PROTOCOL_SS,
                name = sanitizeTag(tag, "$host:$port"),
                host = host,
                port = port,
                method = method,
                password = password,
                plugin = params["plugin"]?.substringBefore(";"),
                pluginOpts = params["plugin"],
                rawUri = uri
            )
        } catch (_: Exception) { null }
    }

    private fun parseHysteria2(uri: String): Server? {
        // hy2:// or hysteria2://auth@host:port?obfs=&obfs-password=&sni=&insecure=&pinSHA256=#tag
        return try {
            val withoutScheme = uri.substringAfter("://")
            val tag = decodeTag(withoutScheme.substringAfter("#", ""))
            val beforeFragment = withoutScheme.substringBefore("#")
            val queryPart = beforeFragment.substringAfter("?", "")
            val authority = beforeFragment.substringBefore("?")
            val auth = decodeComponent(authority.substringBefore("@"))
            val hostPort = authority.substringAfter("@")
            if (hostPort.isEmpty()) return null
            val (host, port) = splitHostPort(hostPort, 443) ?: return null
            val params = parseQuery(queryPart)

            Server(
                protocol = if (uri.startsWith("hy2://", ignoreCase = true)) Server.PROTOCOL_HY2 else Server.PROTOCOL_HYSTERIA2,
                name = sanitizeTag(tag, "$host:$port"),
                host = host,
                port = port,
                password = auth,
                uuid = auth,
                obfs = params["obfs"],
                obfsPassword = params["obfs-password"],
                sni = params["sni"] ?: params["peer"],
                insecure = params["insecure"] == "1" || params["insecure"] == "true",
                pinSHA256 = params["pinSHA256"],
                alpnOverride = params["alpn"],
                rawUri = uri
            )
        } catch (_: Exception) { null }
    }

    private fun parseTuic(uri: String): Server? {
        // tuic://uuid:password@host:port?congestion_control=&alpn=&sni=&allow_insecure=&udp_relay_mode=#tag
        return try {
            val withoutScheme = uri.substringAfter("://")
            val tag = decodeTag(withoutScheme.substringAfter("#", ""))
            val beforeFragment = withoutScheme.substringBefore("#")
            val queryPart = beforeFragment.substringAfter("?", "")
            val authority = beforeFragment.substringBefore("?")
            val userInfo = authority.substringBefore("@")
            val hostPort = authority.substringAfter("@")
            if (userInfo.isEmpty() || hostPort.isEmpty()) return null

            val uuid: String
            val password: String
            val colonIdx = userInfo.indexOf(':')
            if (colonIdx != -1) {
                uuid = decodeComponent(userInfo.substring(0, colonIdx))
                password = decodeComponent(userInfo.substring(colonIdx + 1))
            } else {
                uuid = decodeComponent(userInfo)
                password = ""
            }

            val (host, port) = splitHostPort(hostPort, 443) ?: return null
            val params = parseQuery(queryPart)

            Server(
                protocol = Server.PROTOCOL_TUIC,
                name = sanitizeTag(tag, "$host:$port"),
                host = host,
                port = port,
                uuid = uuid,
                password = password,
                congestionControl = params["congestion_control"] ?: params["congestion-control"],
                alpnOverride = params["alpn"],
                sni = params["sni"],
                allowInsecure = params["allow_insecure"] == "1" || params["allow_insecure"] == "true",
                udpRelayMode = params["udp_relay_mode"],
                rawUri = uri
            )
        } catch (_: Exception) { null }
    }

    // ── Helpers ─────────────────────────────────────────────────

    /**
     * Split a `host:port` authority tail, handling bracketed IPv6 (`[::1]:443`).
     * Returns null when the host is empty/unparseable — callers map that to null (skip line).
     * Item 8: ports coerce to 1..65535 — 0/negative/99999 are dropped with a
     * log instead of poisoning checkConfig for the whole connect.
     */
    private fun splitHostPort(hostPort: String, defaultPort: Int): Pair<String, Int>? {
        if (hostPort.isEmpty()) return null
        if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end == -1) return null
            val host = hostPort.substring(1, end)
            if (host.isEmpty()) return null
            val port = validPort(hostPort.substring(end + 1).substringAfter(":", "").substringBefore("/"), defaultPort, hostPort)
                ?: return null
            return host to port
        }
        // Unbracketed bare IPv6 (multiple colons) is ambiguous — skip instead of truncating.
        if (hostPort.count { it == ':' } > 1) return null
        val host = hostPort.substringBefore(":").substringBefore("/").trim()
        if (host.isEmpty()) return null
        val port = validPort(hostPort.substringAfter(":", ""), defaultPort, hostPort) ?: return null
        return host to port
    }

    /**
     * Port text -> 1..65535. Empty (no explicit port) and non-numeric fall
     * back to the protocol default; out-of-range is invalid (null = skip
     * line). Note: `substringAfter` without default returns "" when absent —
     * callers rely on "" meaning "no port given".
     */
    private fun validPort(raw: String, defaultPort: Int, hostPort: String): Int? {
        val text = raw.substringBefore("/").trim()
        if (text.isEmpty()) return defaultPort
        val port = text.toIntOrNull() ?: return defaultPort
        if (port !in 1..65535) {
            LogCollector.w("SubscriptionParser", "Skipping bad port $port in '$hostPort'")
            return null
        }
        return port
    }

    private fun decodeTag(rawTag: String): String {
        if (rawTag.isEmpty()) return ""
        val escaped = rawTag.replace("+", "%2B")
        return try {
            URLDecoder.decode(escaped, "UTF-8")
        } catch (_: Exception) {
            rawTag
        }
    }

    /**
     * Item D: keys that sing-box decodes STRICTLY (reality public_key as
     * base64, short_id as hex) must be valid HERE. One undecodable key fails
     * checkConfig for the WHOLE chunk (10 servers lost with `decode key`
     * errors). Invalid -> drop the NODE with a log, never emit it.
     */
    private fun validRealityKey(raw: String?): Boolean {
        if (raw.isNullOrEmpty()) return true // absent = plain TLS path
        return try {
            Base64.decode(raw.trim(), Base64.DEFAULT)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun validHexId(raw: String?): Boolean {
        if (raw.isNullOrEmpty()) return true
        val t = raw.trim()
        return t.isNotEmpty() && t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    /**
     * Item 6 — the SAME '+' guard as decodeTag, for every password / userinfo
     * / path / query decode. Bare URLDecoder turns '+' (legal in base64
     * passwords and ws paths) into a space and auth breaks silently.
     */
    private fun decodeComponent(raw: String): String {
        if (raw.isEmpty()) return ""
        return try {
            URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            raw
        }
    }

    /** Item 7 — known Shadowsocks methods (SIP002 + 2022 editions). */
    private val KNOWN_SS_METHODS = setOf(
        "aes-128-gcm", "aes-192-gcm", "aes-256-gcm",
        "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
        "aes-128-ctr", "aes-192-ctr", "aes-256-ctr",
        "aes-128-cfb", "aes-192-cfb", "aes-256-cfb",
        "bf-cfb", "chacha20", "chacha20-ietf", "salsa20", "rc4-md5",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm",
        "2022-blake3-chacha20-poly1305", "none", "plain",
    )

    private fun isValidDisplayName(s: String): Boolean {
        if (s.isEmpty()) return false
        // Binary garbage like RBSV7FR... with &/&&/{ etc — never a human name
        if (s.contains("&") || s.contains("{") || s.contains("}") ) return false
        if (s.length > 16 && !s.contains(" ") && !s.contains("📊") && !s.contains("📅") && s.matches(Regex("^[A-Za-z0-9+/_\\-]{10,}$"))) return false
        // If contains ANY replacement/block char → immediately invalid (binary tag)
        if (s.contains("�") || s.contains("⬧") || s.contains("\uFFFD") || s.contains("\u25A7")) return false
        for (ch in s) {
            val code = ch.code
            if (code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t') return false
            if (code in 0x7F..0x9F) return false
            if (code == 0x25A7) return false // ⬧
            if (code == 0xFFFD) return false // �
        }
        // Also reject if looks like base64 garbage mixed with binary symbols
        // Valid names are: letters/digits/Persian/emoji/spaces and -_.()[] etc.
        // If string contains control-like mix, reject
        return true
    }

    private fun sanitizeTag(rawDecoded: String, fallback: String): String {
        var t = rawDecoded.trim()
        if (t.isEmpty()) return fallback
        // Mojibake repair: flag bytes F0 9F 87 xx mis-decoded as ð + control
        // Try ISO_8859_1 -> UTF-8 first (for control-byte case), then strip ð for emoji case
        if (t.contains("ð") || t.contains("Ã") || t.contains("Â")) {
            try {
                val repaired = String(t.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).trim()
                if (repaired.isNotEmpty() && isValidDisplayName(repaired) && repaired.length >= 2) return repaired
            } catch (_: Exception) {}
            val stripped = t.replace("ð", "").replace("Ã", "").replace("Â", "").trim()
            if (stripped.length >= 2 && isValidDisplayName(stripped)) return stripped
            // Fallback stripped even if isValid false but no control
            val cleanedStripped = stripped.filter { it.code >= 0x20 && it.code !in 0x7F..0x9F && it != '\uFFFD' && it != '\u25A7' }.replace("�", "").replace("⬧", "").trim()
            if (cleanedStripped.length >= 2) return cleanedStripped
        }
        if (isValidDisplayName(t)) return t
        // Try base64 decode of the tag (some providers base64 the remark)
        try {
            val b64 = t.filterNot { it.isWhitespace() }
            if (b64.length >= 8 && b64.matches(Regex("^[A-Za-z0-9+/_-]+=*$"))) {
                val decoded = try {
                    val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                    String(bytes, Charsets.UTF_8).trim()
                } catch (_: Exception) { null }
                if (decoded != null && isValidDisplayName(decoded) && decoded.length in 2..64) return decoded
            }
        } catch (_: Exception) {}
        // Try ISO-8859-1 -> UTF-8 repair (mojibake like Ã  Ø)
        try {
            val repaired = String(t.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).trim()
            if (isValidDisplayName(repaired) && repaired.length >= 2) return repaired
        } catch (_: Exception) {}
        // Last resort: strip binary chars but keep readable part (Persian/emoji/spaces)
        val cleaned = t.filter { it.code >= 0x20 && it.code !in 0x7F..0x9F && it != '\uFFFD' && it != '\u25A7' }.replace("�", "").replace("⬧", "").trim()
        if (cleaned.length >= 2 && cleaned.any { it.code > 0x20 }) return cleaned
        // Only if nothing readable remains, fallback to host:port
        return fallback
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        return query.split("&")
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                // Item 6: values (path/host/sni/...) go through the guarded
                // decode — a '+' in a ws path or sni is data, not a space.
                if (eq == -1) decodeComponent(part) to "" else {
                    val k = decodeComponent(part.substring(0, eq))
                    val v = decodeComponent(part.substring(eq + 1))
                    k to v
                }
            }.toMap()
    }

    private fun base64DecodeToString(b64: String): String? {
        val s = b64.trim().filterNot { it.isWhitespace() }
        if (s.isEmpty()) return null
        // ROOT FIX: android.util.Base64 SKIPS characters outside the selected
        // alphabet instead of failing, so decoding standard base64 ('+' '/')
        // with URL_SAFE silently drops them and shifts every following byte —
        // corrupting the whole subscription (122 lines -> ~34 mangled ones).
        // Decode with the alphabet the input actually uses; when ambiguous,
        // decode both ways and keep the result containing the most share links.
        val hasStd = s.any { it == '+' || it == '/' }
        val hasUrl = s.any { it == '-' || it == '_' }
        val flags = ArrayList<Int>(6)
        if (hasStd) flags.add(Base64.DEFAULT)
        if (hasUrl) flags.add(Base64.URL_SAFE)
        flags.add(Base64.DEFAULT)
        flags.add(Base64.URL_SAFE)
        flags.add(Base64.DEFAULT or Base64.NO_PADDING or Base64.NO_WRAP)
        flags.add(Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

        val linkRegex = Regex("(?i)\\b(?:vless|vmess|trojan|ss|hysteria2|hy2|tuic)://")
        var best: String? = null
        var bestScore = Float.MIN_VALUE
        for (f in flags) {
            try {
                val text = String(Base64.decode(padBase64(s), f), Charsets.UTF_8)
                if (text.isEmpty()) continue
                val links = linkRegex.findAll(text).count()
                var printable = 0
                for (ch in text) { val c = ch.code; if ((c in 0x20..0x7E) || c >= 0xA0) printable++ }
                val score = links * 1000f + printable.toFloat() / text.length
                if (score > bestScore) { bestScore = score; best = text }
            } catch (_: Exception) {}
        }
        return best
    }

    private fun padBase64(s: String): String {
        // Add missing padding; also strip whitespace/newlines
        val clean = s.filterNot { it.isWhitespace() }
        val rem = clean.length % 4
        return if (rem == 0) clean else clean + "=".repeat(4 - rem)
    }

    private fun tryBase64Decode(s: String): String? {
        // Heuristic: if string looks like base64 and decodes to text with share links, accept it
        val trimmed = s.trim()
        if (trimmed.length < 20) return null
        // Must be plausible base64 chars only (allow whitespace/newlines)
        val stripped = trimmed.filterNot { it.isWhitespace() }
        if (!stripped.matches(Regex("^[A-Za-z0-9+/_-]+=*\$"))) return null
        return base64DecodeToString(stripped)
    }

    private fun containsShareLink(text: String): Boolean {
        val lower = text.lowercase()
        return lower.contains("vmess://") || lower.contains("vless://") ||
            lower.contains("trojan://") || lower.contains("ss://") ||
            lower.contains("hysteria2://") || lower.contains("hy2://") ||
            lower.contains("tuic://")
    }

    private fun sanitizeRealityKey(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val v = raw.trim()
        if (v.length < 20) return null
        if (v.equals("enabled", ignoreCase = true) || v.equals("true", ignoreCase = true) || v == "1") return null
        return v
    }
}
