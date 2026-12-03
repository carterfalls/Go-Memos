package io.github.carterfalls.gomemos.sync

import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Real HTTP against TEST Memos servers only: MEMOS_TEST_* is the "server", MEMOS_PHONE_* an empty
 * server standing in for the phone's own server. Never point these at production.
 */
class ContractTest {
    private val url = System.getenv("MEMOS_TEST_URL")
    private val token = System.getenv("MEMOS_TEST_TOKEN")

    @Test
    fun `password sign-in creates a working device token`() {
        val user = System.getenv("MEMOS_TEST_USER"); val pass = System.getenv("MEMOS_TEST_PASSWORD")
        assumeTrue(url != null && user != null && pass != null, "MEMOS_TEST_USER / MEMOS_TEST_PASSWORD not set")
        assertIs<AuthException>(runCatching { HttpMemosApi.createDeviceToken(url, user, "wrong-password") }.exceptionOrNull())
        val deviceToken = HttpMemosApi.createDeviceToken(url, user, pass)
        assertEquals("users/$user", HttpMemosApi(url, deviceToken).currentUser())
    }

    @Test
    fun `mirror a real server into a second real server and back`() {
        val phoneUrl = System.getenv("MEMOS_PHONE_URL")
        assumeTrue(url != null && token != null && phoneUrl != null, "MEMOS_TEST_* / MEMOS_PHONE_URL not set")
        val server = HttpMemosApi(url, token)
        val owner = server.currentUser()
        val username = owner.removePrefix("users/")
        // Set up the stand-in phone server exactly as the app does: first account, token, no sign-ups.
        val phonePassword = "phone-" + MirrorSync.newId()
        runCatching { HttpMemosApi.createFirstUser(phoneUrl, username, phonePassword) }
        val phoneToken = System.getenv("MEMOS_PHONE_TOKEN") ?: HttpMemosApi.createDeviceToken(phoneUrl, username, phonePassword)
        val phone = HttpMemosApi(phoneUrl, phoneToken)
        phone.disallowRegistration()
        phone.setContentLengthLimit(1024 * 1024) // as the app does: the server may hold memos longer than a new server's 8 KB
        val phoneOwner = phone.currentUser()
        // Phone accounts exactly as the app manages them: same server role as on the server, stand-ins for members.
        val saved = mutableMapOf<String, String>()
        val accounts = PhoneAccounts(phoneUrl, username, phoneToken, object : PhoneAccounts.TokenStore {
            override fun get(key: String) = saved[key]; override fun put(key: String, token: String) { saved[key] = token }
        }) { "pw-" + MirrorSync.newId() }
        val serverRole = System.getenv("MEMOS_TEST_SERVER_ROLE") ?: server.currentRole()
        accounts.alignRole(serverRole)
        assertEquals(serverRole, phone.currentRole())
        fun phoneAs(name: String): HttpMemosApi = accounts.forUser(name)
        val spaces = SpaceMirror(server, username) { phoneAs(it) }.sync()
        println("spaces mirrored: ${spaces.spaces} failures=${spaces.failures}")
        val sync = MirrorSync(phone, phoneOwner, server, owner, BaselineStore(JdbcSqlDb("jdbc:sqlite::memory:")),
            spaces = spaces.spaces, phoneAs = { phoneAs(it.removePrefix("users/")) })

        var t = System.nanoTime()
        val first = sync.fullSync()
        println("first sync: ${first.serverTotal} memos, ${first.toPhone} copied to phone in %.1f s".format((System.nanoTime() - t) / 1e9))
        t = System.nanoTime()
        val again = sync.fullSync()
        println("no-change sync: %.1f s, writes=${again.toPhone + again.toServer} ${again.changed}".format((System.nanoTime() - t) / 1e9))
        again.changed.forEach { println("  server=${server.getMemo(it)}\n  phone=${phone.getMemo(it)}") }
        assertEquals(0, again.toPhone + again.toServer)
        assertEquals(emptyMap(), first.failures)
        System.getenv("MEMOS_TEST_PINNED")?.split(",")?.forEach { pinnedId ->
            // Regression: Memos ignores "pinned" on create; pins must survive on both servers.
            assertTrue(server.getMemo(pinnedId)!!.pinned, "server lost the pin on $pinnedId")
            assertTrue(phone.getMemo(pinnedId)!!.pinned, "phone copy of $pinnedId is not pinned")
        }
        System.getenv("MEMOS_TEST_IMAGE_MEMO")?.let { img ->
            // The case a user reported: a memo whose text shows an attached image.
            val src = server.getMemo(img)!!; val dst = assertNotNull(phone.getMemo(img))
            assertEquals(src.content, dst.content); assertEquals(src.attachments.map { it.id }, dst.attachments.map { it.id })
            val a = src.attachments.first()
            assertTrue(server.downloadAttachment(a).contentEquals(phone.downloadAttachment(a)))
        }
                System.getenv("MEMOS_TEST_LONG_MEMO")?.let { long -> assertEquals(server.getMemo(long)!!.content, phone.getMemo(long)?.content) }
        assertEquals(first.serverTotal, again.phoneTotal)

        System.getenv("MEMOS_TEST_SPACE_MEMBER")?.let { member ->
            val (memberName, memberPassword) = member.split(":", limit = 2)
            assertEquals(emptyMap(), spaces.failures)
            assertEquals(server.listSpaceMembers("family"), phone.listSpaceMembers("family")) // same members and roles
            assertEquals(server.listSpaceMembers("lab"), phoneAs(memberName).listSpaceMembers("lab"))
            assertEquals(server.listSpaces().map { it.id to it.title }.toSet(), phone.listSpaces().map { it.id to it.title }.toSet())
            val shared = assertNotNull(phone.getMemo("member-family-memo"))
            assertEquals("users/$memberName", shared.creator); assertEquals("spaces/family", shared.space)
            // Memos lets only a memo's author or a server admin change it (being a Space admin is not enough).
            // The phone copies the user's server role, so it allows exactly what the server allows.
            val edit = runCatching { phone.updateMemo("member-family-memo", MemoPatch(content = "family note, edited on the phone")) }.exceptionOrNull()
            if (serverRole == "ADMIN") {
                assertNull(edit)
                sync.pushPhoneChanges()
                assertEquals("family note, edited on the phone", server.getMemo("member-family-memo")!!.content)
                assertEquals("users/$memberName", server.getMemo("member-family-memo")!!.creator)
            } else assertIs<ApiException>(edit)
            // The member edits on the server: arrives on the phone.
            val memberToken = HttpMemosApi.createDeviceToken(url, memberName, memberPassword, "contract")
            HttpMemosApi(url, memberToken).updateMemo("lab-note", MemoPatch(content = "lab note, updated by the member"))
            sync.fullSync()
            assertEquals("lab note, updated by the member", phone.getMemo("lab-note")!!.content)
            val phoneResult = runCatching { phone.updateMemo("lab-note", MemoPatch(content = "lab note, updated by the member")) }.exceptionOrNull()
            if (serverRole == "USER") assertIs<ApiException>(phoneResult) else assertNull(phoneResult)
            // A new memo of the user's own, placed in a Space on the phone, arrives in that Space.
            val inSpace = "space-" + MirrorSync.newId().take(20)
            phone.createMemo(inSpace, "my memo for the family space", "SPACE", false, "2026-11-26T12:00:00Z", space = "spaces/family")
            sync.pushPhoneChanges()
            assertEquals("spaces/family", server.getMemo(inSpace)!!.space)
            server.deleteMemo(inSpace); sync.fullSync()
        }

        // Phone -> server, fast path.
        val created = phone.createMemo("phone-" + MirrorSync.newId().take(20), "contract: written on the phone #contract", "PRIVATE", false, "2026-11-26T10:00:00Z")
        val id = (created as CreateResult.Created).memo.id
        assertEquals(1, sync.pendingPhoneChanges())
        sync.pushPhoneChanges()
        assertEquals("2026-11-26T10:00:00Z", assertNotNull(server.getMemo(id)).createTime)

        // A photo attached on the phone reaches the server with the same ID and bytes.
        val photo = AttachmentRef("phone-photo-" + MirrorSync.newId().take(12), "phone.png", "image/png")
        val bytes = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC")
        phone.createAttachment(photo, bytes)
        phone.setMemoAttachments(id, listOf(photo.id))
        phone.updateMemo(id, MemoPatch(content = "contract: written on the phone ![](/file/attachments/${photo.id}/phone.png)"))
        sync.pushPhoneChanges()
        assertEquals(listOf(photo.id), server.getMemo(id)!!.attachments.map { it.id })
        assertTrue(bytes.contentEquals(server.downloadAttachment(photo)))

        // server -> phone (pin without update-time change, like other API clients), and archive.
        server.updateMemo(id, MemoPatch(pinned = true))
        sync.fullSync()
        assertTrue(phone.getMemo(id)!!.pinned)

        // Both edited: conflict copy on both servers, nothing lost.
        phone.updateMemo(id, MemoPatch(content = "phone text"))
        server.updateMemo(id, MemoPatch(content = "web text"))
        assertEquals(1, sync.fullSync().conflicts)
        assertEquals("web text", phone.getMemo(id)!!.content)
        val copyId = "conflict-" + java.security.MessageDigest.getInstance("SHA-256").digest((id + "\u0000phone text").toByteArray())
            .joinToString("") { "%02x".format(it) }.take(26)
        assertTrue(server.getMemo(copyId)!!.content.startsWith("phone text")); assertNotNull(phone.getMemo(copyId))

        // Deleted on the server but edited on the phone: restored under the same ID.
        server.deleteMemo(copyId)
        phone.updateMemo(copyId, MemoPatch(content = "phone text, edited again"))
        sync.fullSync()
        assertEquals("phone text, edited again", server.getMemo(copyId)?.content)

        // Deletes travel both ways.
        phone.deleteMemo(copyId); sync.pushPhoneChanges(); assertNull(server.getMemo(copyId))
        server.deleteMemo(id); sync.fullSync(); assertNull(phone.getMemo(id))
        assertEquals(0, sync.fullSync().let { it.toPhone + it.toServer })
    }
}
