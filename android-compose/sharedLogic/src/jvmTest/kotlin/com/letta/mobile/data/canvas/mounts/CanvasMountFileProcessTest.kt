package com.letta.mobile.data.canvas.mounts

import com.letta.mobile.data.canvas.library.CanvasMountAuthority
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanvasMountFileProcessTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun separateJvmCannotOverwriteTransactionHeldByAnotherInstance() = runBlocking<Unit> {
        val root = temp.newFolder()
        val atBarrier = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val service = FileCanvasMountAuthority(
            CanvasMountFileStore(root) {
                if (it == CanvasMountWriteStage.AFTER_FILE_FORCE) {
                    atBarrier.complete(Unit)
                    release.await()
                }
            },
            TestMountAccess(),
        )
        val owner = async(Dispatchers.Default) { service.bindIfAbsent(conversation, canvasA) }
        withTimeout(10_000) { atBarrier.await() }
        val other = ConversationId("other-process")
        val process = startProbe(root, "write", other.value)
        try {
            withTimeout(10_000) {
                while (!File(root, "probe-ready").exists()) {
                    check(process.isAlive) { probeLog(root) }
                    delay(10)
                }
            }
            assertFalse(process.waitFor(150, TimeUnit.MILLISECONDS), "Other JVM must wait for the OS lock")
            release.complete(Unit)
            assertEquals(canvasA, withTimeout(10_000) { owner.await() })
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), probeLog(root))
            assertEquals(0, process.exitValue(), probeLog(root))
            val reopened = FileCanvasMountAuthority(root, TestMountAccess())
            assertEquals(canvasA, reopened.readBinding(conversation))
            assertEquals(canvasB, reopened.readBinding(other))
        } finally {
            release.complete(Unit)
            process.destroyForcibly()
        }
    }

    @Test
    fun abruptDeathAtEveryBarrierRetainsOldOrNewCompleteStateAndReleasesOsLock() = runBlocking<Unit> {
        for (stage in CanvasMountWriteStage.entries) {
            val root = temp.newFolder()
            val original = FileCanvasMountAuthority(root, TestMountAccess())
            original.setDefault(agent, canvasC)
            val process = startProbe(root, "crash", stage.name)
            try {
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), stage.name + probeLog(root))
                assertEquals(73, process.exitValue(), stage.name + probeLog(root))
            } finally {
                process.destroyForcibly()
            }
            val replaced = stage >= CanvasMountWriteStage.AFTER_REPLACE
            assertEquals(if (replaced) canvasA else null, original.readBinding(conversation), stage.name)
            assertEquals(canvasC, original.readDefault(agent), stage.name)
            assertEquals(
                if (replaced) canvasA else canvasB,
                withTimeout(5_000) { original.bindIfAbsent(conversation, canvasB) },
                stage.name,
            )
            // An orphan temp file is ignored; it never supplies authoritative state on restart.
            assertEquals(canvasC, FileCanvasMountAuthority(root, TestMountAccess()).readDefault(agent))
        }
    }

    private fun startProbe(root: File, operation: String, argument: String): Process = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").absolutePath,
        "-Xmx96m", "-cp", probeClasspath(), MountProcessProbe::class.java.name,
        root.absolutePath, operation, argument,
    ).redirectErrorStream(true).redirectOutput(File(root, "probe.log")).start()

    private fun probeLog(root: File): String = File(root, "probe.log").takeIf { it.exists() }?.readText().orEmpty()

    // Gradle test workers may use a separate classloader, so java.class.path alone is insufficient.
    private fun probeClasspath(): String = listOf(
        MountProcessProbe::class.java, FileCanvasMountAuthority::class.java, CanvasMountAuthority::class.java,
        AgentId::class.java, Unit::class.java, CoroutineScope::class.java, Json::class.java, KSerializer::class.java,
    ).map { File(it.protectionDomain.codeSource.location.toURI()).absolutePath }.distinct().joinToString(File.pathSeparator)
}
