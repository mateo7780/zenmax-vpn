package com.zenmax.vpn.data

import android.content.Context
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Censorship-safe DNS bootstrap.
 *
 * Two holes closed:
 * 1. Proxy hostnames were resolved via system DNS (poisonable) — both in the
 *    TCP prescreen and inside probe/VPN cores. [resolveHost] answers from DoH
 *    instead, talking to pinned provider IPs so system DNS is never even
 *    consulted for the provider itself. Fail-open: original host on any error.
 * 2. Single DoH provider (Cloudflare) — user picks Cloudflare / Google /
 *    Quad9 / AdGuard / custom URL, or Auto (fastest-of-race, cached 10 min).
 */
object DnsBootstrap {
    const val PREFS = "zenmax_settings"
    const val KEY_DNS_PROVIDER = "dns_provider"
    const val KEY_DNS_CUSTOM_URL = "dns_custom_url"

    const val PROVIDER_AUTO = "auto"
    const val PROVIDER_CLOUDFLARE = "cloudflare"
    const val PROVIDER_GOOGLE = "google"
    const val PROVIDER_QUAD9 = "quad9"
    const val PROVIDER_ADGUARD = "adguard"
    const val PROVIDER_CUSTOM = "custom"

    data class Provider(
        val id: String,
        val host: String,
        val pinIp: String,
        val path: String = "/dns-query",
    )

    val CLOUDFLARE = Provider(PROVIDER_CLOUDFLARE, "cloudflare-dns.com", "1.1.1.1")
    val GOOGLE = Provider(PROVIDER_GOOGLE, "dns.google", "8.8.8.8")
    val QUAD9 = Provider(PROVIDER_QUAD9, "dns.quad9.net", "9.9.9.9")
    val ADGUARD = Provider(PROVIDER_ADGUARD, "dns.adguard-dns.com", "94.140.14.14")
    val KNOWN: Map<String, Provider> = listOf(CLOUDFLARE, GOOGLE, QUAD9, ADGUARD).associateBy { it.id }

    fun custom(url: String): Provider? {
        return try {
            val u = url.trim().toHttpUrlOrNull() ?: return null
            if (u.scheme != "https") return null
            val p = u.encodedPath.ifEmpty { "/dns-query" }
            // Custom has no pinned IP (unknown) — provider hostname itself goes
            // through system DNS. Documented limitation, still better than UDP/53.
            Provider(PROVIDER_CUSTOM, u.host, u.host, p)
        } catch (_: Exception) {
            null
        }
    }

    fun getProviderId(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DNS_PROVIDER, PROVIDER_CLOUDFLARE) ?: PROVIDER_CLOUDFLARE

