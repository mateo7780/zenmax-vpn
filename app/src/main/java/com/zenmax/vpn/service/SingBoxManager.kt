package com.zenmax.vpn.service

import android.content.Context
import android.net.VpnService
import android.util.Log
import com.zenmax.vpn.data.DnsBootstrap
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * SingBoxManager - wraps sing-box configuration and lifecycle.
 *
 * Uses [LibboxRunner] (libbox API) to run sing-box in-process with
 * proper TUN fd passing through Android VpnService.
 *
 * Config format is verified against sing-box 1.13.x (the engine bundled in libbox.aar):
 *  - DNS: new-format servers (type https/local) — legacy `address` format is REJECTED in 1.13+
 *  - Route: `default_domain_resolver` required (outbound:any DNS rule removed in 1.12+)
 *  - Outbounds: NO `network` field — ws/grpc/h2 go into the `transport` object
 */
class SingBoxManager(private val context: Context) {

    companion object {
        private const val TAG = "SingBoxManager"

        /** Test profile: pure-Go ClientHello (no utls/ciphers/fragment) for DPI diagnosis. Default OFF. */
        const val KEY_CLEAN_HANDSHAKE = "clean_handshake"
        fun isCleanHandshakeEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences("zenmax_settings", Context.MODE_PRIVATE)
                .getBoolean(KEY_CLEAN_HANDSHAKE, false)

        const val KEY_MTU = "mtu"
        const val MTU_DEFAULT = 1280
        const val MTU_MIN = 1280
        const val MTU_MAX = 1500
        fun getMtu(ctx: Context): Int =
            ctx.getSharedPreferences("zenmax_settings", Context.MODE_PRIVATE)
                .getInt(KEY_MTU, MTU_DEFAULT).coerceIn(MTU_MIN, MTU_MAX)

        /** Standalone record_fragment toggle (default OFF since 1.1.22). */
        const val KEY_RECORD_FRAGMENT = "record_fragment"
        fun isRecordFragmentEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences("zenmax_settings", Context.MODE_PRIVATE)
                .getBoolean(KEY_RECORD_FRAGMENT, false)

        /** QUIC allowed (default ON since 1.1.33). OFF = force everything onto TCP. */
        const val KEY_QUIC_ALLOWED = "quic_allowed"
        fun isQuicAllowed(ctx: Context): Boolean =
            ctx.getSharedPreferences("zenmax_settings", Context.MODE_PRIVATE)
                .getBoolean(KEY_QUIC_ALLOWED, true)

        /**
         * FakeDNS toggle (default ON, v2rayNG parity). ON = the byte-identical
         * modern sing-box shape (fakeip server entry — NOT the legacy
         * top-level object removed in 1.14 — + A/AAAA rule + store_fakeip).
         * OFF = no fakeip entry/rule, answers come real from `final: remote`,
         * store_fakeip=false (cache_file itself stays enabled).
         */
        const val KEY_FAKE_DNS = "fake_dns"
        fun isFakeDnsEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences("zenmax_settings", Context.MODE_PRIVATE)
                .getBoolean(KEY_FAKE_DNS, true)

        fun setFakeDnsEnabled(ctx: Context, on: Boolean) {
            ctx.getSharedPreferences("zenmax_settings", Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_FAKE_DNS, on).apply()
        }

        /** Stable outbound tag from server identity — order-independent.
         *  MUST include every field that changes the outbound JSON, otherwise two
         *  servers with same host:port:uuid but different path/sni/flow would share
         *  a tag, dedupe would drop one, and selecting the dropped one would
         *  actually switch to the other — the "wrong server" bug.
         */
        fun stableTag(s: VpnServer): String {
            val key = buildString {
                append(s.protocol.name); append('|')
                append(s.address); append(':'); append(s.port); append('|')
                append(s.uuid); append('|'); append(s.password); append('|')
                append(s.method); append('|')
                append(s.network); append('|'); append(s.headerType); append('|')
                append(s.hostHeader); append('|'); append(s.path); append('|')
                append(s.tls); append('|'); append(s.sni); append('|')
                append(s.insecure); append('|'); append(s.alpn); append('|')
                append(s.fingerprint); append('|'); append(s.publicKey); append('|')
                append(s.shortId); append('|'); append(s.flow); append('|')
                append(s.alterId); append('|'); append(s.security); append('|')
                append(s.obfs); append('|'); append(s.obfsPassword); append('|')
                append(s.congestionControl); append('|'); append(s.udpRelayMode)
            }
            return "s" + key.hashCode().toUInt().toString(16).padStart(8, '0')
        }
        private fun dedupeKey(s: VpnServer): String = buildString {
            append(s.protocol.name); append('|')
            append(s.address); append(':'); append(s.port); append('|')
            append(s.uuid); append('|'); append(s.password); append('|')
            append(s.method); append('|')
            append(s.network); append('|'); append(s.headerType); append('|')
            append(s.hostHeader); append('|'); append(s.path); append('|')
            append(s.tls); append('|'); append(s.sni); append('|')
            append(s.insecure); append('|'); append(s.alpn); append('|')
            append(s.fingerprint); append('|'); append(s.publicKey); append('|')
            append(s.shortId); append('|'); append(s.flow); append('|')
            append(s.alterId); append('|'); append(s.security); append('|')
            append(s.obfs); append('|'); append(s.obfsPassword); append('|')
            append(s.congestionControl); append('|'); append(s.udpRelayMode)
        }
    }

