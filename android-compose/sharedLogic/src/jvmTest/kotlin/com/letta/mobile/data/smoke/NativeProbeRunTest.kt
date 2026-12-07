package com.letta.mobile.data.smoke

import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class NativeProbeRunTest {
    @Test
    fun `a probe that throws fails with its error and root cause`() = runBlocking {
        val result = NativeProbeRun.probe("vault") { throw IllegalStateException("outer", UnsatisfiedLinkError("no dpapi")) }

        assertFalse(result.passed)
        assertEquals("java.lang.IllegalStateException: outer; root java.lang.UnsatisfiedLinkError: no dpapi", result.detail)
    }

    @Test
    fun `every set runs in order, then the extra probes, and one failure does not stop the rest`() = runBlocking {
        val first = object : NativeProbeSet {
            override fun probes(): Map<String, suspend () -> String> = mapOf("a" to suspend { "1" }, "b" to suspend { error("broken") })
        }

        val lines = mutableListOf<String>()
        val results = NativeProbeRun.runAll(listOf(first), mapOf("c" to suspend { "3" }), lines::add)

        assertEquals(
            listOf("start a", "pass a 1", "start b", "fail b java.lang.IllegalStateException: broken", "start c", "pass c 3", "done"),
            lines,
        )
        assertEquals(NativeProbeRun.reportLines(results), lines.filterNot { it.startsWith("start ") })

        assertEquals(listOf("a", "b", "c"), results.map { it.name })
        assertEquals(listOf(true, false, true), results.map { it.passed })
    }

    @Test
    fun `the report lists each probe and ends with done`() {
        val file = createTempDirectory("probe-report").resolve("probes.txt").toFile()
        val results = listOf(
            NativeProbeResult("secret-vault", passed = true, detail = "DpapiSecretVault"),
            NativeProbeResult("clipboard-text", passed = false, detail = "boom\nsecond line"),
        )

        NativeProbeRun.report(file, results)

        assertEquals(listOf("pass secret-vault DpapiSecretVault", "fail clipboard-text boom", "done"), file.readLines())
        file.parentFile.deleteRecursively()
    }

    @Test
    fun `a digest names text without repeating it`() {
        val digest = NativeProbeRun.digest("hunter2")

        assertTrue(digest.startsWith("sha256:"), digest)
        assertFalse(digest.contains("hunter2"))
        assertEquals("none", NativeProbeRun.digest(null))
    }
}
