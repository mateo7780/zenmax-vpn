package com.zenmax.vpn.ui

import com.zenmax.vpn.data.Server
import org.junit.Assert.assertEquals
import org.junit.Test

class ServerPresentationTest {

    @Test
    fun `uses a normal subscription name unchanged`() {
        assertEquals("Berlin • 01", server(name = " Berlin • 01 ").displayName())
    }

    @Test
    fun `uses the address when a name is blank`() {
        assertEquals("vpn.example:443", server(name = " ").displayName())
    }

    @Test
    fun `repairs an encoded URI fragment when the stored name is garbled`() {
        val result = server(
            name = "broken&name",
            rawUri = "vless://id@vpn.example:443#Tehran%20Node",
        ).displayName()

        assertEquals("Tehran Node", result)
    }

    @Test
    fun `decodes a base64 encoded URI fragment`() {
        val result = server(
            name = "U2VydmVyTmFtZVdpdGhvdXRTcGFjZXM=",
            rawUri = "vmess://payload#U2VydmVyIDAx",
        ).displayName()

        assertEquals("Server 01", result)
    }

    private fun server(name: String, rawUri: String = ""): Server = Server(
        protocol = Server.PROTOCOL_VLESS,
        name = name,
        host = "vpn.example",
        port = 443,
        rawUri = rawUri,
    )
}
