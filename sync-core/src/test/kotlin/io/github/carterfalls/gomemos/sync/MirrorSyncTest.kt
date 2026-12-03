package io.github.carterfalls.gomemos.sync

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MirrorSyncTest {
    private lateinit var clock: MutableClock
    private lateinit var phone: FakeMemosApi
    private lateinit var server: FakeMemosApi
    private lateinit var store: BaselineStore
    private lateinit var sync: MirrorSync

    @BeforeTest
    fun setUp() {
        clock = MutableClock()
        phone = FakeMemosApi(clock).apply { currentUser = "users/me" }
        server = FakeMemosApi(clock).apply { currentUser = "users/me" }
        store = BaselineStore(JdbcSqlDb("jdbc:sqlite::memory:"))
        sync = MirrorSync(phone, "users/me", server, "users/me", store, parallelism = 3)
    }

    private fun full() = sync.fullSync()
    private fun same(id: String) = assertEquals(server.memos.getValue(id).fields(), phone.memos.getValue(id).fields(), id)

    @Test fun `first sync copies every memo with the same ID, times, pins and archive state`() {
        repeat(25) { server.seed("n$it", "memo $it", create = "2021-03-${(it + 1).toString().padStart(2, '0')}T08:00:00Z") }
        server.seed("pin", "pinned", pinned = true); server.seed("arch", "archived", state = "ARCHIVED")
        val r = full()
        assertEquals(27, r.toPhone); assertEquals(27, phone.memos.size)
        server.memos.keys.forEach(::same)
        assertEquals("2021-03-05T08:00:00Z", phone.memos.getValue("n4").createTime)
        assertEquals(SyncReport(serverTotal = 27, phoneTotal = 27), full()) // nothing to do the second time
    }

    @Test fun `memo created on the phone reaches the server with its ID and time`() {
        phone.seed("p1", "written on the phone", create = "2026-11-26T09:30:00Z")
        full()
        same("p1"); assertEquals("2026-11-26T09:30:00Z", server.memos.getValue("p1").createTime)
    }

    @Test fun `edits travel both ways, including pins that do not change the update time`() {
        server.seed("a", "v1"); server.seed("b", "v1"); full()
        phone.editElsewhere("a", content = "edited on phone")
        server.editElsewhere("b", pinned = true) // pin from another client: no update time change
        val r = full()
        assertEquals("edited on phone", server.memos.getValue("a").content); assertTrue(phone.memos.getValue("b").pinned)
        assertEquals(1, r.toServer); assertEquals(1, r.toPhone)
    }

    @Test fun `pin on the phone and text on the server are merged`() {
        server.seed("x", "original"); full()
        phone.editElsewhere("x", pinned = true)
        server.editElsewhere("x", content = "edited on web", bumpTime = true)
        full()
        same("x"); assertEquals("edited on web", phone.memos.getValue("x").content); assertTrue(server.memos.getValue("x").pinned)
    }

    @Test fun `text changed on both sides keeps both versions without duplicates`() {
        server.seed("x", "original"); full()
        phone.editElsewhere("x", content = "phone version")
        server.editElsewhere("x", content = "web version")
        assertEquals(1, full().conflicts)
        same("x"); assertEquals("web version", server.memos.getValue("x").content)
        val copies = server.memos.values.filter { it.content.startsWith("phone version") }
        assertEquals(1, copies.size); assertTrue("#conflict" in copies.single().content)
        same(copies.single().id)
        assertEquals(0, full().conflicts) // stable afterwards
    }

    @Test fun `interrupted conflict handling does not create a second copy`() {
        server.seed("x", "original"); full()
        phone.editElsewhere("x", content = "phone version"); server.editElsewhere("x", content = "web version")
        var failed = false
        val flaky = object : MemosApi by phone {
            override fun updateMemo(id: String, patch: MemoPatch): ServerMemo {
                if (!failed && id == "x") { failed = true; throw NetworkException("dropped") }
                return phone.updateMemo(id, patch)
            }
        }
        assertFailsWith<NetworkException> { MirrorSync(flaky, "users/me", server, "users/me", store).fullSync() }
        full()
        assertEquals(1, server.memos.values.count { it.content.startsWith("phone version") })
        same("x")
    }

    @Test fun `deletes travel both ways when the other side is unchanged`() {
        server.seed("a", "a"); server.seed("b", "b"); full()
        phone.memos.remove("a"); server.memos.remove("b")
        full()
        assertNull(server.memos["a"]); assertNull(phone.memos["b"]); assertNull(store.get("a")); assertNull(store.get("b"))
    }

    @Test fun `a delete never wins over an edit on the other side`() {
        server.seed("a", "a"); server.seed("b", "b"); full()
        phone.memos.remove("a"); server.editElsewhere("a", content = "a edited on web")
        server.memos.remove("b"); phone.editElsewhere("b", content = "b edited on phone")
        full()
        assertEquals("a edited on web", phone.memos.getValue("a").content)
        assertEquals("b edited on phone", server.memos.getValue("b").content)
    }

    @Test fun `fast push sends phone edits without listing the server`() {
        repeat(5) { server.seed("m$it", "memo $it") }; full()
        phone.editElsewhere("m2", content = "quick edit"); phone.seed("new", "new on phone"); phone.memos.remove("m4")
        assertEquals(3, sync.pendingPhoneChanges())
        var listed = false
        val watching = object : MemosApi by server {
            override fun listMemos(state: String, pageToken: String, pageSize: Int, creator: String?, space: String?): MemoPage { listed = true; return server.listMemos(state, pageToken, pageSize, creator, space) }
        }
        MirrorSync(phone, "users/me", watching, "users/me", store).pushPhoneChanges()
        assertTrue(!listed)
        assertEquals("quick edit", server.memos.getValue("m2").content); assertNotNull(server.memos["new"]); assertNull(server.memos["m4"])
        assertEquals(0, sync.pendingPhoneChanges())
    }

    @Test fun `offline keeps phone changes and counts them`() {
        server.seed("a", "a"); full()
        server.offline = true
        phone.editElsewhere("a", content = "offline edit"); phone.seed("o", "offline memo")
        assertFailsWith<NetworkException> { full() }
        assertEquals(2, sync.pendingPhoneChanges())
        server.offline = false
        full()
        assertEquals("offline edit", server.memos.getValue("a").content); assertNotNull(server.memos["o"])
    }

    @Test fun `other accounts' memos are never copied`() {
        server.seed("mine", "mine")
        server.seed("bot", "bot public", creator = "users/sam", visibility = "PUBLIC")
        full()
        assertEquals(setOf("mine"), phone.memos.keys)
    }

    @Test fun `space memos show as private on the phone without bouncing back`() {
        server.seed("s", "in a space", visibility = "SPACE"); full()
        assertEquals("PRIVATE", phone.memos.getValue("s").visibility)
        phone.editElsewhere("s", content = "edited on phone")
        full()
        assertEquals("SPACE", server.memos.getValue("s").visibility); assertEquals("edited on phone", server.memos.getValue("s").content)
        assertEquals(SyncReport(serverTotal = 1, phoneTotal = 1), full())
    }

    @Test fun `an edit made during the sync is not overwritten`() {
        server.seed("x", "v0"); full()
        server.editElsewhere("x", content = "from web")
        val racing = object : MemosApi by phone {
            var raced = false
            override fun getMemo(id: String): ServerMemo? {
                if (!raced && id == "x") { raced = true; phone.editElsewhere("x", content = "typed meanwhile") }
                return phone.getMemo(id)
            }
        }
        val r = MirrorSync(racing, "users/me", server, "users/me", store).fullSync()
        assertEquals(1, r.skipped); assertEquals("typed meanwhile", phone.memos.getValue("x").content)
        full() // now a real both-sides edit: kept as a conflict copy
        assertEquals("from web", phone.memos.getValue("x").content)
        assertEquals(1, server.memos.values.count { it.content.startsWith("typed meanwhile") })
    }

    @Test fun `a memo the phone refuses is reported and does not stop the rest`() {
        repeat(10) { server.seed("m$it", "memo $it") }
        server.seed("huge", "x".repeat(20_000))
        val picky = object : MemosApi by phone {
            override fun createMemo(id: String, content: String, visibility: String, pinned: Boolean, createTime: String,
                                    attachmentIds: List<String>, space: String?): CreateResult {
                if (content.length > 8192) throw ApiException(400, "content too long (max 8192 characters)")
                return phone.createMemo(id, content, visibility, pinned, createTime, attachmentIds, space)
            }
        }
        val r = MirrorSync(picky, "users/me", server, "users/me", store).fullSync()
        assertEquals(10, phone.memos.size)
        assertEquals(setOf("huge"), r.failures.keys); assertTrue("too long" in r.failures.getValue("huge"))
        assertEquals(1, full().toPhone) // retried and copied once the phone accepts it
        same("huge")
    }

    @Test fun `memos with images copy to the phone with their files (reported by a user)`() {
        server.seedFile("img1", "photo.jpg", byteArrayOf(1, 2, 3))
        server.seed("photo", "my photo ![](/file/attachments/img1/photo.jpg)"); server.attach("photo", "img1")
        server.seedFile("doc", "notes.pdf", byteArrayOf(9), type = "application/pdf")
        server.seed("withdoc", "see file"); server.attach("withdoc", "doc")
        val r = full()
        assertEquals(emptyMap(), r.failures)
        same("photo"); same("withdoc")
        assertTrue(phone.files.getValue("img1").second!!.contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals(SyncReport(serverTotal = 2, phoneTotal = 2), full())
    }

    @Test fun `a photo added on the phone reaches the server`() {
        server.seed("m", "plain"); full()
        phone.seedFile("pic", "pic.png", byteArrayOf(7, 7))
        phone.attach("m", "pic")
        phone.editElsewhere("m", content = "plain ![](/file/attachments/pic/pic.png)")
        full()
        same("m"); assertTrue(server.files.getValue("pic").second!!.contentEquals(byteArrayOf(7, 7)))
    }

    @Test fun `files added on both sides are all kept, and removals travel`() {
        server.seed("m", "text"); full()
        server.seedFile("a"); server.attach("m", "a")
        phone.seedFile("b"); phone.attach("m", "b")
        full()
        assertEquals(listOf("a", "b"), server.memos.getValue("m").fields().attachments); same("m")
        server.attach("m", "b") // removed "a" on the web
        full()
        assertEquals(listOf("b"), phone.memos.getValue("m").fields().attachments)
    }

    @Test fun `memos synced by the previous version get their files on the next sync`() {
        server.seedFile("doc", "f.pdf", byteArrayOf(5), type = "application/pdf")
        server.seed("m", "has a file"); server.attach("m", "doc")
        phone.seed("m", "has a file") // copied without files by 1.0.0
        store.put("m", Fields("has a file", false, "NORMAL", "PRIVATE")) // old baseline, no attachments column value
        full()
        same("m")
    }

    @Test fun `memos in a mirrored Space sync for every member, under their own authors`() {
        val sam = FakeMemosApi(clock).apply { currentUser = "users/sam" }
        // On the phone, Sam's stand-in writes into the same store as the phone server.
        val phoneSam = object : MemosApi by phone {
            override fun createMemo(id: String, content: String, visibility: String, pinned: Boolean, createTime: String,
                                    attachmentIds: List<String>, space: String?) =
                phone.createMemo(id, content, visibility, pinned, createTime, attachmentIds, space).also {
                    phone.memos[id] = phone.memos.getValue(id).copy(creator = "users/sam")
                }
        }
        val spaced = MirrorSync(phone, "users/me", server, "users/me", store, spaces = setOf("spaces/family"),
            phoneAs = { if (it == "users/sam") phoneSam else phone })
        server.seed("e1", "Sam in family", creator = "users/sam", visibility = "SPACE", space = "spaces/family")
        server.seed("m1", "mine in family", visibility = "SPACE", space = "spaces/family")
        server.seed("other", "Sam elsewhere", creator = "users/sam", visibility = "PROTECTED")
        spaced.fullSync()
        assertEquals(setOf("e1", "m1"), phone.memos.keys)
        assertEquals("users/sam", phone.memos.getValue("e1").creator); assertEquals("spaces/family", phone.memos.getValue("e1").space)
        assertEquals("SPACE", phone.memos.getValue("e1").visibility)
        // An edit to Sam's memo on the phone (allowed where the user is a Space admin) reaches the server.
        phone.editElsewhere("e1", content = "Sam in family, edited on phone")
        spaced.fullSync()
        assertEquals("Sam in family, edited on phone", server.memos.getValue("e1").content)
        assertEquals("users/sam", server.memos.getValue("e1").creator)
        assertEquals(0, spaced.fullSync().let { it.toPhone + it.toServer })
        sam.hashCode()
    }

    @Test fun `after a rebuild on a version without Spaces, phone changes still sync and nothing is deleted on the server`() {
        server.seed("e1", "Sam in family", creator = "users/sam", visibility = "SPACE", space = "spaces/family")
        server.seed("m1", "mine in family", visibility = "SPACE", space = "spaces/family")
        server.seed("a1", "plain")
        MirrorSync(phone, "users/me", server, "users/me", store, spaces = setOf("spaces/family")).fullSync()
        phone.editElsewhere("a1", content = "edited on the phone while syncing was paused")
        // Rebuilt phone copy (PhoneRebuild, target without Spaces): same IDs and fields, own Space memos
        // private, other members' Space memos left out. The baseline is kept.
        val rebuilt = FakeMemosApi(clock).apply { currentUser = "users/me" }
        phone.memos.values.filter { it.creator == "users/me" || it.creator.isEmpty() }.forEach { m ->
            rebuilt.memos[m.id] = if (m.space.isEmpty()) m else m.copy(visibility = "PRIVATE", space = "")
        }
        val after = MirrorSync(rebuilt, "users/me", server, "users/me", store, spaces = emptySet())
        val r = after.fullSync()
        assertEquals("edited on the phone while syncing was paused", server.memos.getValue("a1").content)
        assertEquals(setOf("e1", "m1", "a1"), server.memos.keys) // nothing deleted on the server
        assertEquals("SPACE" to "spaces/family", server.memos.getValue("m1").let { it.visibility to it.space })
        assertEquals(0, r.conflicts); assertEquals(emptyMap(), r.failures.toMap())
        assertEquals(0, after.fullSync().let { it.toPhone + it.toServer })
    }

    @Test fun `own Space memos made private by a rebuild are not pushed as private when Spaces return`() {
        server.seed("m1", "mine in family", visibility = "SPACE", space = "spaces/family")
        MirrorSync(phone, "users/me", server, "users/me", store, spaces = setOf("spaces/family")).fullSync()
        // Rebuilt on a version without Spaces: m1 became a private memo on the phone.
        phone.memos["m1"] = phone.memos.getValue("m1").copy(visibility = "PRIVATE", space = "")
        PhoneRebuild.adoptBaseline(store, PhoneRebuild.Result(1, emptySet(), emptySet(), setOf("m1")))
        // Later the server and phone have Spaces again: the server's placement wins, nothing is pushed.
        val r = MirrorSync(phone, "users/me", server, "users/me", store, spaces = setOf("spaces/family")).fullSync()
        assertEquals(0, r.toServer)
        assertEquals("SPACE" to "spaces/family", server.memos.getValue("m1").let { it.visibility to it.space })
        assertEquals("SPACE" to "spaces/family", phone.memos.getValue("m1").let { it.visibility to it.space })
    }

    @Test fun `phone used on its own, then connected to a server keeping its memos`() {
        // Phone-only copy, signed in as "me"; the server account is "tester" with memos of its own.
        val alone = FakeMemosApi(clock).apply { currentUser = "users/me" }
        alone.seed("p1", "written offline", create = "2026-01-02T03:04:05Z"); alone.seed("p2", "pinned", pinned = true)
        alone.seed("p3", "archived", state = "ARCHIVED"); alone.seed("p4", "public one", visibility = "PUBLIC")
        server.currentUser = "users/tester"
        server.seed("s1", "already on the server", creator = "users/tester"); server.seed("s2", "another", creator = "users/tester")
        // A fresh phone server under the server's username receives the phone-only memos...
        val fresh = FakeMemosApi(clock).apply { currentUser = "users/tester" }
        assertEquals(4, PhoneRebuild.copyOwnMemos(alone, "me", fresh, "tester", BaselineStore(JdbcSqlDb("jdbc:sqlite::memory:"))))
        assertEquals(setOf("p1", "p2", "p3", "p4"), fresh.memos.keys)
        assertTrue(fresh.memos.values.all { it.creator == "users/tester" })
        assertEquals(alone.memos.getValue("p1").createTime, fresh.memos.getValue("p1").createTime)
        // ...and the first sync (no history) merges both sides without conflicts.
        val r = MirrorSync(fresh, "users/tester", server, "users/tester", store).fullSync()
        assertEquals(0, r.conflicts); assertEquals(4, r.toServer); assertEquals(2, r.toPhone)
        assertEquals(setOf("p1", "p2", "p3", "p4", "s1", "s2"), server.memos.keys); assertEquals(server.memos.keys, fresh.memos.keys)
        assertTrue(server.memos.getValue("p2").pinned); assertEquals("ARCHIVED", server.memos.getValue("p3").state)
        assertEquals("PUBLIC", server.memos.getValue("p4").visibility)
        assertEquals(0, MirrorSync(fresh, "users/tester", server, "users/tester", store).fullSync().let { it.toPhone + it.toServer })
    }

    @Test fun `same memo on both servers with no history keeps both texts`() {
        server.seed("x", "server text"); phone.seed("x", "phone text") // e.g. sync history lost
        assertEquals(1, full().conflicts)
        assertEquals("server text", server.memos.getValue("x").content); same("x")
        assertEquals(1, server.memos.values.count { it.content.startsWith("phone text") })
    }

    @Test fun `a memo that stops being visible is removed from the phone without errors`() {
        server.seed("s", "shared", creator = "users/sam", visibility = "SPACE", space = "spaces/family")
        val spaced = MirrorSync(phone, "users/me", server, "users/me", store, spaces = setOf("spaces/family"))
        spaced.fullSync()
        assertNotNull(phone.memos["s"])
        server.memos.remove("s") // moved out of the Space by its author: no longer visible (403 -> null)
        val r = spaced.fullSync()
        assertEquals(emptyMap(), r.failures); assertNull(phone.memos["s"])
    }
}
