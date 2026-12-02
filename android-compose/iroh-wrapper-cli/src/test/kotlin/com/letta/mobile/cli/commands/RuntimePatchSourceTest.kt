package com.letta.mobile.cli.commands

import com.letta.mobile.data.node.info.RuntimePatchBootLineObserver
import com.letta.mobile.data.node.info.RuntimePatchSet
import com.letta.mobile.data.node.info.RuntimePatchSetSource
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Where `node.info` reads the App Server's runtime patch set: its boot line when owned, else the status file. */
class RuntimePatchSourceTest {
    private val digest = "ab".repeat(32)

    @Test
    fun `an owned App Server reports through its boot line, whatever the status file says`(@TempDir dir: Path) {
        val bootLines = RuntimePatchBootLineObserver()
        assertSame(bootLines, runtimePatchSource(true, bootLines, dir.resolve("lcp-patches.status").toString()))
    }

    @Test
    fun `an external App Server reports through the loader's status file`(@TempDir dir: Path) {
        val file = dir.resolve("lcp-patches.status")
        val source = runtimePatchSource(false, RuntimePatchBootLineObserver(), file.toString())

        assertEquals(RuntimePatchSet.UNKNOWN, source.current(), "no file yet")

        Files.writeString(file, "lcp-patches applied=43 skipped=0 ids_sha256=$digest\n")
        assertEquals(RuntimePatchSet(RuntimePatchSet.SOURCE_STATUS_FILE, 43, 0, digest), source.current())

        Files.writeString(file, "lcp-patches applied=44 skipped=0 ids_sha256=$digest\n")
        assertEquals(44, source.current().applied, "an App Server restart's new file is read")
    }

    @Test
    fun `an oversized or missing file, or no file option, is unknown`(@TempDir dir: Path) {
        val big = dir.resolve("big.status")
        Files.writeString(big, "lcp-patches applied=43 skipped=0 ids_sha256=$digest\n" + "x".repeat(8192))

        assertEquals(RuntimePatchSet.UNKNOWN, runtimePatchSource(false, RuntimePatchBootLineObserver(), big.toString()).current())
        assertEquals(RuntimePatchSet.UNKNOWN, runtimePatchSource(false, RuntimePatchBootLineObserver(), dir.toString()).current())
        assertSame(RuntimePatchSetSource.Unknown, runtimePatchSource(false, RuntimePatchBootLineObserver(), null))
        assertSame(RuntimePatchSetSource.Unknown, runtimePatchSource(false, RuntimePatchBootLineObserver(), " "))
    }
}
