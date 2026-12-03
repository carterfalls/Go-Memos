package io.github.carterfalls.gomemos.sync

import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Rebuilds a phone copy between two real TEST Memos servers, both EMPTY at the start:
 * MEMOS_REBUILD_FROM (the current phone server, Memos 0.31+) and MEMOS_REBUILD_TO (the target version,
 * e.g. 0.30.0 for a downgrade, or the same version). Never point these at a real server.
 */
class RebuildTest {
    @Test
    fun `rebuild the phone copy on another Memos version`() {
        val fromUrl = System.getenv("MEMOS_REBUILD_FROM"); val toUrl = System.getenv("MEMOS_REBUILD_TO")
        assumeTrue(fromUrl != null && toUrl != null, "MEMOS_REBUILD_FROM / MEMOS_REBUILD_TO not set")
        val me = "alice"

        // The current phone copy: own memos of every kind, plus a Space with another member's memo.
        val pw = "pw-" + MirrorSync.newId()
        HttpMemosApi.createFirstUser(fromUrl!!, me, pw)
        val from = HttpMemosApi(fromUrl, HttpMemosApi.createDeviceToken(fromUrl, me, pw))
        from.setContentLengthLimit(1024 * 1024)
        from.createMemo("plain", "plain memo #tag", "PRIVATE", false, "2021-03-04T05:06:07Z")
        from.createMemo("pinned", "pinned memo", "PROTECTED", false, "2022-01-01T00:00:00Z"); from.updateMemo("pinned", MemoPatch(pinned = true))
        from.createMemo("archived", "archived memo", "PUBLIC", false, "2022-02-02T00:00:00Z"); from.updateMemo("archived", MemoPatch(state = "ARCHIVED"))
        val long = "long memo\n" + "x".repeat(20_000)
        from.createMemo("long", long, "PRIVATE", false, "2023-01-01T00:00:00Z")
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC")
        val img = AttachmentRef("img-1", "dot.png", "image/png")
        from.createAttachment(img, png)
        from.createMemo("photo", "photo ![](/file/attachments/img-1/dot.png)", "PRIVATE", false, "2024-01-01T00:00:00Z", listOf("img-1"))
        from.createUser("bob", "bob-pass-123")
        val bob = HttpMemosApi(fromUrl, HttpMemosApi.createDeviceToken(fromUrl, "bob", "bob-pass-123"))
        from.createSpace(SpaceInfo("team", "Team", "shared"))
        from.inviteToSpace("team", "bob", "USER"); bob.acceptSpaceInvitation("team", "bob")
        from.createMemo("mine-in-space", "my space memo", "SPACE", false, "2024-02-02T00:00:00Z", space = "spaces/team")
        bob.createMemo("bobs-memo", "bob's space memo", "SPACE", false, "2024-03-03T00:00:00Z", space = "spaces/team")

        // The new, empty server running the target version: same first user, as the app does.
        val pw2 = "pw-" + MirrorSync.newId()
        HttpMemosApi.createFirstUser(toUrl!!, me, pw2)
        val toToken = HttpMemosApi.createDeviceToken(toUrl, me, pw2)
        val saved = mutableMapOf<String, String>()
        val accounts = PhoneAccounts(toUrl, me, toToken, object : PhoneAccounts.TokenStore {
            override fun get(key: String) = saved[key]; override fun put(key: String, token: String) { saved[key] = token }
        }) { "pw-" + MirrorSync.newId() }
        val to = HttpMemosApi(toUrl, toToken)
        val spaces = to.supportsSpaces()
        println("rebuild ${memosVersion(fromUrl)} -> ${memosVersion(toUrl)} (Spaces: $spaces)")

        val rebuild = PhoneRebuild(from, me, spaces)
        val plan = rebuild.plan()
        assertEquals(PhoneRebuild.Plan(7, 1, if (spaces) 0 else 1), plan)
        val result = rebuild.run(accounts, "ADMIN", 1024 * 1024, BaselineStore(JdbcSqlDb("jdbc:sqlite::memory:")))
        println("copied ${result.copied}, left out ${result.leftOut}, spaces ${result.spaces}")

        for (id in listOf("plain", "pinned", "archived", "long", "photo")) {
            val a = from.getMemo(id)!!; val b = assertNotNull(to.getMemo(id), id)
            assertEquals(listOf(a.content, a.pinned, a.state, a.visibility, a.createTime), listOf(b.content, b.pinned, b.state, b.visibility, b.createTime), id)
        }
        assertTrue(to.downloadAttachment(to.getMemo("photo")!!.attachments.single()).contentEquals(png))
        assertEquals("users/$me", to.getMemo("plain")!!.creator)
        val mine = assertNotNull(to.getMemo("mine-in-space"))
        if (spaces) {
            assertEquals(setOf("spaces/team"), result.spaces); assertEquals(emptySet(), result.leftOut)
            assertEquals("spaces/team" to "SPACE", mine.space to mine.visibility)
            val b = assertNotNull(to.getMemo("bobs-memo")); assertEquals("users/bob", b.creator); assertEquals("spaces/team", b.space)
            assertEquals(from.listSpaceMembers("team"), to.listSpaceMembers("team"))
        } else {
            // No Spaces in the target version: own Space memos become private memos, other members' are left out.
            assertEquals("PRIVATE", mine.visibility); assertEquals(setOf("bobs-memo"), result.leftOut)
            assertEquals(setOf("mine-in-space"), result.madePrivate)
            assertNull(to.getMemo("bobs-memo"))
        }
        assertEquals(7 - result.leftOut.size, result.copied)
        // The source was not changed.
        assertEquals(plan, rebuild.plan())
    }
}
