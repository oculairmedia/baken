package com.letta.mobile.cli.commands.movecheck

import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class MoveCheckDriverTest {
    @Test
    fun stageTwoBridgeRejectsShellMetacharactersAndUnsafeRemotePaths(@TempDir directory: File) {
        val observer = directory.resolve("observer").apply { writeText("#!/bin/sh\n") }
        val rpc = LiveMoveHost(MoveDial("baken-peer:v1:test@198.51.100.2:443", directory.resolve("key"), "token", false),
            directory, directory.resolve("model"), observer)
        assertThrows(IllegalArgumentException::class.java) {
            SshMoveHost(rpc, "graphiti;id", "/tmp/move-check-b", "/tmp/move-check-b/model.jsonl", observer, directory)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SshMoveHost(rpc, "graphiti", "/tmp/move-check-b/../outside", "/tmp/move-check-b/model.jsonl", observer, directory)
        }
    }

    @Test
    fun everyStepCanFailAndStopsTheRun(@TempDir directory: File) = runTest {
        for (step in 1..13) {
            val pair = Pairing(step)
            val lines = mutableListOf<String>()
            val file = directory.resolve("record.json")
            val report = MoveReport(file) { lines.add(it) }
            assertFalse(MoveCheckDriver(pair.a, pair.b, report).run(), "step $step")
            assertEquals(step, lines.size)
            assertTrue(lines.last().startsWith("MOVE_CHECK $step "))
            assertTrue(" FAIL " in lines.last())
            assertTrue(lines.dropLast(1).all { " PASS " in it })
            assertEquals(step, Json.parseToJsonElement(file.readText()).jsonObject.getValue("steps").jsonArray.size)
            assertEquals(if (step < 3) 0 else 1, pair.deletions)
        }
    }

    @Test
    fun bothBusyMoveOutcomesCompleteTheRoundTrip(@TempDir directory: File) = runTest {
        for (abort in listOf(false, true)) {
            val pair = Pairing(fail = 0, abort = abort)
            val lines = mutableListOf<String>()
            val report = MoveReport(directory.resolve("record.json")) { lines.add(it) }
            assertTrue(MoveCheckDriver(pair.a, pair.b, report).run())
            assertEquals(13, lines.size)
            assertTrue(lines.all { " PASS " in it })
            assertEquals(1, pair.deletions)
        }
    }

    @Test
    fun stageTwoBarriersSurroundOnlyTheCommittedOutboundTransfer(@TempDir directory: File) = runTest {
        val pair = Pairing(fail = 0)
        val events = mutableListOf<String>()
        val source = object : MoveHost by pair.a {
            override suspend fun transfer(scratch: Scratch, target: String): Ownership {
                events += "transfer"
                return pair.a.transfer(scratch, target)
            }
        }
        val barrier = object : MoveCheckBarrier {
            override suspend fun beforeTransfer() { events += "pre" }
            override suspend fun afterCommit() { events += "post" }
        }

        assertTrue(MoveCheckDriver(source, pair.b, MoveReport(directory.resolve("record.json")), transferBarrier = barrier).run())
        assertEquals(listOf("pre", "transfer", "post"), events)
        assertEquals(13, Json.parseToJsonElement(directory.resolve("record.json").readText()).jsonObject.getValue("steps").jsonArray.size)
        assertEquals(1, pair.deletions)
    }

    @Test
    fun stageTwoBarrierFailureFailsClosedAndStillRecoversCommittedTransfer(@TempDir directory: File) = runTest {
        val pair = Pairing(fail = 0)
        var transfers = 0
        val source = object : MoveHost by pair.a {
            override suspend fun transfer(scratch: Scratch, target: String): Ownership {
                transfers++
                return pair.a.transfer(scratch, target)
            }
        }
        val preFailure = object : MoveCheckBarrier {
            override suspend fun beforeTransfer(): Nothing = error("barrier unavailable")
            override suspend fun afterCommit() = Unit
        }
        assertFalse(MoveCheckDriver(source, pair.b, MoveReport(directory.resolve("pre.json")), transferBarrier = preFailure).run())
        assertEquals(0, transfers)
        assertEquals(1, pair.deletions)

        val committed = Pairing(fail = 0)
        val postFailure = object : MoveCheckBarrier {
            override suspend fun beforeTransfer() = Unit
            override suspend fun afterCommit(): Nothing = error("release timed out")
        }
        assertFalse(MoveCheckDriver(committed.a, committed.b, MoveReport(directory.resolve("post.json")), transferBarrier = postFailure).run())
        assertEquals("b", committed.owner.holder)
        assertEquals(1, committed.deletions)
    }

    @Test
    fun pairedFactTurnDoesNotReplaceTheMemoryTurnOrAddAStep(@TempDir directory: File) = runTest {
        val pair = Pairing(fail = 0)
        val file = directory.resolve("record.json")
        var calls = 0
        val driver = MoveCheckDriver(pair.a, pair.b, MoveReport(file) {}) { scratch, text ->
            calls++
            assertEquals(Scratch("created", "conversation", "scratch"), scratch)
            assertTrue(text.startsWith("Remember the fact "))
            pair.a.turn(scratch, text)
        }
        assertTrue(driver.run())
        assertEquals(1, calls)
        val steps = Json.parseToJsonElement(file.readText()).jsonObject.getValue("steps").jsonArray
        assertEquals(13, steps.size)
        val proof = steps[3].jsonObject.getValue("evidence").jsonObject
        assertEquals("2", proof.getValue("turns").jsonPrimitive.content)
        assertEquals("true", proof.getValue("scoped_peer_turn").jsonPrimitive.content)
        assertEquals("true", proof.getValue("revoked_redial_denied").jsonPrimitive.content)
    }

    @Test
    fun identityOnlyRedialAcceptsSuccessWithoutInviteFlags() {
        val accepted = AppServerInboundFrame.AuthResponse("identity", success = true)
        requireIdentityRedial(accepted)
        for (invalid in listOf(
            accepted.copy(success = false),
            accepted.copy(paired = true),
            accepted.copy(alreadyPaired = true),
        )) {
            assertThrows(IllegalStateException::class.java) { requireIdentityRedial(invalid) }
        }
    }

    @Test
    fun onlyAnExplicitPairingRequiredResponseProvesRevocation() {
        val denied = AppServerInboundFrame.AuthResponse("check", success = false, error = "pairing_required")
        requireRevokedRedial(denied)
        val invalid = listOf(
            denied.copy(success = true),
            denied.copy(error = "rate_limited"),
            denied.copy(paired = true),
            denied.copy(alreadyPaired = true),
        )
        for (other in invalid) {
            assertThrows(IllegalStateException::class.java) { requireRevokedRedial(other) }
        }
    }

    @Test
    fun failedRevocationStopsStepFourWithoutLoggingThePeerOrTryingAdmin(@TempDir directory: File) = runTest {
        val pair = Pairing(fail = 0)
        val file = directory.resolve("record.json")
        val lines = mutableListOf<String>()
        val report = MoveReport(file) { lines.add(it) }
        val driver = MoveCheckDriver(pair.a, pair.b, report) { _, _ ->
            requireRevokedRedial(AppServerInboundFrame.AuthResponse("check", false, error = "private-peer-text"))
        }
        assertFalse(driver.run())
        assertTrue(lines.last().startsWith("MOVE_CHECK 4 turns_a FAIL"))
        assertFalse(lines.any { "private-peer-text" in it })
        assertFalse("private-peer-text" in file.readText())
        assertTrue(pair.a.prompts().isEmpty())
        assertEquals(1, pair.deletions)
    }

    @Test
    fun promptEchoCannotSubstituteForTheTransferredMemoryFile(@TempDir directory: File) = runTest {
        val pair = Pairing(fail = 0, missingMemory = true)
        val lines = mutableListOf<String>()
        val report = MoveReport(directory.resolve("record.json")) { lines.add(it) }
        assertFalse(MoveCheckDriver(pair.a, pair.b, report).run())
        assertTrue(lines.last().startsWith("MOVE_CHECK 7 store_b FAIL"))
        assertEquals(1, pair.deletions)
    }

    @Test
    fun refusalReportsKnownCodesButNeverPeerTextOrPaths(@TempDir directory: File) = runTest {
        val file = directory.resolve("record.json")
        val report = MoveReport(file)
        val frame = Json.parseToJsonElement(
            """{"reason":"refused","detail":["I5:private-record:cwd","profile/private-name","private-note","U:private/"]}""",
        ).jsonObject
        assertFalse(report.step("move_ab") { throw MoveRefusal(frame) })
        val evidence = file.readText()
        assertTrue("refused" in evidence && "I5:cwd" in evidence && "profile" in evidence)
        assertTrue("U:directory:715dc8493c36579a" in evidence)
        assertFalse("private" in evidence)
        val untrusted = Json.parseToJsonElement("""{"reason":"private"}""").jsonObject
        assertEquals("unknown_refusal", MoveRefusal(untrusted).reason)
    }

    @Test
    fun turnFailureKeepsOnlyDiagnosticCategories() {
        val failure = MoveTurnFailure("private", "Run private-id not found /tmp/sensitive")
        assertEquals("turn_error", failure.reason)
        assertEquals(listOf("run", "id", "not", "found"), failure.categories)
        assertEquals("requires_approval", MoveTurnFailure("requires_approval", null).reason)
    }

    @Test
    fun aTimedOutConversationStillDeletesTheVerifiedAgent(@TempDir directory: File) = runTest {
        val pair = Pairing(fail = 0)
        val source = object : MoveHost by pair.a {
            override suspend fun createConversation(scratch: Scratch): String = awaitCancellation()

            override suspend fun delete(scratch: Scratch) {
                delay(1)
                assertEquals("created", scratch.agent)
                pair.a.delete(scratch)
            }
        }
        val file = directory.resolve("record.json")
        val report = MoveReport(file) {}
        assertFalse(MoveCheckDriver(source, pair.b, report).run())
        val record = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals(3, record.getValue("steps").jsonArray.size)
        assertEquals("deleted", record.getValue("cleanup_after_failure").jsonPrimitive.content)
        assertEquals(1, pair.deletions)
    }

    @Test
    fun aStalledObserverIsStoppedAndReapedWithoutWaitingForStdout(@TempDir directory: File) = runTest {
        var stopped = false
        var reaped = false
        val stalled = object : Process() {
            override fun getOutputStream(): java.io.OutputStream = error("unexpected stdin")
            override fun getInputStream(): java.io.InputStream = error("blocked stdout")
            override fun getErrorStream(): java.io.InputStream = error("inherited stderr")
            override fun waitFor(): Int = error("unbounded wait")
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                assertTrue(unit.toSeconds(timeout) in 1L..30L)
                reaped = stopped
                return stopped
            }
            override fun exitValue(): Int = if (stopped) 1 else throw IllegalThreadStateException()
            override fun destroy() { stopped = true }
        }
        val failure = runCatching { observeReplica(directory) { stalled } }.exceptionOrNull()
        assertEquals("Snapshot observer timed out", failure?.message)
        assertTrue(stopped && reaped)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun afterALostTransferReplyOnlyTheConfirmedWriterIsCleaned(@TempDir directory: File) = runTest {
        val pair = Pairing(fail = 0)
        val source = object : MoveHost by pair.a {
            override suspend fun transfer(scratch: Scratch, target: String): Ownership {
                pair.a.transfer(scratch, target)
                error("reply lost after commit")
            }
        }
        val file = directory.resolve("record.json")
        assertFalse(MoveCheckDriver(source, pair.b, MoveReport(file) {}).run())
        val result = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals("deleted", result.getValue("cleanup_after_failure").jsonPrimitive.content)
        assertEquals("b", pair.owner.holder)
        assertEquals(1, pair.deletions)
    }

    @Test
    fun conflictingOwnershipAfterTransferNeverDeletesEitherCopy(@TempDir directory: File) = runTest {
        val pair = Pairing(fail = 0)
        val target = object : MoveHost by pair.b {
            override suspend fun owner(scratch: Scratch) = Ownership("a", 1)
            override suspend fun snapshot(scratch: Scratch): Replica {
                check(pair.owner.holder == "a")
                return pair.b.snapshot(scratch)
            }
        }
        val file = directory.resolve("record.json")
        assertFalse(MoveCheckDriver(pair.a, target, MoveReport(file) {}).run())
        val result = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals("timed_out", result.getValue("cleanup_after_failure").jsonPrimitive.content)
        assertEquals("b", pair.owner.holder)
        assertEquals(0, pair.deletions)
    }

    private class Pairing(val fail: Int, val abort: Boolean = false, val missingMemory: Boolean = false) {
        val a = Fake("a")
        val b = Fake("b")
        var deletions = 0
        var owner = Ownership("a", 1)
        var fact = ""
        var memory = ""
        val drain = CompletableDeferred<Unit>()

        inner class Fake(val id: String) : MoveHost {
            private val requests = mutableListOf<String>()

            override suspend fun receipt() = MoveReceipt(
                id, "shared", if (fail == 1) emptySet() else setOf("a", "b"),
                if (fail == 2) "unknown" else "letta-code@1+lcp:" + "a".repeat(64),
            )

            override suspend fun createAgent() = Scratch("created", "", "scratch")

            override suspend fun createConversation(scratch: Scratch) = "conversation"

            override suspend fun adopt(scratch: Scratch): Ownership {
                check(fail != 3)
                return owner
            }

            override suspend fun owner(scratch: Scratch): Ownership? = owner.takeUnless { fail == 5 }

            override suspend fun transfer(scratch: Scratch, target: String): Ownership {
                check(fail != 6)
                if (id == "b") drainSlowTurn()
                owner = Ownership(target, owner.epoch + 1)
                return owner
            }

            private fun drainSlowTurn() {
                if (drain.complete(Unit) && abort) throw QuiesceTimeout()
            }

            override suspend fun turn(scratch: Scratch, text: String) {
                check(fail != 4)
                if (text.startsWith("Remember")) fact = text
                if (fail == 12 && owner.epoch == 3L) error("no return turn")
                requests += if (fail == 8) text else "$text $fact $memory"
                if (text == "MOVE_CHECK_SLOW") drain.await()
            }

            override suspend fun refusal(scratch: Scratch) =
                if (fail == 9) "accepted" else "not_holder: agent lives on ${owner.holder}"

            override suspend fun remember(scratch: Scratch, value: String) {
                memory = value
                turn(scratch, "Save the move check marker in your memory")
            }

            override suspend fun snapshot(scratch: Scratch): Replica {
                val block = memory.takeUnless { missingMemory && id == "b" }
                val epochs = (1L..owner.epoch).toList()
                val observed = if (fail == 10 && epochs.size == 2) listOf(1L, 2L, 2L) else epochs
                return Replica(listOf("hash"), observed, "digest", if (fail == 7) null else "digest", fail != 11, block)
            }

            override suspend fun prompts() = requests.toList()

            override suspend fun delete(scratch: Scratch) {
                deletions++
                check(fail != 13 && id == owner.holder)
            }
        }
    }
}