    sealed class State {
        data object Idle : State()
        data object Connecting : State()
        data object Connected : State()
        data class Failed(val reason: String) : State()
        data object Stopped : State()
    }

    @Volatile var state: State = State.Idle
        private set

    @Volatile private var runner: LibboxRunner? = null
    fun isRunning(): Boolean = runner?.isRunning() == true
    /** Public accessor for live core state (selected tag, outbounds). */
    fun currentRunner(): LibboxRunner? = runner
    private val runnerLock = Any()

    enum class Protocol { VMESS, VLESS, TROJAN, SHADOWSOCKS, HYSTERIA2, TUIC, WIREGUARD }

    /**
     * Full server descriptor — every field needed to build a complete outbound.
     * Serialized as JSON into the service Intent so nothing is lost en route.
     */
    data class VpnServer(
        val name: String,
        val address: String,
        val port: Int,
        val protocol: Protocol = Protocol.VMESS,
        // auth
        val uuid: String = "",
        val password: String = "",
        val method: String = "",
        // transport
        val network: String = "tcp",
        val headerType: String = "",
        val hostHeader: String = "",
        val path: String = "",
        // tls
        val tls: Boolean = false,
        val sni: String = "",
        val insecure: Boolean = false,
        val alpn: String = "",
        val fingerprint: String = "",
        val publicKey: String = "",
        val shortId: String = "",
        val flow: String = "",
        // vmess
        val alterId: Int = 0,
        val security: String = "auto",
        // hysteria2
        val obfs: String = "",
        val obfsPassword: String = "",
        // tuic
        val congestionControl: String = "",
        val udpRelayMode: String = "",
        val rawUri: String = "",
        /** Pre-cleaned UI name (cleanServerName at build time). Notification +
         *  tags must show exactly what Home shows; raw `name` stays untouched
         *  for identity/tag stability. Empty = legacy intent, fall back to name. */
        val displayName: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("name", name); put("address", address); put("port", port)
            put("protocol", protocol.name)
            put("uuid", uuid); put("password", password); put("method", method)
            put("network", network); put("headerType", headerType)
            put("hostHeader", hostHeader); put("path", path)
            put("tls", tls); put("sni", sni); put("insecure", insecure)
            put("alpn", alpn); put("fingerprint", fingerprint)
            put("publicKey", publicKey); put("shortId", shortId); put("flow", flow)
            put("alterId", alterId); put("security", security)
            put("obfs", obfs); put("obfsPassword", obfsPassword)
            put("congestionControl", congestionControl); put("udpRelayMode", udpRelayMode)
            put("rawUri", rawUri); put("displayName", displayName)
        }

