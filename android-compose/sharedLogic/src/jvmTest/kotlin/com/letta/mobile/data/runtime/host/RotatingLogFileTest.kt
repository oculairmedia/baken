package com.letta.mobile.data.runtime.host

import java.io.File
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RotatingLogFileTest {
    private val root = createTempDirectory("rotating-log").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `a log past its limit moves aside and keeps one older generation`() {
        val file = File(root, "logs/local-runtime.log")
        val previous = File(root, "logs/local-runtime.log.previous")
        val log = RotatingLogFile(file, maxBytes = 8)

        log.append("first")
        log.append("second")
        assertEquals("first\nsecond\n", file.readText(), "lines below the limit stay in the file")
        assertFalse(previous.exists())

        log.append("third")
        assertEquals("first\nsecond\n", previous.readText())
        assertEquals("third\n", file.readText())

        log.append("fourth")
        log.append("fifth")
        assertEquals("third\nfourth\n", previous.readText(), "only the last generation is kept")
        assertEquals("fifth\n", file.readText())
    }

    @Test
    fun `lines from several threads are whole`() {
        val file = File(root, "local-runtime.log")
        val log = RotatingLogFile(file, maxBytes = Long.MAX_VALUE)
        val line = "x".repeat(LINE_LENGTH)

        (1..THREADS).map { thread { repeat(LINES_PER_THREAD) { log.append(line) } } }.forEach(Thread::join)

        val lines = file.readLines()
        assertEquals(THREADS * LINES_PER_THREAD, lines.size)
        assertEquals(setOf(line), lines.toSet())
    }

    private companion object {
        const val LINE_LENGTH = 4_096
        const val THREADS = 8
        const val LINES_PER_THREAD = 50
    }
}
