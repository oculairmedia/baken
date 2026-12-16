package com.letta.mobile.data.canvas.mounts

import com.letta.mobile.data.model.ConversationId
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanvasMountFileFaultTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun everyFaultBoundaryFailsWithoutAcknowledgmentAndRetryRetainsOtherWrites() = runBlocking<Unit> {
        for (stage in CanvasMountWriteStage.entries) {
            val root = temp.newFolder()
            FileCanvasMountAuthority(root, TestMountAccess()).setDefault(agent, canvasC)
            val armed = AtomicBoolean(true)
            val service = FileCanvasMountAuthority(
                CanvasMountFileStore(root) { if (it == stage && armed.getAndSet(false)) throw IOException("fault $stage") },
                TestMountAccess(),
            )
            assertFailsWith<IOException>(stage.name) { service.bindIfAbsent(conversation, canvasA) }
            val replaced = stage >= CanvasMountWriteStage.AFTER_REPLACE
            val reopened = FileCanvasMountAuthority(root, TestMountAccess())
            assertEquals(if (replaced) canvasA else null, reopened.readBinding(conversation), stage.name)
            assertEquals(canvasC, reopened.readDefault(agent), stage.name)
            val independent = ConversationId("independent")
            reopened.replaceBinding(independent, canvasC)
            // Retry the SAME object that failed: it must read back, not restore its old snapshot.
            assertEquals(if (replaced) canvasA else canvasB, service.bindIfAbsent(conversation, canvasB), stage.name)
            assertEquals(canvasC, service.readBinding(independent), stage.name)
            assertTrue(sidecar(root).parentFile.listFiles().orEmpty().none { it.extension == "tmp" }, stage.name)
        }
    }

    @Test
    fun existingWinnerMustPassTheDurabilityBarrierAgainOnRetry() = runBlocking<Unit> {
        val root = temp.newFolder()
        FileCanvasMountAuthority(root, TestMountAccess()).bindIfAbsent(conversation, canvasA)
        val failing = FileCanvasMountAuthority(
            CanvasMountFileStore(root) {
                if (it == CanvasMountWriteStage.BEFORE_DIRECTORY_FORCE) throw IOException("Directory force unavailable")
            },
            TestMountAccess(),
        )
        assertFailsWith<IOException> { failing.bindIfAbsent(conversation, canvasB) }
        assertEquals(canvasA, FileCanvasMountAuthority(root, TestMountAccess()).bindIfAbsent(conversation, canvasB))
    }

    @Test
    fun actualDirectoryOpenFailureAfterReplacePreventsAcknowledgment() = runBlocking<Unit> {
        val root = temp.newFolder()
        FileCanvasMountAuthority(root, TestMountAccess()).setDefault(agent, canvasC)
        val directory = sidecar(root).parentFile.toPath()
        val displaced = directory.resolveSibling("displaced-mounts")
        val stages = mutableListOf<CanvasMountWriteStage>()
        val service = FileCanvasMountAuthority(
            CanvasMountFileStore(root) {
                stages += it
                if (it == CanvasMountWriteStage.BEFORE_DIRECTORY_FORCE) {
                    // The hook returns normally. The real FileChannel.open(directory) must fail.
                    Files.move(directory, displaced)
                }
            },
            TestMountAccess(),
        )
        try {
            val failure = assertFailsWith<NoSuchFileException> { service.bindIfAbsent(conversation, canvasA) }
            assertEquals(directory.toString(), failure.file)
            assertTrue(CanvasMountWriteStage.BEFORE_DIRECTORY_FORCE in stages)
            assertFalse(CanvasMountWriteStage.AFTER_DIRECTORY_FORCE in stages)
            val visible = decodeMountState(Files.readString(displaced.resolve("v1.json")))
            assertEquals(canvasA, visible.canvas(CONVERSATION_BINDINGS, conversation.value))
            assertEquals(canvasC, visible.canvas(AGENT_DEFAULTS, agent.value))
        } finally {
            if (Files.exists(displaced)) Files.move(displaced, directory)
        }
        val reopened = FileCanvasMountAuthority(root, TestMountAccess())
        assertEquals(canvasA, reopened.bindIfAbsent(conversation, canvasB))
        assertEquals(canvasC, reopened.readDefault(agent))
    }

    @Test
    fun directoryRetargetingViolatesStablePathPreconditionAndCanAcknowledgeDisplacedState() = runBlocking<Unit> {
        val root = temp.newFolder()
        FileCanvasMountAuthority(root, TestMountAccess()).setDefault(agent, canvasC)
        val oldBytes = sidecar(root).readBytes()
        val directory = sidecar(root).parentFile.toPath()
        val displaced = directory.resolveSibling("displaced-mounts")
        val service = FileCanvasMountAuthority(
            CanvasMountFileStore(root) {
                if (it == CanvasMountWriteStage.AFTER_REPLACE) {
                    Files.move(directory, displaced)
                    Files.createDirectory(directory)
                    Files.write(directory.resolve("v1.json"), oldBytes)
                }
            },
            TestMountAccess(),
        )

        // Counterexample, not a safety guarantee: the force opens the replacement directory,
        // while the write and held OS lock belong to the displaced directory. No identity pin exists.
        assertEquals(canvasA, service.bindIfAbsent(conversation, canvasA))
        val displacedState = decodeMountState(Files.readString(displaced.resolve("v1.json")))
        assertEquals(canvasA, displacedState.canvas(CONVERSATION_BINDINGS, conversation.value))
        val current = FileCanvasMountAuthority(root, TestMountAccess())
        assertNull(current.readBinding(conversation))
        assertEquals(canvasB, current.bindIfAbsent(conversation, canvasB))
        assertTrue(Files.exists(displaced.resolve("v1.lock")))
        assertTrue(Files.exists(directory.resolve("v1.lock")))
    }

    @Test
    fun ambiguousBindRetryReadsAReplacementCommittedByAnotherService() = runBlocking<Unit> {
        val root = temp.newFolder()
        val armed = AtomicBoolean(true)
        val first = FileCanvasMountAuthority(
            CanvasMountFileStore(root) {
                if (it == CanvasMountWriteStage.AFTER_REPLACE && armed.getAndSet(false)) throw IOException("ambiguous")
            },
            TestMountAccess(),
        )
        assertFailsWith<IOException> { first.bindIfAbsent(conversation, canvasA) }
        FileCanvasMountAuthority(root, TestMountAccess()).replaceBinding(conversation, canvasB)
        assertEquals(canvasB, first.bindIfAbsent(conversation, canvasA))
        assertEquals(canvasB, first.readBinding(conversation))
    }

    @Test
    fun cancellationReleasesOwnerAndWaitingCoroutineLocks() = runBlocking<Unit> {
        val root = temp.newFolder()
        val atBarrier = CompletableDeferred<Unit>()
        val first = FileCanvasMountAuthority(
            CanvasMountFileStore(root) {
                if (it == CanvasMountWriteStage.AFTER_FILE_FORCE) {
                    atBarrier.complete(Unit)
                    awaitCancellation()
                }
            },
            TestMountAccess(),
        )
        val owner = async(Dispatchers.Default) { first.bindIfAbsent(conversation, canvasA) }
        withTimeout(5_000) { atBarrier.await() }
        val waiter = async(Dispatchers.Default) {
            FileCanvasMountAuthority(root, TestMountAccess()).setDefault(agent, canvasB)
        }
        withTimeout(5_000) { waiter.cancelAndJoin(); owner.cancelAndJoin() }
        assertFalse(sidecar(root).exists())
        val reopened = FileCanvasMountAuthority(root, TestMountAccess())
        assertEquals(canvasC, withTimeout(5_000) { reopened.bindIfAbsent(conversation, canvasC) })
        assertNull(reopened.readDefault(agent))
        assertTrue(sidecar(root).parentFile.listFiles().orEmpty().none { it.extension == "tmp" })
    }

    @Test
    fun cancellationAfterReplaceLeavesReadbackAndReleasesFileLock() = runBlocking<Unit> {
        val root = temp.newFolder()
        val replaced = CompletableDeferred<Unit>()
        val service = FileCanvasMountAuthority(
            CanvasMountFileStore(root) {
                if (it == CanvasMountWriteStage.AFTER_REPLACE) {
                    replaced.complete(Unit)
                    awaitCancellation()
                }
            },
            TestMountAccess(),
        )
        val writer = async(Dispatchers.Default) { service.bindIfAbsent(conversation, canvasA) }
        withTimeout(5_000) { replaced.await() }
        withTimeout(5_000) { writer.cancelAndJoin() }
        assertTrue(writer.isCancelled)
        val reopened = FileCanvasMountAuthority(root, TestMountAccess())
        assertEquals(canvasA, withTimeout(5_000) { reopened.bindIfAbsent(conversation, canvasB) })
    }

    @Test
    fun cancellationWhileOsLockIsBusyDoesNotStrandCoroutineMutex() = runBlocking<Unit> {
        val root = temp.newFolder()
        val service = FileCanvasMountAuthority(root, TestMountAccess())
        service.readBinding(conversation)
        val path = sidecar(root).parentFile.resolve("v1.lock").toPath()
        FileChannel.open(path, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                val waiting = async(Dispatchers.Default) { service.bindIfAbsent(conversation, canvasA) }
                delay(50)
                assertFalse(waiting.isCompleted)
                withTimeout(5_000) { waiting.cancelAndJoin() }
            }
        }
        assertEquals(canvasB, withTimeout(5_000) { service.bindIfAbsent(conversation, canvasB) })
    }
}
