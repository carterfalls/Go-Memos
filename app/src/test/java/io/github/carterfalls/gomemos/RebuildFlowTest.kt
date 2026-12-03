package io.github.carterfalls.gomemos

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.carterfalls.gomemos.sync.AttachmentRef
import io.github.carterfalls.gomemos.sync.BaselineStore
import io.github.carterfalls.gomemos.sync.HttpMemosApi
import io.github.carterfalls.gomemos.sync.MemoPatch
import io.github.carterfalls.gomemos.sync.MirrorSync
import io.github.carterfalls.gomemos.sync.PhoneAccounts
import io.github.carterfalls.gomemos.sync.PhoneRebuild
import io.github.carterfalls.gomemos.sync.SpaceInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The app's own engine handling (download, self-test, rebuild, switch, rollback) with real Memos servers.
 * MEMOS_APP_RELEASES is the base URL of a local copy laid out like the GitHub releases (v<version>/checksums.txt
 * and memos_<version>_linux_arm64.tar.gz) holding builds that run on this computer: 0.31.0 and 0.30.0.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class RebuildFlowTest {
    private val releases = System.getenv("MEMOS_APP_RELEASES")
    /** The phone's version and an older one without Spaces (as served by scripts/test-servers.sh). */
    private val current = System.getenv("MEMOS_TEST_CURRENT") ?: "0.31.0"
    private val previous = System.getenv("MEMOS_TEST_PREVIOUS") ?: "0.30.0"
    @After fun tearDown() { LocalServer.stop() }

    @Test fun `rebuild the phone copy on an older Memos, roll back a failed one, recover an interrupted one`() {
        assumeTrue("MEMOS_APP_RELEASES not set", releases != null)
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        Engines.releaseBase = releases!!.trimEnd('/')

        // The phone on 0.31.0 with memos of every kind.
        Engines.install(ctx, current); Engines.setActive(ctx, current)
        assertTrue(LocalServer.ensureRunning(ctx).isSuccess)
        assertEquals(current, LocalServer.runningVersion())
        val me = "alice"; val pw = "pw-" + MirrorSync.newId()
        HttpMemosApi.createFirstUser(LocalServer.URL, me, pw)
        val oldToken = HttpMemosApi.createDeviceToken(LocalServer.URL, me, pw)
        val a = HttpMemosApi(LocalServer.URL, oldToken)
        a.createMemo("plain", "plain memo", "PRIVATE", false, "2021-03-04T05:06:07Z")
        a.createMemo("pinned", "pinned", "PROTECTED", false, "2022-01-01T00:00:00Z"); a.updateMemo("pinned", MemoPatch(pinned = true))
        a.createMemo("archived", "archived", "PUBLIC", false, "2022-02-02T00:00:00Z"); a.updateMemo("archived", MemoPatch(state = "ARCHIVED"))
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC")
        a.createAttachment(AttachmentRef("img-1", "dot.png", "image/png"), png)
        a.createMemo("photo", "photo ![](/file/attachments/img-1/dot.png)", "PRIVATE", false, "2024-01-01T00:00:00Z", listOf("img-1"))
        a.createUser("bob", "bob-pass-123")
        val bob = HttpMemosApi(LocalServer.URL, HttpMemosApi.createDeviceToken(LocalServer.URL, "bob", "bob-pass-123"))
        a.createSpace(SpaceInfo("team", "Team", "")); a.inviteToSpace("team", "bob", "USER"); bob.acceptSpaceInvitation("team", "bob")
        a.createMemo("mine-in-space", "my space memo", "SPACE", false, "2024-02-02T00:00:00Z", space = "spaces/team")
        bob.createMemo("bobs-memo", "bob's", "SPACE", false, "2024-03-03T00:00:00Z", space = "spaces/team")

        // Offer: 0.30.0 is downloaded, verified and self-tested on an empty scratch server; the phone keeps running.
        val trial = LocalServer.tryVersion(ctx, previous) { println(it) }
        assertNull(trial.problem); assertFalse(trial.spacesSupported)
        assertEquals(current, LocalServer.runningVersion())
        val plan = PhoneRebuild(a, me, trial.spacesSupported).plan()
        assertEquals(PhoneRebuild.Plan(6, 1, 1), plan)

        // A rebuild that fails while filling: nothing changes.
        val failed = LocalServer.rebuild(ctx, previous, fill = { error("simulated failure while copying") },
            stage = { error("must not stage") }, commit = { error("must not commit") })
        assertEquals("simulated failure while copying", failed)
        assertEquals(current, Engines.active(ctx)); assertEquals(current, LocalServer.runningVersion())
        assertEquals("plain memo", a.getMemo("plain")!!.content)

        // The real rebuild.
        var newToken = ""; var committed = false; var staged = ""; var result: PhoneRebuild.Result? = null
        val outcome = LocalServer.rebuild(ctx, previous, fill = { url ->
            val pw2 = "pw-" + MirrorSync.newId()
            HttpMemosApi.createFirstUser(url, me, pw2)
            newToken = HttpMemosApi.createDeviceToken(url, me, pw2)
            val secrets = mutableMapOf<String, String>()
            val to = PhoneAccounts(url, me, newToken, object : PhoneAccounts.TokenStore {
                override fun get(key: String) = secrets[key]; override fun put(key: String, token: String) { secrets[key] = token }
            }) { "pw-" + MirrorSync.newId() }
            val work = AndroidSqlDb(ctx, "rebuild-work.db")
            try { result = PhoneRebuild(a, me, false).run(to, "ADMIN", 1024 * 1024, BaselineStore(work)) } finally { work.close() }
        }, stage = { staged = it }, commit = { committed = true })
        assertNull(outcome); assertTrue(committed)
        assertEquals(staged, Engines.dataName(ctx))
        assertEquals(previous, Engines.active(ctx)); assertEquals(previous, LocalServer.runningVersion())
        val b = HttpMemosApi(LocalServer.URL, newToken)
        for (id in listOf("plain", "pinned", "archived", "photo")) assertNotNull(id, b.getMemo(id))
        assertTrue(b.getMemo("pinned")!!.pinned); assertEquals("ARCHIVED", b.getMemo("archived")!!.state)
        assertEquals("2021-03-04T05:06:07Z", b.getMemo("plain")!!.createTime)
        assertTrue(b.downloadAttachment(b.getMemo("photo")!!.attachments.single()).contentEquals(png))
        assertEquals("PRIVATE", b.getMemo("mine-in-space")!!.visibility)
        assertEquals(setOf("bobs-memo"), result!!.leftOut)
        // Files still open after a restart of the rebuilt copy (Memos records each file's full path).
        LocalServer.stop(); assertTrue(LocalServer.ensureRunning(ctx).isSuccess)
        assertTrue(b.downloadAttachment(b.getMemo("photo")!!.attachments.single()).contentEquals(png))

        // The previous copy and its Memos version are kept untouched: switching back gives everything back.
        assertTrue(File(ctx.filesDir, "memos-server").isDirectory); assertTrue(Engines.binary(ctx, current).isFile)
        LocalServer.stop()
        Engines.switchTo(ctx, current, "memos-server")
        assertTrue(LocalServer.ensureRunning(ctx).isSuccess)
        assertEquals(current, LocalServer.runningVersion())
        val back = HttpMemosApi(LocalServer.URL, oldToken)
        assertEquals("plain memo", back.getMemo("plain")!!.content)
        assertEquals("users/bob", back.getMemo("bobs-memo")!!.creator)
        assertTrue(back.downloadAttachment(back.getMemo("photo")!!.attachments.single()).contentEquals(png))

        // A rebuilt copy that was never switched to is removed; the copy in use never is.
        LocalServer.discardCopy(ctx, staged); assertFalse(File(ctx.filesDir, staged).exists())
        LocalServer.discardCopy(ctx, "memos-server"); assertTrue(File(ctx.filesDir, "memos-server").isDirectory)
    }

    @Test fun `automatic upgrade from the older version to the current one keeps memos and files`() {
        assumeTrue("MEMOS_APP_RELEASES not set", releases != null)
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        Engines.releaseBase = releases!!.trimEnd('/')
        Engines.install(ctx, previous); Engines.setActive(ctx, previous)
        assertTrue(LocalServer.ensureRunning(ctx).isSuccess)
        assertEquals(previous, LocalServer.runningVersion())
        val pw = "pw-" + MirrorSync.newId()
        HttpMemosApi.createFirstUser(LocalServer.URL, "alice", pw)
        val token = HttpMemosApi.createDeviceToken(LocalServer.URL, "alice", pw)
        val api = HttpMemosApi(LocalServer.URL, token)
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC")
        api.createAttachment(AttachmentRef("img-1", "dot.png", "image/png"), png)
        api.createMemo("photo", "photo ![](/file/attachments/img-1/dot.png)", "PRIVATE", false, "2024-01-01T00:00:00Z", listOf("img-1"))
        api.createMemo("pinned", "pinned", "PRIVATE", false, "2022-01-01T00:00:00Z"); api.updateMemo("pinned", MemoPatch(pinned = true))

        val outcome = LocalServer.upgrade(ctx, current, token) { println(it) }
        assertNull(outcome)
        assertEquals(current, Engines.active(ctx)); assertEquals(current, LocalServer.runningVersion())
        assertTrue(api.getMemo("pinned")!!.pinned)
        assertTrue(api.downloadAttachment(api.getMemo("photo")!!.attachments.single()).contentEquals(png))
        assertTrue(api.supportsSpaces())
    }

    /** A phone used on its own connects to a server: first keeping its memos, then (on a second phone copy) starting fresh. */
    @Test fun `phone used on its own connects to a server, keeping its memos or starting fresh`() {
        val serverUrl = System.getenv("MEMOS_CONNECT_URL"); val serverToken = System.getenv("MEMOS_CONNECT_TOKEN")
        assumeTrue("MEMOS_APP_RELEASES / MEMOS_CONNECT_URL not set", releases != null && serverUrl != null && serverToken != null)
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        Engines.releaseBase = releases!!.trimEnd('/')
        val server = HttpMemosApi(serverUrl!!, serverToken!!)
        val serverBefore = server.listMemos("NORMAL", "", 1000, "users/owner", null).memos.map { it.id }.toSet()

        // Phone only, signed in as "me".
        Engines.install(ctx, current); Engines.setActive(ctx, current)
        assertTrue(LocalServer.ensureRunning(ctx).isSuccess)
        val pw = "pw-" + MirrorSync.newId()
        HttpMemosApi.createFirstUser(LocalServer.URL, "me", pw)
        val alone = HttpMemosApi(LocalServer.URL, HttpMemosApi.createDeviceToken(LocalServer.URL, "me", pw))
        alone.createMemo("offline-1", "written with no server", "PRIVATE", false, "2026-01-02T03:04:05Z")
        alone.createMemo("offline-pinned", "pinned offline", "PROTECTED", false, "2026-01-03T00:00:00Z"); alone.updateMemo("offline-pinned", MemoPatch(pinned = true))
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC")
        alone.createAttachment(AttachmentRef("offline-img", "dot.png", "image/png"), png)
        alone.createMemo("offline-photo", "photo ![](/file/attachments/offline-img/dot.png)", "PRIVATE", false, "2026-01-04T00:00:00Z", listOf("offline-img"))
        val firstFolder = Engines.dataName(ctx)

        // Keep: a fresh phone copy under the server's username receives the phone's memos, then the first sync merges.
        var token = ""
        val kept = LocalServer.rebuild(ctx, current, fill = { url ->
            val p2 = "pw-" + MirrorSync.newId()
            HttpMemosApi.createFirstUser(url, "owner", p2)
            token = HttpMemosApi.createDeviceToken(url, "owner", p2)
            val fresh = HttpMemosApi(url, token); fresh.disallowRegistration(); fresh.setContentLengthLimit(1024 * 1024)
            val work = AndroidSqlDb(ctx, "connect-work.db")
            try { assertEquals(3, PhoneRebuild.copyOwnMemos(alone, "me", fresh, "owner", BaselineStore(work))) } finally { work.close() }
        }, stage = {}, commit = {})
        assertNull(kept)
        val phone = HttpMemosApi(LocalServer.URL, token)
        val history = AndroidSqlDb(ctx, "connect-history.db")
        val r = MirrorSync(phone, "users/owner", server, "users/owner", BaselineStore(history)).fullSync()
        assertEquals(0, r.conflicts); assertEquals(3, r.toServer); assertEquals(serverBefore.size, r.toPhone)
        assertEquals("written with no server", server.getMemo("offline-1")!!.content)
        assertEquals("2026-01-02T03:04:05Z", server.getMemo("offline-1")!!.createTime)
        assertEquals("users/owner", server.getMemo("offline-1")!!.creator)
        assertTrue(server.getMemo("offline-pinned")!!.pinned)
        assertTrue(server.downloadAttachment(server.getMemo("offline-photo")!!.attachments.single()).contentEquals(png))
        for (id in serverBefore) assertNotNull(id, phone.getMemo(id))
        history.close()
        assertTrue(File(ctx.filesDir, firstFolder).isDirectory) // the phone-only copy stays as the backup when keeping

        // Start fresh: an empty phone copy; the first sync only copies the server down, and nothing on the server is deleted.
        val keptFolder = Engines.dataName(ctx)
        var token2 = ""
        val fresh = LocalServer.rebuild(ctx, current, fill = { url ->
            val p3 = "pw-" + MirrorSync.newId()
            HttpMemosApi.createFirstUser(url, "owner", p3)
            token2 = HttpMemosApi.createDeviceToken(url, "owner", p3)
        }, stage = {}, commit = {})
        assertNull(fresh)
        LocalServer.discardCopy(ctx, keptFolder, includingFirst = true)
        assertFalse(File(ctx.filesDir, keptFolder).exists())
        val phone2 = HttpMemosApi(LocalServer.URL, token2)
        val serverNow = server.listMemos("NORMAL", "", 1000, "users/owner", null).memos.map { it.id }.toSet()
        val history2 = AndroidSqlDb(ctx, "connect-history-2.db")
        val r2 = MirrorSync(phone2, "users/owner", server, "users/owner", BaselineStore(history2)).fullSync()
        history2.close()
        assertEquals(0, r2.toServer); assertEquals(0, r2.conflicts)
        assertEquals(serverNow, server.listMemos("NORMAL", "", 1000, "users/owner", null).memos.map { it.id }.toSet())
        for (id in serverNow) assertNotNull(id, phone2.getMemo(id))
    }
}
