package io.github.carterfalls.gomemos.sync

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EngineTest {
    @Test fun `version numbers`() {
        assertTrue(EngineRelease.isReleaseVersion("0.31.0")); assertTrue(EngineRelease.isReleaseVersion("0.32.0-rc.1"))
        assertTrue(!EngineRelease.isReleaseVersion("dev")); assertTrue(!EngineRelease.isReleaseVersion(null))
        assertTrue(EngineRelease.compare("0.30.0", "0.31.0") < 0); assertTrue(EngineRelease.compare("1.0.0", "0.31.0") > 0)
        assertEquals(0, EngineRelease.compare("0.31.0", "0.31.0"))
    }

    /** Uses a local copy of the official release files (MEMOS_RELEASE_BASE), laid out like GitHub: <base>/v<version>/<file>. */
    @Test fun `official build is downloaded, verified and unpacked, a tampered one is refused`() {
        val base = System.getenv("MEMOS_RELEASE_BASE"); assumeTrue(base != null, "MEMOS_RELEASE_BASE not set")
        val dir = Files.createTempDirectory("engine").toFile()
        val target = File(dir, "memos")
        var seen = 0L
        EngineRelease.install(System.getenv("MEMOS_TEST_CURRENT") ?: "0.31.0", target, base!!) { done, _ -> seen = done }
        assertTrue(target.canExecute()); assertTrue(target.length() > 10_000_000); assertTrue(seen > 10_000_000)
        assertEquals(0x7f, target.inputStream().use { it.read() }) // ELF
        val bad = File(dir, "bad")
        assertFailsWith<IOException> { EngineRelease.install("0.29.0-rc.9", bad, base) }.let { }
        assertTrue(!bad.exists())
    }

    /** Self-test against a running server (MEMOS_SELFTEST_URL/TOKEN), e.g. one just upgraded to a new Memos version. */
    @Test fun `self-test passes on a supported Memos version`() {
        val url = System.getenv("MEMOS_SELFTEST_URL"); val token = System.getenv("MEMOS_SELFTEST_TOKEN")
        assumeTrue(url != null && token != null, "MEMOS_SELFTEST_URL / TOKEN not set")
        val problems = EngineSelfTest(HttpMemosApi(url!!, token!!)).run()
        println("self-test on ${memosVersion(url)}: ${if (problems.isEmpty()) "passed" else problems}")
        assertEquals(emptyList(), problems)
    }
}
