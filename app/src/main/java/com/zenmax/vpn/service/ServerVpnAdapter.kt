package com.zenmax.vpn.service

import com.zenmax.vpn.data.Server

/** Converts persisted subscription data into the engine's connection model. */
fun Server.toVpnServer(): SingBoxManager.VpnServer {
    val protocol = normalizedProtocol.toSingBoxProtocol()
    val normalizedSecurity = security?.lowercase().orEmpty()
    val usesTls = normalizedSecurity == "tls" || normalizedSecurity == "reality" ||
        publicKey?.isNotEmpty() == true ||
        protocol == SingBoxManager.Protocol.TROJAN ||
        protocol == SingBoxManager.Protocol.HYSTERIA2 ||
        protocol == SingBoxManager.Protocol.TUIC

    return SingBoxManager.VpnServer(
        name = name,
        address = host,
        port = port,
        protocol = protocol,
        uuid = uuid.orEmpty(),
        password = password.orEmpty(),
        method = method.orEmpty(),
        network = network ?: "tcp",
        headerType = headerType.orEmpty(),
        hostHeader = hostHeader.orEmpty(),
        path = path.orEmpty(),
        tls = usesTls,
        sni = sni ?: hostHeader.orEmpty(),
        insecure = insecure || allowInsecure,
        alpn = alpnOverride ?: alpn.orEmpty(),
        fingerprint = fingerprint.orEmpty(),
        publicKey = publicKey.orEmpty(),
        shortId = shortId.orEmpty(),
        flow = flow.orEmpty(),
        alterId = alterId,
        security = method?.takeIf {
            protocol == SingBoxManager.Protocol.VMESS && it.isNotEmpty()
        } ?: "auto",
        obfs = obfs.orEmpty(),
        obfsPassword = obfsPassword.orEmpty(),
        congestionControl = congestionControl.orEmpty(),
        udpRelayMode = udpRelayMode.orEmpty(),
    )
}

internal fun String.toSingBoxProtocol(): SingBoxManager.Protocol = when (lowercase()) {
    "vless" -> SingBoxManager.Protocol.VLESS
    "vmess" -> SingBoxManager.Protocol.VMESS
    "trojan" -> SingBoxManager.Protocol.TROJAN
    "ss", "shadowsocks" -> SingBoxManager.Protocol.SHADOWSOCKS
    "hysteria2", "hy2" -> SingBoxManager.Protocol.HYSTERIA2
    "tuic" -> SingBoxManager.Protocol.TUIC
    "wireguard", "wg" -> SingBoxManager.Protocol.WIREGUARD
    else -> SingBoxManager.Protocol.VMESS
}
