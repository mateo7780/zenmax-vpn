package com.zenmax.vpn.service

import android.content.Context
import android.net.VpnService
import android.util.Log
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
 * Responsibilities:
 *  - Generate sing-box JSON config from [VpnServer]
 *  - Start / stop the libbox subprocess service
 *  - Expose connection state for UI
 */
class SingBoxManager(private val context: Context) {

    companion object {
        private const val TAG = "SingBoxManager"
    }

    sealed class State {
        data object Idle : State()
        data object Connecting : State()
        data object Connected : State()
        data class Failed(val reason: String) : State()
        data object Stopped : State()
    }

    var state: State = State.Idle
        private set

    private var runner: LibboxRunner? = null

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
     * Produces a valid sing-box 1.11+ config with TUN inbound and single outbound.
     */
    fun generateConfig(server: VpnServer): String {
        LogCollector.i(TAG, "Generating config: ${server.name} ${server.protocol} ${server.address}:${server.port}")
        val config = JSONObject()

        // log
        config.put("log", JSONObject().apply {
            put("level", "info")
            put("timestamp", true)
        })

        // DNS (new format for sing-box 1.12+)
        config.put("dns", JSONObject().apply {
            put("servers", JSONArray().apply {
                put(JSONObject().apply {
                    put("tag", "remote")
                    put("address", "https://1.1.1.1/dns-query")
                    put("detour", "proxy")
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
            put("final", "remote")
            put("strategy", "prefer_ipv4")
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
    fun generateConfigForServers(servers: List<VpnServer>): String {
        require(servers.isNotEmpty()) { "Server list is empty" }
        return generateConfig(servers.first())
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

            if (runner == null) runner = LibboxRunner(context, vpnService)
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

    suspend fun stop() = withContext(Dispatchers.IO) {
        try {
            runner?.stop()
            runner = null
            state = State.Stopped
            Log.i(TAG, "sing-box stopped")
            LogCollector.i(TAG, "sing-box engine stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping sing-box", e)
            LogCollector.e(TAG, "Error stopping sing-box: ${e.message}")
        }
    }
}
