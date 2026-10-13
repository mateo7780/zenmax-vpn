package com.zenmax.vpn.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Unified server entity covering all supported protocols:
 * vless, vmess, trojan, shadowsocks (SIP002/SIP022), hysteria2 (hy2), tuic.
 *
 * Protocol-specific fields are nullable and populated only when relevant.
 * [rawUri] stores the original share link for re-export / debugging.
 */
@Entity(
    tableName = "servers",
    foreignKeys = [
        ForeignKey(
            entity = Profile::class,
            parentColumns = ["id"],
            childColumns = ["profileId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("profileId"),
        Index("protocol"),
        Index("latencyMs")
    ]
)
data class Server(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    /** FK to [Profile.id]; 0 = manually added / not from subscription. */
    val profileId: Long = 0,

    /** Supported protocol identifier. */
    val protocol: String, // vless | vmess | trojan | ss | hysteria2 | hy2 | tuic

    /** User-visible name (remark / fragment / ps). */
    val name: String,

    /** Server hostname or IP. */
    val host: String,

    /** Server port. */
    val port: Int,

    // ── Common auth ──────────────────────────────────────────────
    /** UUID for vless/vmess/tuic or password for trojan/ss/hy2. */
    val uuid: String? = null,
    /** Password field (trojan / ss / tuic second part). */
    val password: String? = null,
    /** Shadowsocks encryption method (e.g. aes-256-gcm, 2022-blake3-aes-128-gcm). */
    val method: String? = null,

    // ── Transport / TLS ──────────────────────────────────────────
    /** Network type: tcp, ws, h2, grpc, quic, kcp, etc. */
    val network: String? = null,
    /** Header type (none / http). */
    val headerType: String? = null,
    /** Host header / SNI. */
    val sni: String? = null,
    /** Host for ws/h2 (http host). */
    val hostHeader: String? = null,
    /** Path for ws/h2/grpc. */
    val path: String? = null,
    /** TLS / reality / none. */
    val security: String? = null,
    /** ALPN list (e.g. h2,http/1.1). */
    val alpn: String? = null,
    /** uTLS fingerprint (chrome, firefox, etc.). */
    val fingerprint: String? = null,

    // ── VLESS / Reality ──────────────────────────────────────────
    /** Reality public key. */
    val publicKey: String? = null,
    /** Reality short ID. */
    val shortId: String? = null,
    /** Reality spiderX. */
    val spiderX: String? = null,
    /** Flow (xtls-rprx-vision etc.). */
    val flow: String? = null,
    /** Encryption field (none for VLESS). */
    val encryption: String? = null,

    // ── VMess specifics ──────────────────────────────────────────
    /** VMess alterId. */
    val alterId: Int = 0,

    // ── Shadowsocks specifics ────────────────────────────────────
    /** SS plugin name (e.g. obfs-local). */
    val plugin: String? = null,
    /** SS plugin options (raw query value). */
    val pluginOpts: String? = null,

    // ── Hysteria2 specifics ──────────────────────────────────────
    /** Hysteria2 obfs type. */
    val obfs: String? = null,
    /** Hysteria2 obfs password. */
    val obfsPassword: String? = null,
    /** Whether to skip cert verification. */
    val insecure: Boolean = false,
    /** PinSHA256 for Hysteria2. */
    val pinSHA256: String? = null,

    // ── TUIC specifics ───────────────────────────────────────────
    /** TUIC congestion controller (cubic, bbr, new_reno). */
    val congestionControl: String? = null,
    /** TUIC udp relay mode (native, quic). */
    val udpRelayMode: String? = null,
    /** TUIC allow_insecure / disable_sni. */
    val allowInsecure: Boolean = false,
    /** TUIC / Hysteria ALPN override. */
    val alpnOverride: String? = null,

    // ── Meta ─────────────────────────────────────────────────────
    /** Original share URI as received. */
    val rawUri: String = "",
    /** Last measured latency in ms — NULLABLE states (Sec A):
     *  null = untested (blank cell, sorts last, never alive);
     *  -1 = dead (`failed`, red); -2 = timeout (`timeout`, gray);
     *  >0 = milliseconds. Zero is never written (dead writers emit -1). */
    val latencyMs: Int? = null,
    /** Epoch millis of last latency test. */
    val latencyTestedAt: Long = 0L,
    /** Whether this server is currently selected. */
    val isSelected: Boolean = false,

    // ── Live probe status (filled by ProbeCoreRunner via Repository) ─────────
    /** Last real probe source: "core" | "cold" | "" (never probed). */
    val lastProbeSource: String = "",
    /** In-flight test marker — set true while a probe is running. */
    val isTesting: Boolean = false,
    /** Whether the latency result is fresh (within probeMaxAgeMs). */
    val latencyDirty: Boolean = true,
    // ── Success rate (persistent across re-probes) ──────────────────
    /** Total scored runs (probe + verify + proof). */
    val probeRuns: Int = 0,
    /** Healthy runs (latency>0 or proof bytes>0 or verify pass). */
    val probeWins: Int = 0,
    /** Epoch millis of last win — tie-breaker for equal rates. */
    val lastWinAt: Long = 0L,
) {
    companion object {
        const val PROTOCOL_VLESS = "vless"
        const val PROTOCOL_VMESS = "vmess"
        const val PROTOCOL_TROJAN = "trojan"
        const val PROTOCOL_SS = "ss"
        const val PROTOCOL_HYSTERIA2 = "hysteria2"
        const val PROTOCOL_HY2 = "hy2"
        const val PROTOCOL_TUIC = "tuic"

        val ALL_PROTOCOLS = setOf(
            PROTOCOL_VLESS, PROTOCOL_VMESS, PROTOCOL_TROJAN,
            PROTOCOL_SS, PROTOCOL_HYSTERIA2, PROTOCOL_HY2, PROTOCOL_TUIC
        )
    }

    /** Normalized protocol (maps `hy2` → `hysteria2`). */
    val normalizedProtocol: String
        get() = if (protocol == PROTOCOL_HY2) PROTOCOL_HYSTERIA2 else protocol

    /** Display address `host:port`. */
    val address: String get() = "$host:$port"
}
