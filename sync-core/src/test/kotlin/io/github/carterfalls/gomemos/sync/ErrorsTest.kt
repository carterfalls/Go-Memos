package io.github.carterfalls.gomemos.sync

import kotlin.test.Test
import kotlin.test.assertEquals

class ErrorsTest {
    @Test fun `server refusals read as sentences with the server's reason`() {
        assertEquals("Not found on the server (user not found)", describeRefusal(404, """{"code":5, "message":"user not found", "details":[]}"""))
        assertEquals("Not allowed by the server (permission denied)", describeRefusal(403, """{"code":7,"message":"permission denied"}"""))
        assertEquals("The server refused it as invalid (content too long)", describeRefusal(400, """{"code":3,"message":"content too long"}"""))
        assertEquals("The server refused it (HTTP 418)", describeRefusal(418, "<html>teapot</html>"))
        assertEquals("Already exists on the server (plain text reason)", describeRefusal(409, "plain text reason"))
    }
}
