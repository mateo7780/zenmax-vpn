package com.zenmax.vpn.service

import android.content.Context
import android.util.Log
import com.zenmax.vpn.log.LogCollector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * SingBoxManager - wraps sing-box (libbox) configuration and lifecycle.
 *
 * Currently a compilable stub. Swap [LibboxStub] with the real
 * `io.nekohasekai:libbox` binding when the NDK module is ready.
 *
 * Responsibilities:
 *  - Generate sing-box JSON config from [VpnServer] list
 *  - Start / stop the underlying VPN engine
 *  - Expose connection state for UI
 */
class SingBoxManager(private val context: Context) {

    companion object {
        private const val TAG = "SingBoxManager"
    }

    sealed class State {
        data object Idle : State()
        data object Connecting : State()
        data class Connected(val serverName: String) : State()
        data class Failed(val reason: String) : State()
        data object Stopped : State()
    }

    var state: State = State.Idle
        private set

    private var libbox: LibboxStub? = null

    /** Minimal server model — compatible with data layer when available. */
    data class VpnServer(
        val name: String,
        val address: String,
        val port: Int,
        val protocol: Protocol = Protocol.VMESS,
        val uuid: String = "",
        val alterId: Int = 0,
        val security: String = "auto",
        val network: String = "tcp",
        val tls: Boolean = false,
        val sni: String = "",
        val rawUri: String = ""
    )

    enum class Protocol { VMESS, VLESS, TROJAN, SHADOWSOCKS, WIREGUARD }

    /**
     * Build sing-box config JSON for the given server.
     * Produces a valid sing-box 1.8+ config with TUN inbound and single outbound.
     */
    fun generateConfig(server: VpnServer, tunFd: Int? = null): String {
        LogCollector.i(TAG, "Generating config: ${server.name} ${server.protocol} ${server.address}:${server.port}")
        val config = JSONObject()

        // log
        config.put("log", JSONObject().apply {
            put("level", "info")
            put("timestamp", true)
        })

        // DNS
        config.put("dns", JSONObject().apply {
            put("servers", JSONArray().apply {
                put(JSONObject().apply {
                    put("tag", "google")
                    put("address", "tls://8.8.8.8")
                })
                put(JSONObject().apply {
                    put("tag", "local")
                    put("address", "223.5.5.5")
                    put("detour", "direct")
                })
            })
            put("rules", JSONArray().apply {
                put(JSONObject().apply {
                    put("outbound", "any")
                    put("server", "local")
                })
            })
            put("strategy", "ipv4_only")
        })

        // inbounds - TUN
        config.put("inbounds", JSONArray().apply {
            put(JSONObject().apply {
                put("type", "tun")
                put("tag", "tun-in")
                put("interface_name", "tun0")
                put("address", JSONArray().apply {
                    put("172.19.0.1/30")
                    put("fd00::1/126")
                })
                put("mtu", 9000)
                put("auto_route", true)
                put("strict_route", false)
                put("stack", "mixed")
                tunFd?.let { put("fd", it) }
            })
        })

        // outbounds
        config.put("outbounds", JSONArray().apply {
            put(buildOutbound(server))
            put(JSONObject().apply {
                put("type", "direct")
                put("tag", "direct")
            })
            put(JSONObject().apply {
                put("type", "block")
                put("tag", "block")
            })
            put(JSONObject().apply {
                put("type", "dns")
                put("tag", "dns-out")
            })
        })

        config.put("route", JSONObject().apply {
            put("rules", JSONArray().apply {
                put(JSONObject().apply {
                    put("protocol", "dns")
                    put("outbound", "dns-out")
                })
            })
            put("auto_detect_interface", true)
        })

        return config.toString(2)
    }