    fun setProviderId(ctx: Context, id: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DNS_PROVIDER, id).apply()
    }

    fun getCustomUrl(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DNS_CUSTOM_URL, "") ?: ""

    fun setCustomUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DNS_CUSTOM_URL, url.trim()).apply()
    }

    /** Explicit (non-auto) provider for this context, with safe fallbacks. */
    fun explicitProvider(ctx: Context): Provider {
        val id = getProviderId(ctx)
        if (id == PROVIDER_CUSTOM) return custom(getCustomUrl(ctx)) ?: CLOUDFLARE
        return KNOWN[id] ?: CLOUDFLARE
    }

    private val clients = ConcurrentHashMap<String, OkHttpClient>()
    // Item 13: keyed by full provider identity, not the fixed id — editing a
    // custom URL kept id "custom" and silently reused the OLD host pin.
    private fun clientKey(p: Provider): String = "${p.id}|${p.host}|${p.path}"
    private fun clientFor(p: Provider): OkHttpClient = clients.getOrPut(clientKey(p)) {
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname == p.host && p.pinIp != p.host) listOf(InetAddress.getByName(p.pinIp))
                    else Dns.SYSTEM.lookup(hostname)
            })
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .build()
    }

    private val ipv4Re = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    fun isIpLiteral(h: String): Boolean = h.isNotEmpty() && (ipv4Re.matches(h) || (h.contains(":") && !h.contains(".")))

    /** One DoH A-query. Returns IPv4 or null. Never throws. */
    suspend fun dohARecord(p: Provider, name: String): String? = withContext(Dispatchers.IO) {
        try {
            val base = "https://${p.host}${p.path}".toHttpUrlOrNull() ?: return@withContext null
            val url = base.newBuilder().addQueryParameter("name", name).addQueryParameter("type", "A").build()
            val req = Request.Builder().url(url).header("Accept", "application/dns-json").build()
            clientFor(p).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val ans = JSONObject(resp.body?.string() ?: return@withContext null).optJSONArray("Answer")
                    ?: return@withContext null
                for (i in 0 until ans.length()) {
                    val o = ans.optJSONObject(i) ?: continue
                    if (o.optInt("type") == 1) {
                        val ip = o.optString("data")
                        if (ipv4Re.matches(ip)) return@withContext ip
                    }
                }
                null
            }
        } catch (_: Exception) { null }
    }

    private val hostCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private const val HOST_CACHE_TTL_MS = 10 * 60 * 1000L

    /**
     * Provider health (log-proven: whole-provider outages with hundreds of
     * consecutive `via <id> failed`). N consecutive DoH failures of a provider
     * temporarily appends the built-in alternatives to that call's order +
     * one visible warning per episode. A success resets the counter.
     */
    private val consecutiveFails = ConcurrentHashMap<String, Int>()
    private const val PROVIDER_SICK_AFTER = 5
    private val sickWarned = ConcurrentHashMap<String, Boolean>()

    private fun noteProviderFail(id: String) {
        consecutiveFails.merge(id, 1, Int::plus)
    }

    private fun noteProviderOk(id: String) {
        if (consecutiveFails.remove(id) != null && sickWarned.remove(id) != null) {
            LogCollector.i("DnsBootstrap", "DNS provider $id recovered")
        }
    }

    /** Effective order: sick explicit providers get alternatives appended. */
    private fun withFallback(providers: List<Provider>): List<Provider> {
        if (providers.size != 1) return providers
        val only = providers[0]
        if ((consecutiveFails[only.id] ?: 0) < PROVIDER_SICK_AFTER) return providers
        if (sickWarned.putIfAbsent(only.id, true) == null) {
            LogCollector.w("DnsBootstrap", "پرووایدر DNS قطع است (${only.id}) — جایگزین امتحان می‌شود")
        }
        return providers + listOf(CLOUDFLARE, GOOGLE).filter { it.id != only.id }
    }

    /**
     * Resolve a proxy hostname via DoH (ordered providers). IP literals pass
     * through untouched. Results cached per process with a 10-min TTL.
     * Fail-open: original host (bulk probe path resilience).
     */
    suspend fun resolveHost(host: String, providers: List<Provider>): String {
        if (host.isEmpty() || isIpLiteral(host)) return host
        val now = System.currentTimeMillis()
        hostCache[host]?.let { (ip, at) ->
            if (now - at < HOST_CACHE_TTL_MS) return ip
            hostCache.remove(host)
        }
        for (p in withFallback(providers)) {
            val ip = dohARecord(p, host)
            if (ip == null) {
                LogCollector.w("DnsBootstrap", "resolve $host via ${p.id} failed")
                noteProviderFail(p.id)
                continue
            }
            noteProviderOk(p.id)
            hostCache[host] = ip to now
            return ip
        }
        LogCollector.w("DnsBootstrap", "resolve $host failed on all providers (${providers.map { it.id }}) — fail-open original host")
        return host
    }

    /** Tiered-bootstrap verdict (item A revision): connect attempts are NEVER
     * blocked by a DNS-provider outage. TIER 1 DoH -> pinned IP; TIER 2 all
     * DoH down -> system/local DNS answer (tainted: poisonable, so verify /
     * proof gates traffic truth later); TIER 3 system also down -> raw
     * hostname through (the core resolves via default_domain_resolver). */
    enum class DnsTier { DOH_OK, SYSTEM_TAINTED, PASSTHROUGH }

    data class ResolvedHost(val address: String, val tier: DnsTier) {
        val tainted: Boolean get() = tier == DnsTier.SYSTEM_TAINTED
    }

    suspend fun resolveHostTiered(host: String, providers: List<Provider>, ctx: Context?): ResolvedHost =
        withContext(Dispatchers.IO) {
            if (host.isEmpty()) return@withContext ResolvedHost(host, DnsTier.PASSTHROUGH)
            if (isIpLiteral(host)) return@withContext ResolvedHost(host, DnsTier.DOH_OK)
            val now = System.currentTimeMillis()
            hostCache[host]?.let { (ip, at) ->
                if (now - at < HOST_CACHE_TTL_MS) return@withContext ResolvedHost(ip, DnsTier.DOH_OK)
                hostCache.remove(host)
            }
            for (p in withFallback(providers)) {
                val ip = dohARecord(p, host)
                if (ip == null) {
                    LogCollector.w("DnsBootstrap", "resolve $host via ${p.id} failed")
                    noteProviderFail(p.id)
                    continue
                }
                noteProviderOk(p.id)
                hostCache[host] = ip to now
                return@withContext ResolvedHost(ip, DnsTier.DOH_OK)
            }
            // TIER 2: DoH is dead (observed: whole-provider outages while
            // system DNS resolves fine). A system answer may be poisoned, so
            // it is marked tainted — verify/proof fails closed LATER on a lie,
            // instead of refusing to try NOW for every healthy server too.
            if (ctx != null) {
                val sys = resolveViaSystem(host, ctx)
                if (sys != null) {
                    LogCollector.w("DnsBootstrap", "bootstrap tainted for $host (all DoH down) — connecting with system answer, verify will confirm")
                    return@withContext ResolvedHost(sys, DnsTier.SYSTEM_TAINTED)
                }
            }
            // TIER 3: hand the hostname to the core unresolved.
            LogCollector.w("DnsBootstrap", "bootstrap passthrough for $host (system DNS also failed) — core resolves via default_domain_resolver")
            ResolvedHost(host, DnsTier.PASSTHROUGH)
        }

    /** System-DNS answer on the default network (blocking — IO only). */
    private fun resolveViaSystem(host: String, ctx: Context): String? {
        return try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val addrs = if (android.os.Build.VERSION.SDK_INT >= 29) {
            val net = cm.activeNetwork ?: return null
            try {
                net.getAllByName(host)
            } catch (_: Exception) {
                return null
            }
        } else {
            @Suppress("DEPRECATION")
            java.net.InetAddress.getAllByName(host)
        }
        val usable = addrs.filter { !it.isLoopbackAddress }
        // Prefer IPv4 literals for dial speed; v6 only if nothing else.
        usable.firstOrNull { it.hostAddress?.contains(":") != true }?.hostAddress
            ?: usable.firstOrNull()?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    private var raceWinner: Provider? = null
    private var raceAtMs = 0L

    /**
     * Auto mode: race candidates on a test query, fastest valid answer wins.
     * Cached 10 minutes. Fail-safe: first candidate.
     */
    suspend fun pickProvider(candidates: List<Provider>): Provider {
        if (candidates.isEmpty()) return CLOUDFLARE
        if (candidates.size == 1) return candidates[0]
        val now = System.currentTimeMillis()
        raceWinner?.let { if (now - raceAtMs < 600_000 && candidates.any { c -> c.id == it.id }) return it }
        return try {
            coroutineScope {
                val test = "www.gstatic.com"
                val jobs = candidates.map { p ->
                    async {
                        val t0 = System.currentTimeMillis()
                        val ok = dohARecord(p, test) != null
                        Triple(p, ok, System.currentTimeMillis() - t0)
                    }
                }
                val done = jobs.awaitAll().filter { it.second }
                val win = (done.minByOrNull { it.third } ?: done.firstOrNull())?.first
                    ?: candidates.firstOrNull { c -> c.id == raceWinner?.id }
                    ?: candidates[0]
                raceWinner = win
                raceAtMs = now
                LogCollector.i("DnsBootstrap", "auto provider race winner: ${win.id}")
                win
            }
        } catch (_: Exception) { candidates[0] }
    }

    /** Effective ordered providers for dial-time resolution under this context. */
    suspend fun dialProviders(ctx: Context): List<Provider> {
        val id = getProviderId(ctx)
        if (id != PROVIDER_AUTO) return listOf(explicitProvider(ctx))
        val win = pickProvider(listOf(CLOUDFLARE, GOOGLE))
        return listOf(win) + listOf(CLOUDFLARE, GOOGLE).filter { it.id != win.id }
    }

    /** Effective tunnel DNS provider (single) under this context. */
    suspend fun tunnelProvider(ctx: Context): Provider {
        val id = getProviderId(ctx)
        if (id != PROVIDER_AUTO) return explicitProvider(ctx)
        return pickProvider(listOf(CLOUDFLARE, GOOGLE))
    }
}
