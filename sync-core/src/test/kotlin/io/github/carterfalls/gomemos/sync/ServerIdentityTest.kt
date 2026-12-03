package io.github.carterfalls.gomemos.sync

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerIdentityTest {
    @Test
    fun `plain http only to private and tailscale addresses`() {
        listOf("http://100.101.102.103:5230", "http://192.168.1.20:5230", "http://10.0.0.2", "http://server-7.example.ts.net:5230",
            "https://memos.example.com").forEach { assertTrue(ServerIdentity.isAllowedUrl(it), it) }
        listOf("http://memos.example.com", "http://8.8.8.8:5230", "http://100.200.1.1", "ftp://x", "not a url")
            .forEach { assertFalse(ServerIdentity.isAllowedUrl(it), it) }
    }
}