        companion object {
            fun fromJson(o: JSONObject): VpnServer = VpnServer(
                name = o.optString("name", "server"),
                address = o.optString("address", ""),
                port = o.optInt("port", 443),
                protocol = try { Protocol.valueOf(o.optString("protocol", "VMESS")) } catch (_: Exception) { Protocol.VMESS },
                uuid = o.optString("uuid", ""),
                password = o.optString("password", ""),
                method = o.optString("method", ""),
                network = o.optString("network", "tcp"),
                headerType = o.optString("headerType", ""),
                hostHeader = o.optString("hostHeader", ""),
                path = o.optString("path", ""),
                tls = o.optBoolean("tls", false),
                sni = o.optString("sni", ""),
                insecure = o.optBoolean("insecure", false),
                alpn = o.optString("alpn", ""),
                fingerprint = o.optString("fingerprint", ""),
                publicKey = o.optString("publicKey", ""),
                shortId = o.optString("shortId", ""),
                flow = o.optString("flow", ""),
                alterId = o.optInt("alterId", 0),
                security = o.optString("security", "auto"),
                obfs = o.optString("obfs", ""),
                obfsPassword = o.optString("obfsPassword", ""),
                congestionControl = o.optString("congestionControl", ""),
                udpRelayMode = o.optString("udpRelayMode", ""),
                rawUri = o.optString("rawUri", ""),
                displayName = o.optString("displayName", "")
            )
        }
    }

    /**
     * Build sing-box config JSON for the given server.
     * Format verified with `sing-box check` 1.13.21 — all protocol shapes pass 12/12.
     *
     * DNS hardening (matches Karing behaviour):
     *  - ALL DNS goes through the tunnel: remote https server via `proxy` detour,
     *    `final: "remote"` — the local/plaintext resolver is never the default.
     *    Previously `final: "local"` leaked DNS outside the tunnel → ISP DNS
     *    poisoning → web.telegram.org CERT_INVALID errors.
     *  - FakeIP for non-direct domains: avoids DNS result leaking to apps and
     *    keeps the resolved address inside the tunnel address space.
     *  - QUIC blocked at route level: Google/YouTube prefer QUIC (UDP 443) which
     *    is slow through the tunnel; rejecting it forces browsers onto TCP+TLS
     *    where throughput is far better (same as Karing's default behaviour).
     */
    /**
     * Hot-swap support: when [allServers] is provided (non-empty), the config
     * contains ONE outbound per server (tag `s<index>`) plus a `selector`
     * group tagged `proxy` whose members are those tags. The selected server
     * is the group's `default`. Switching server at runtime then needs NO
     * tunnel restart: CommandClient.selectOutbound("proxy", "s<i>") — exactly
     * how Karing switches nodes while connected.
     */
    fun generateConfig(
        server: VpnServer,
        enableFragment: Boolean = false,
        allServers: List<VpnServer> = emptyList(),
        enableDpiBypass: Boolean = false,
        dnsProvider: DnsBootstrap.Provider = DnsBootstrap.CLOUDFLARE,
        // Pool contract (failover ownership): Auto OFF = single-member config,
        // no urltest group — the user's manual pick must stick, the core gets
        // nowhere to switch to. Auto ON = urltest group as before (core owns
        // instant in-pool failover, app owns pool membership). No death
        // detection here — composition only.
        autoPool: Boolean = true,
        // FakeDNS toggle (5.1): default follows the pref (ON). OFF removes
        // the fakeip entry + rule; everything resolves real via final.
        enableFakeIp: Boolean = true,
    ): String {
        LogCollector.i(TAG, "Generating config: ${server.name} ${server.protocol} ${server.address}:${server.port} (pool=${allServers.size})")
        val config = JSONObject()

        // Cache-file: VPN DNS routes everything via fakeip, which needs the
        // cache store (sing-box itself hints: "missing fakeip record, try
        // enable experimental.cache_file"). STABLE per-process path (A5):
        // a timestamped name orphaned FakeIP mappings on every reload(),
        // killing live connections after a switch. Probe keeps its own
        // isolated path.
        config.put("experimental", JSONObject().apply {
            put("cache_file", JSONObject().apply {
                put("enabled", true)
                put("path", java.io.File(context.cacheDir, "vpn-cache.db").absolutePath)
                put("store_fakeip", enableFakeIp)
            })
            put("clash_api", JSONObject().apply {
                put("external_controller", "127.0.0.1:0")
            })
        })
        config.put("log", JSONObject().apply {
            put("level", "info")
            put("timestamp", true)
        })

        // DNS — new format required by sing-box 1.12+ (legacy `address` servers FATAL in 1.13+)
        config.put("dns", JSONObject().apply {
            put("servers", JSONArray().apply {
                // Encrypted DNS THROUGH the tunnel — never visible to the ISP.
                // Bootstrap-poisoning fix (A1): the `server` is the PINNED IP
                // literal (1.1.1.1 etc.) — system DNS is never consulted for
                // the DoH endpoint itself. TLS SNI stays the real hostname
                // via tls.server_name (IP literals carry no SANs, so the
                // hostname must come from there, not from `server`).
                // Providers without a pinned IP (custom URL) keep the
                // hostname fallback, bootstrapped via default_domain_resolver.
                put(JSONObject().apply {
                    put("type", "https")
                    put("tag", "remote")
                    val dohIp = dnsProvider.pinIp.takeIf {
                        it.isNotEmpty() && it != dnsProvider.host && DnsBootstrap.isIpLiteral(it)
                    }
                    if (dohIp != null) {
                        put("server", dohIp)
                        put("tls", JSONObject().apply {
                            put("enabled", true)
                            put("server_name", dnsProvider.host)
                        })
                    } else {
                        put("server", dnsProvider.host)
                    }
                    if (dnsProvider.path != "/dns-query") put("path", dnsProvider.path)
                    put("detour", "proxy")
                })
                // Only used for bootstrapping the proxy server's own domain
                // (default_domain_resolver) — a single plaintext lookup of the
                // proxy host cannot be avoided without an IP-address entry.
                put(JSONObject().apply {
                    put("type", "local")
                    put("tag", "local")
                    put("detour", "direct")
                })
                // FakeIP DNS server (new-style type server, sing-box 1.12+).
                // Hands out synthetic addresses for proxied domains so upstream
                // DNS answers can never be poisoned and connections always stay
                // inside the tunnel. The legacy top-level `dns.fakeip` object was
                // removed in 1.14 — must be a server entry, NOT a `fakeip` object.
                // OFF (toggle): entry omitted entirely — see rules below.
                if (enableFakeIp) {
                    put(JSONObject().apply {
                        put("type", "fakeip")
                        put("tag", "fakeip")
                        put("inet4_range", "198.18.0.0/15")
                        put("inet6_range", "fc00::/18")
                    })
                }
            })
            put("rules", JSONArray().apply {
                // Resolve A/AAAA via FakeIP — everything else (HTTPS/SVCB etc.)
                // goes to `final` (remote, in-tunnel) so clients get no real IPs.
                // OFF: no rule — all queries go to `final: remote` (real IPs).
                if (enableFakeIp) {
                    put(JSONObject().apply {
                        put("query_type", JSONArray().apply {
                            put("A"); put("AAAA")
                        })
                        put("server", "fakeip")
                    })
                }
            })
            put("final", "remote")
            // prefer_ipv4 (A4): coherent with the dual-stack FakeIP ranges +
            // dual-stack TUN below — v4 answers win, v6 still resolves.
            // (ipv4_only + inet6_range set was a mixed state.)
            put("strategy", "prefer_ipv4")
        })

        // TUN inbound
        config.put("inbounds", JSONArray().apply {
            put(JSONObject().apply {
                put("type", "tun")
                put("tag", "tun-in")
                put("interface_name", "tun0")
                put("address", JSONArray().apply {
                    put("172.19.0.1/30")
                    put("fdfe:dcba:9876::1/126")
                })
                // User-tunable (Settings → MTU, 1280..1500, default 1280).
                put("mtu", try { getMtu(context) } catch (_: Exception) { MTU_DEFAULT })
                put("auto_route", true)
                put("strict_route", true)
                // gvisor + MTU 1280: gvisor is the PROVEN reliable stack on this
                // device (1.0.13/1.0.15 user-confirmed; `system` stack in libbox
                // 1.14 connected but passed no traffic — 1.0.14 regression).
                // MTU 1280 (RFC 8200 IPv6 minimum) fixes the PMTUD black hole on
                // Iranian carriers: they filter ICMP "Fragmentation Needed", so
                // 1500-byte packets silently drop and large uploads/downloads
                // stall ("کرم ریختن"). 1280 packets always fit any IPv6 path.
                // WireGuard already uses 1280 (project default) for the same reason.
                put("stack", "gvisor")
            })
        })

        // Outbounds: proxy (+ optional Karing-style urltest pool) + direct + block.
        config.put("outbounds", JSONArray().apply {
            val pool = if (autoPool) allServers.ifEmpty { listOf(server) } else listOf(server)
            if (!autoPool && allServers.size > 1) {
                LogCollector.i(TAG, "Manual mode — single-member config (pool of ${allServers.size} suppressed, no urltest)")
            }
            if (pool.size > 1) {
                // Karing/mihomo model: the LIVE config carries a urltest group.
                // The core health-checks members on `interval` and sends traffic
                // to the fastest ALIVE node — switching happens INSIDE the core,
                // no teardown, no app-side state. Launched server is first so
                // first traffic flows even before the first round completes.
                val memberTags = mutableListOf<String>()
                val seenTags = HashSet<String>()
                val launchedTag = stableTag(server)
                val orderedPool = pool.sortedWith(compareBy { if (stableTag(it) == launchedTag) 0 else 1 })
                for (s in orderedPool) {
                    val tag = stableTag(s)
                    if (!seenTags.add(tag)) continue // same node exported twice by provider
                    try {
                        put(buildOutbound(s, enableFragment, enableDpiBypass).put("tag", tag))
                        memberTags.add(tag)
                    } catch (e: Exception) {
                        LogCollector.e(TAG, "Skipping bad outbound ${s.address}:${s.port} (${s.name}): ${e.message}")
                        // isolated — one bad node never breaks the pool
                    }
                }
                // launchedTag must be first so even if default is ignored, traffic goes via correct node
                if (memberTags.firstOrNull() != launchedTag && memberTags.contains(launchedTag)) {
                    memberTags.remove(launchedTag)
                    memberTags.add(0, launchedTag)
                }
                put(JSONObject().apply {
                    put("type", "urltest")
                    put("tag", "proxy") // route/DNS already point at tag "proxy" — unchanged semantics
                    put("outbounds", JSONArray(memberTags))
                    put("url", "https://www.gstatic.com/generate_204")
                    // Interval only IMPROVES selection (find faster). Dead-node
                    // failover is dial-driven: DialContext failure deletes the
                    // member's history -> next Select() skips it instantly
                    // (verified in sing-box protocol/group/urltest.go).
                    // 15m: interval only catches zombies; ranking is owned by
                    // the app (rate-ordered pool) + watchdog. 2m was pure tax.
                    put("interval", "15m")
                    put("idle_timeout", "30m")
                    put("tolerance", 50)
                    // Seamless: existing connections stay on the old node until they die
                    put("interrupt_exist_connections", false)
                })
                LogCollector.i(TAG, "URLTest pool: ${memberTags.size} unique, first=$launchedTag (core-side hot select)")
            } else {
                // Item 8: same skip-bad discipline as the pool path — but a
                // single has no alternative member, so a bad outbound fails
                // THIS connect loudly (server identity in the message) instead
                // of dying later inside checkConfig with no context.
                try {
                    put(buildOutbound(server, enableFragment, enableDpiBypass))
                } catch (e: Exception) {
                    LogCollector.e(TAG, "Single outbound ${server.address}:${server.port} (${server.name}) invalid: ${e.message}")
                    throw IllegalArgumentException("Server '${server.name}' is invalid (${e.message})")
                }
            }
            put(JSONObject().apply {
                put("type", "direct")
                put("tag", "direct")
            })
            put(JSONObject().apply {
                put("type", "block")
                put("tag", "block")
            })
        })

        // Route-level sniff: FakeIP requires domain sniffing (TLS ClientHello /
        // HTTP Host) so sing-box can map a connection to a fake-IP's real domain.
        config.put("route", JSONObject().apply {
            put("rules", JSONArray().apply {
                put(JSONObject().apply {
                    put("action", "sniff")
                })
                put(JSONObject().apply {
                    put("protocol", "dns")
                    put("action", "hijack-dns")
                })
                // DoT / Private-DNS (:853) bypasses hijack-dns (:53 only) and
                // would leak outside the tunnel — reject it so clients fall
                // back to in-tunnel :53. Matches TCP+UDP (no network filter).
                put(JSONObject().apply {
                    put("port", 853)
                    put("action", "reject")
                })
                // QUIC gate (Settings → QUIC, default ON): when OFF, QUIC and
                // UDP/443 are rejected to force everything onto TCP.
                val quicAllowed = try { isQuicAllowed(context) } catch (_: Exception) { true }
                if (!quicAllowed) {
                    // Block QUIC (UDP 443) — forces browsers onto TCP where tunnel
                    // throughput is much better (Karing does the same).
                    put(JSONObject().apply {
                        put("protocol", "quic")
                        put("action", "reject")
                    })
                    put(JSONObject().apply {
                        put("port", 443)
                        put("network", "udp")
                        put("action", "reject")
                    })
                }
            })
            put("auto_detect_interface", false)
            put("override_android_vpn", true)
            // Explicit default: unmatched traffic goes through the tunnel.
            // `direct` stays live via the local-DNS detour (bootstrap only).
            put("final", "proxy")
            // Required in 1.12+: replaces deprecated `outbound:any` DNS rule;
            // bootstrap-resolves the proxy server domain via system DNS (direct).
            put("default_domain_resolver", JSONObject().apply { put("server", "local") })
        })

        return config.toString(2)
    }

    // ── Outbound builders (shapes verified against sing-box 1.13.21) ──────────

    /** Public wrapper so [com.zenmax.vpn.service.ProbeCoreRunner] can reuse the exact same outbound serialization. */
    fun buildOutboundPublic(server: VpnServer, enableFragment: Boolean = false, enableDpiBypass: Boolean = false): JSONObject =
        buildOutbound(server, enableFragment, enableDpiBypass)

    private fun buildOutbound(server: VpnServer, enableFragment: Boolean = false, enableDpiBypass: Boolean = false): JSONObject {
        return when (server.protocol) {
            Protocol.VMESS -> JSONObject().apply {
                put("type", "vmess")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("uuid", server.uuid)
                put("alter_id", server.alterId)
                put("security", server.security.ifEmpty { "auto" })
                addTransport(server)
                addTls(server, force = false, enableFragment = enableFragment, enableDpiBypass = enableDpiBypass)
            }
            Protocol.VLESS -> JSONObject().apply {
                put("type", "vless")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("uuid", server.uuid)
                if (server.flow.isNotEmpty()) put("flow", server.flow)
                addTransport(server)
                addTls(server, force = false, enableFragment = enableFragment, enableDpiBypass = enableDpiBypass)
            }
            Protocol.TROJAN -> JSONObject().apply {
                put("type", "trojan")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("password", server.password.ifEmpty { server.uuid })
                addTransport(server)
                addTls(server, force = false, enableFragment = enableFragment, enableDpiBypass = enableDpiBypass)
            }
            Protocol.SHADOWSOCKS -> JSONObject().apply {
                put("type", "shadowsocks")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("method", server.method.ifEmpty { "aes-256-gcm" })
                put("password", server.password.ifEmpty { server.uuid })
            }
            Protocol.HYSTERIA2 -> JSONObject().apply {
                put("type", "hysteria2")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("password", server.password.ifEmpty { server.uuid })
                if (server.obfs.isNotEmpty()) {
                    put("obfs", JSONObject().apply {
                        put("type", server.obfs)               // salamander
                        put("password", server.obfsPassword)
                    })
                }
                addTls(server, force = true, enableDpiBypass = enableDpiBypass)
            }
            Protocol.TUIC -> JSONObject().apply {
                put("type", "tuic")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("uuid", server.uuid)
                if (server.password.isNotEmpty()) put("password", server.password)
                if (server.congestionControl.isNotEmpty()) put("congestion_control", server.congestionControl)
                if (server.udpRelayMode.isNotEmpty()) put("udp_relay_mode", server.udpRelayMode)
                addTls(server, force = true, defaultAlpn = "h3", enableDpiBypass = enableDpiBypass)
            }
            Protocol.WIREGUARD -> JSONObject().apply {
                put("type", "wireguard")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("private_key", server.uuid)
                put("peer_public_key", server.publicKey)
                put("mtu", 1280)
            }
        }
    }

    /**
     * Build the `transport` object from network/headerType/path/hostHeader.
     * sing-box 1.13 rejects `network: "ws"/"grpc"` on outbounds — transport object only.
     */
    private fun JSONObject.addTransport(s: VpnServer) {
        val net = s.network.trim().lowercase()
        val header = s.headerType.trim().lowercase()
        val transport: JSONObject? = when {
            net == "ws" -> JSONObject().apply {
                put("type", "ws")
                put("path", s.path.ifEmpty { "/" })
                if (s.hostHeader.isNotEmpty()) put("headers", JSONObject().put("Host", s.hostHeader))
            }
            net == "httpupgrade" -> JSONObject().apply {
                put("type", "httpupgrade")
                put("path", s.path.ifEmpty { "/" })
                if (s.hostHeader.isNotEmpty()) put("host", s.hostHeader)
            }
            net == "grpc" -> JSONObject().apply {
                put("type", "grpc")
                put("service_name", s.path.ifEmpty { s.hostHeader.ifEmpty { "/" } })
            }
            (net == "h2") || (net == "tcp" && header == "http") -> JSONObject().apply {
                put("type", "http")
                if (s.hostHeader.isNotEmpty()) put("host", JSONArray().put(s.hostHeader))
                put("path", s.path.ifEmpty { "/" })
            }
            else -> null // plain tcp — no transport key
        }
        if (transport != null) put("transport", transport)
    }

    /**
     * Build the `tls` object for the outbound.
     *
     * Anti-DPI defaults (client-side, no server change needed — see
     * /tmp/zenmax/client-only-deep-research.md):
     *  - `record_fragment: true` — splits the TLS handshake into multiple records
     *    so cheap DPI boxes can't read the SNI from the first record and can't
     *    tag the flow for SNI-based upload throttling. Server sees normal TLS.
     *  - uTLS fingerprint defaults to `android` (ZenMax IS an Android app —
     *    most natural ClientHello for mobile traffic) whenever the subscription
     *    doesn't specify one (`fp=`). Reality keeps its own handshake and must
     *    NOT be uTLS-fragmented, so both defaults are skipped for Reality.
     * DPI Bypass toggle: raw TLS (NO utls object — same intent as Xray
     * `unsafe`) + TLS 1.2 cipher allowlist + fragment, applied to every
     * plain-TLS outbound. Reality is untouched (fingerprint is protocol).
     */
    /**
     * uTLS fingerprints sing-box actually knows. Anything else (notably
     * Xray-world `unsafe`/`none` stamped by proxy-builder-style subs) fails
     * checkConfig — and in a multi-outbound probe config ONE bad value kills
     * the WHOLE chunk. Always sanitize; never pass raw link fp through.
     */
    private val VALID_UTLS = setOf(
        "chrome", "firefox", "safari", "ios", "android", "edge",
        "360", "qq", "random", "randomized"
    )

    /**
     * TLS 1.2 cipher allowlist for DPI Bypass (Cloudflare trick). Only Go-known
     * names — an unknown name fails checkConfig exactly like a bad fingerprint.
     * TLS 1.3 suites are not configurable in sing-box, so they are omitted.
     */
    private val DPI_CIPHERS = listOf(
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA",
        "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
        "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA",
        "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA"
    )

    private fun sanitizeFp(raw: String, default: String): String {
        val f = raw.trim()
        if (f.isEmpty()) return default
        if (f.equals("none", ignoreCase = true) || f.equals("unsafe", ignoreCase = true)) {
            LogCollector.w(TAG, "Fingerprint '$f' is Xray-only — using $default")
            return default
        }
        if (!VALID_UTLS.contains(f.lowercase())) {
            LogCollector.w(TAG, "Unknown fingerprint '$f' — using $default")
            return default
        }
        return f
    }

    /**
     * Cipher names accepted from a link's `cs=` param. ONLY names proven
     * against sing-box checkConfig (DPI_CIPHERS) — sing-box rejects several
     * Go-valid names (e.g. the SHA256-CBC pair), and ONE bad value kills the
     * WHOLE multi-outbound chunk (seen in field log 1.1.34). TLS 1.3 names
     * are NOT configurable in Go/sing-box (always on) and are dropped.
     */
    private val GO_TLS12_CIPHERS: Set<String> = DPI_CIPHERS.toSet()

    /** Per-link enhancement recipe (proxy-builder `cs`/`fm`/`fp` params). */
    data class TlsRecipe(
        val forceRaw: Boolean = false,
        val forceFragment: Boolean = false,
        val ciphers: List<String>? = null,
    )

    fun hasRecipe(rawUri: String, fp: String): Boolean {
        val r = recipeOf(rawUri, fp)
        return r.forceRaw || r.forceFragment || r.ciphers != null
    }

    /**
     * Derive the enhancement recipe from the original link: `fp=unsafe|none`
     * means Raw (no uTLS — same intent as the recipe), `fm=` present forces
     * fragment (closest sing-box translation of the Xray mask), `cs=`
     * supplies cipher_suites (TLS 1.2 subset only). No migration needed —
     * rawUri is already stored on every server.
     */
    private fun recipeOf(rawUri: String, fp: String): TlsRecipe {
        val forceRaw = fp.equals("unsafe", ignoreCase = true) || fp.equals("none", ignoreCase = true)
        if (rawUri.isEmpty()) return TlsRecipe(forceRaw = forceRaw)
        var forceFragment = false
        var ciphers: List<String>? = null
        try {
            val q = rawUri.substringAfter("?", "").substringBefore("#", "")
            if (q.contains("=")) {
                for (part in q.split("&")) {
                    val eq = part.indexOf("=")
                    if (eq <= 0) continue
                    val value = try {
                        java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                    } catch (_: Exception) { part.substring(eq + 1) }
                    when (part.substring(0, eq).lowercase()) {
                        "fm" -> if (value.isNotBlank()) forceFragment = true
                        "cs" -> {
                            val picked = value.split(":").map { it.trim() }
                                .filter { it in GO_TLS12_CIPHERS }.distinct()
                            if (picked.isNotEmpty()) ciphers = picked
                        }
                    }
                }
            }
        } catch (e: Exception) {
            LogCollector.w(TAG, "recipe parse failed: ${e.message}")
        }
        return TlsRecipe(forceRaw, forceFragment, ciphers)
    }

    private fun JSONObject.addTls(s: VpnServer, force: Boolean, defaultAlpn: String? = null, enableFragment: Boolean = false, enableDpiBypass: Boolean = false) {
        val rawPk = s.publicKey.trim()
        val isValidPk = rawPk.length >= 20 && !rawPk.equals("enabled", ignoreCase = true) && !rawPk.equals("true", ignoreCase = true) && !rawPk.equals("1", ignoreCase = true)
        val reality = isValidPk
        if (!force && !s.tls && !reality) return
        if (s.publicKey.isNotEmpty() && !isValidPk) {
            LogCollector.w(TAG, "Invalid reality publicKey '$rawPk' for ${s.address}:${s.port} — skipping reality (treating as plain TLS)")
        }
        val tls = JSONObject().apply {
            put("enabled", true)
            if (s.sni.isNotEmpty()) put("server_name", s.sni)
            if (s.insecure) put("insecure", true)
            val alpnRaw = if (defaultAlpn != null && s.alpn.isEmpty()) defaultAlpn else s.alpn
            val alpnList = alpnRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            if (alpnList.isNotEmpty()) put("alpn", JSONArray(alpnList))
            if (!reality) {
                // Diagnosis profile (Settings → Clean handshake): pure-Go
                // ClientHello — no utls, no custom ciphers, no fragment, no
                // record_fragment. Minimal wire signature for DPI that keys
                // on evasion artifacts. Default OFF.
                val clean = try { isCleanHandshakeEnabled(context) } catch (_: Exception) { false }
                if (clean) {
                    if (s.sni.isNotEmpty()) put("server_name", s.sni)
                    if (s.insecure) put("insecure", true)
                    if (alpnList.isNotEmpty()) put("alpn", JSONArray(alpnList))
                } else if (enableDpiBypass) {
                    // Raw-TLS disguise: no utls at all + common ciphers, and
                    // deliberately NO fragment of any kind — carriers that
                    // RST-kill evasion artifacts pass a clean Raw handshake.
                    put("cipher_suites", JSONArray(DPI_CIPHERS))
                } else {
                    // Link's own recipe (PattNG-style enhanced subs: fp=unsafe|none,
                    // fm=, cs=): applies even with all switches OFF. Plain links
                    // without a recipe behave EXACTLY as before (zero change).
                    val recipe = recipeOf(s.rawUri, s.fingerprint)
                    val linkRecipe = recipe.forceRaw || recipe.forceFragment || recipe.ciphers != null
                    // Sanitized — an unknown fp (e.g. Xray `unsafe`) fails
                    // checkConfig for the whole config, not just this server.
                    // (Only evaluated when utls is actually used below —
                    // Raw-recipe servers never reach sanitizeFp, no log spam.)
                    if (linkRecipe && recipe.forceRaw) {
                        // fp=unsafe|none on this link: Raw for exactly this server.
                        put("cipher_suites", JSONArray(recipe.ciphers ?: DPI_CIPHERS))
                        // ISOLATION TEST 1.1.36: recipe fragment DISABLED to see
                        // whether the fragment SHAPE (Xray-exact vs sing-box
                        // generic) is what DPI kills. If this connects, the
                        // killer is the fragment shape; if not, cipher order/set.
                    } else {
                        val fp = sanitizeFp(s.fingerprint, "android")
                        put("utls", JSONObject().apply {
                            put("enabled", true)
                            put("fingerprint", fp)
                        })
                        if (linkRecipe && recipe.ciphers != null) put("cipher_suites", JSONArray(recipe.ciphers))
                        // record_fragment is opt-in (standalone toggle, aggressive,
                        // bypass) — or forced by this link's own fm= mask.
                        // Splitting helps against SNI-classification throttling,
                        // but evasion artifacts got RST-killed on some carriers.
                        val recFrag = try {
                            isRecordFragmentEnabled(context)
                        } catch (_: Exception) { false }
                        if (enableFragment || recFrag) {
                            put("record_fragment", true)
                        }
                        // ISOLATION TEST 1.1.36: link fm= ignored (see above).
                        if (enableFragment) put("fragment", true)
                    }
                }
            }
            if (reality) {
                // Reality REQUIRES uTLS — sanitize the value, keep the mechanism.
                val fp = sanitizeFp(s.fingerprint, "chrome")
                put("utls", JSONObject().apply {
                    put("enabled", true)
                    put("fingerprint", fp)
                })
                put("reality", JSONObject().apply {
                    put("enabled", true)
                    put("public_key", rawPk)
                    if (s.shortId.isNotEmpty()) put("short_id", s.shortId)
                })
            }
        }
        put("tls", tls)
    }

    /**
     * Create a bare CommandServer for the ProbeCoreRunner (no VpnService, no TUN).
     * The probe core runs the same libbox engine but with a config that has no
     * tun inbound — PlatformInterface callbacks that touch TUN never fire.
     */
    fun newProbeRunner(): io.nekohasekai.libbox.CommandServer {
        val runner = ProbePlatformStub(context)
        return io.nekohasekai.libbox.Libbox.newCommandServer(runner, runner)
    }

    /**
     * Generate config for the first server in a list (convenience). */
    fun generateConfigForServers(servers: List<VpnServer>, enableFragment: Boolean = false, enableDpiBypass: Boolean = false, dnsProvider: DnsBootstrap.Provider = DnsBootstrap.CLOUDFLARE): String {
        require(servers.isNotEmpty()) { "Server list is empty" }
        return generateConfig(servers.first(), enableFragment, emptyList(), enableDpiBypass, dnsProvider)
    }

    /**
     * Start sing-box via libbox.
     *
     * @param configJson Valid sing-box JSON config (TUN inbound, no fd field)
     * @param vpnService The VpnService instance (for TUN fd creation + socket protect)
     */
    suspend fun start(configJson: String, vpnService: VpnService) = withContext(Dispatchers.IO) {
        try {
            state = State.Connecting
            LogCollector.i(TAG, "Starting sing-box (libbox)... config=${configJson.length} bytes")

            synchronized(runnerLock) {
                if (runner == null) runner = LibboxRunner(context, vpnService)
            }
            runner!!.start(configJson)

            state = State.Connected
            LogCollector.i(TAG, "sing-box running (libbox)")
            Log.i(TAG, "sing-box started")
        } catch (e: Exception) {
            state = State.Failed(e.message ?: "unknown error")
            Log.e(TAG, "Failed to start sing-box", e)
            LogCollector.e(TAG, "sing-box start FAILED: ${e.message}", e)
            throw e
        }
    }

    /**
     * Hot-swap the live tunnel to [target] WITHOUT stopping the VPN.
     * Requires the config to have been generated with a selector pool
     * (allServers non-empty). The pool member tags are s0..sN built in the
     * same order as the deduped list, so we resolve the tag by matching
     * protocol+address+port+credentials — the same key used at build time.
     */
    fun switchServer(target: VpnServer, pool: List<VpnServer>): Result<Unit> {
        val r: LibboxRunner?
        synchronized(runnerLock) { r = runner }
        val runnerRef = r ?: return Result.failure(IllegalStateException("Engine not running"))
        if (!runnerRef.isRunning()) return Result.failure(IllegalStateException("Engine not running"))
        val tag = stableTag(target)
        val poolTags = pool.map { stableTag(it) }.toSet()
        LogCollector.i(TAG, "switchServer: target=${target.name} tag=$tag poolSize=${pool.size} poolTags=${poolTags.size}")
        if (tag !in poolTags) {
            LogCollector.e(TAG, "switchServer FAILED: tag=$tag NOT in poolTags (${poolTags.take(5)}...)")
            return Result.failure(IllegalArgumentException("Server not in selector pool (tag=$tag)"))
        }
        // selectOutbound works (proven by manual path) — use it directly
        val res = runnerRef.selectOutbound("proxy", tag)
        if (res.isSuccess) {
            LogCollector.i(TAG, "switchServer OK: ${target.name} (tag=$tag)")
        } else {
            LogCollector.e(TAG, "switchServer selectOutbound FAILED: ${res.exceptionOrNull()?.message}")
        }
        return res
    }

    /**
     * Reload the LIVE engine with a new config (no TUN teardown).
     * Cross-pool (sub-to-sub) switches use this; falls back to full
     * stop+start at the call site when it fails.
     */
    fun reload(configJson: String): Result<Unit> {
        val r: LibboxRunner?
        synchronized(runnerLock) { r = runner }
        return r?.reload(configJson)
            ?: Result.failure(IllegalStateException("Engine not running"))
    }

    /** Live per-connection counters from the engine (death wave). Null when stopped. */
    fun connStatsFlow(): kotlinx.coroutines.flow.StateFlow<LibboxRunner.ConnStats?>? {
        synchronized(runnerLock) { return runner?.connStats }
    }

    /** Live traffic snapshots from the engine (watchdog). Null when stopped. */
    fun tunnelStatusFlow(): kotlinx.coroutines.flow.StateFlow<LibboxRunner.TunnelStatus?>? {
        synchronized(runnerLock) { return runner?.status }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        val r: LibboxRunner?
        synchronized(runnerLock) { r = runner; runner = null }
        try {
            r?.stop()
            state = State.Stopped
            Log.i(TAG, "sing-box stopped")
            LogCollector.i(TAG, "sing-box engine stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping sing-box", e)
            LogCollector.e(TAG, "Error stopping sing-box: ${e.message}")
        }
    }

    /** Blocking stop for onDestroy() — safe to call from any thread, no coroutines needed. */
    fun runnerStopBlocking() {
        val r: LibboxRunner?
        synchronized(runnerLock) { r = runner; runner = null }
        try {
            r?.stop()
            state = State.Stopped
            LogCollector.i(TAG, "sing-box engine stopped (blocking)")
        } catch (e: Exception) {
            LogCollector.e(TAG, "Error stopping sing-box (blocking): ${e.message}")
        }
    }
}