    private fun buildOutbound(server: VpnServer): JSONObject {
        return when (server.protocol) {
            Protocol.VMESS -> JSONObject().apply {
                put("type", "vmess")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("uuid", server.uuid)
                put("alter_id", server.alterId)
                put("security", server.security)
                put("network", server.network)
                if (server.tls) {
                    put("tls", JSONObject().apply {
                        put("enabled", true)
                        if (server.sni.isNotEmpty()) put("server_name", server.sni)
                        put("insecure", false)
                    })
                }
            }
            Protocol.VLESS -> JSONObject().apply {
                put("type", "vless")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("uuid", server.uuid)
                put("network", server.network)
                if (server.tls) {
                    put("tls", JSONObject().apply {
                        put("enabled", true)
                        if (server.sni.isNotEmpty()) put("server_name", server.sni)
                    })
                }
            }
            Protocol.TROJAN -> JSONObject().apply {
                put("type", "trojan")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("password", server.uuid)
                put("tls", JSONObject().apply {
                    put("enabled", true)
                    if (server.sni.isNotEmpty()) put("server_name", server.sni)
                })
            }
            Protocol.SHADOWSOCKS -> JSONObject().apply {
                put("type", "shadowsocks")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("method", server.security.ifEmpty { "aes-256-gcm" })
                put("password", server.uuid)
            }
            Protocol.WIREGUARD -> JSONObject().apply {
                put("type", "wireguard")
                put("tag", "proxy")
                put("server", server.address)
                put("server_port", server.port)
                put("private_key", server.uuid)
                put("peer_public_key", server.sni)
                put("mtu", 1280)
            }
        }
    }

    /** Generate config for the first server in a list (convenience). */
    fun generateConfigForServers(servers: List<VpnServer>, tunFd: Int? = null): String {
        require(servers.isNotEmpty()) { "Server list is empty" }
        return generateConfig(servers.first(), tunFd)
    }

    /**
     * Start sing-box with the given config JSON.
     * Stub implementation — delegates to [LibboxStub].
     */
    suspend fun start(configJson: String) = withContext(Dispatchers.IO) {
        try {
            state = State.Connecting
            Log.i(TAG, "Starting sing-box, config size=${configJson.length}")
            LogCollector.i(TAG, "Starting sing-box engine (config ${configJson.length} chars)")
            if (libbox == null) libbox = LibboxStub(context)
            libbox?.start(configJson)
            val serverName = try {
                JSONObject(configJson).getJSONArray("outbounds").getJSONObject(0).optString("server", "proxy")
            } catch (_: Exception) { "proxy" }
            state = State.Connected(serverName)
            Log.i(TAG, "sing-box started")
            LogCollector.i(TAG, "sing-box engine started → $serverName")
        } catch (e: Exception) {
            state = State.Failed(e.message ?: "unknown error")
            Log.e(TAG, "Failed to start sing-box", e)
            LogCollector.e(TAG, "sing-box start FAILED: ${e.message}", e)
            throw e
        }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        try {
            libbox?.stop()
            libbox = null
            state = State.Stopped
            Log.i(TAG, "sing-box stopped")
            LogCollector.i(TAG, "sing-box engine stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping sing-box", e)
            LogCollector.e(TAG, "Error stopping sing-box: ${e.message}")
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Stub for libbox — replace with real `libbox.BoxService` later
    // ──────────────────────────────────────────────────────────────

    /**
     * Minimal stub that mimics the libbox API surface.
     * TODO: Replace with real implementation:
     *   import io.nekohasekai.libbox.Libbox
     *   import io.nekohasekai.libbox.BoxService
     *
     * Real usage:
     *   val svc = Libbox.newService(configJson, ...)
     *   svc.start()
     */
    private class LibboxStub(private val context: Context) {
        private var running = false

        fun start(config: String) {
            // Validate JSON is parseable
            JSONObject(config)
            // In real libbox this would call Libbox.newService + service.start()
            // and set up the TUN fd via service.set tun file descriptor.
            running = true
            Log.d(TAG, "[STUB] Libbox started (no real tunnel)")
            LogCollector.w(TAG, "[STUB] sing-box stub active — no real tunnel. This is MVP placeholder.")
        }

        fun stop() {
            if (running) {
                running = false
                Log.d(TAG, "[STUB] Libbox stopped")
            }
        }
    }
}
