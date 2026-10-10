package com.zenmax.vpn.service

import com.zenmax.vpn.data.Server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerVpnAdapterTest {

    @Test
    fun `connection and probe share the complete server mapping`() {
        val server = Server(
            protocol = Server.PROTOCOL_VLESS,
            name = "Reality node",
            host = "vpn.example",
            port = 443,
            uuid = "client-id",
            security = "reality",
            hostHeader = "edge.example",
            publicKey = "public-key",
            insecure = true,
        )

        val connection = server.toVpnServer()
        val probe = ProbeCoreRunner.ProbeTarget.fromServer(server).toVpnServer()

        assertEquals(connection, probe)
        assertEquals(SingBoxManager.Protocol.VLESS, connection.protocol)
        assertTrue(connection.tls)
        assertEquals("edge.example", connection.sni)
        assertTrue(connection.insecure)
    }
}
