package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.SignedMembershipOp
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

class CoreIdentityBootstrapTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun networkedCoreHasItsOwnStableIdentityAndLeavesTheDiagnosticKeyAlone() = runTest {
        val seed = ByteArray(32) { it.toByte() }
        val keys = com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore(seed)
        val network = keys.forCoreEndpoint(true)
        val derived = network.loadOrCreate()
        assertEquals("0d962141913da0e3afafc595ee964e0b9a4a479178832a2338c67f27ad904adf", derived.toHexString())
        assertContentEquals(derived, network.loadOrCreate())
        assertFalse(derived.contentEquals(seed))
        assertContentEquals(seed, keys.forCoreEndpoint(false).loadOrCreate())
    }

    @Test
    fun identityActivationIsExplicitAndThePropertyTakesPrecedence() {
        assertFalse(CoreNodeLaunch.networkRequested(null, null))
        assertFalse(CoreNodeLaunch.networkRequested("identity", "network"))
        assertFalse(CoreNodeLaunch.networkRequested("off", "network"))
        assertTrue(CoreNodeLaunch.networkRequested("network", null))
        assertTrue(CoreNodeLaunch.networkRequested(null, "network"))
        assertFalse(CoreNodeLaunch.identityRequested(null, null))
        assertFalse(CoreNodeLaunch.identityRequested("true", null))
        assertFalse(CoreNodeLaunch.identityRequested("off", "identity"))
        assertTrue(CoreNodeLaunch.identityRequested("identity", null))
        assertTrue(CoreNodeLaunch.identityRequested(null, "identity"))
    }

    @Test
    fun identityResetWaitsForTheRunningNodeToStop() = runTest {
        val shutdown = CompletableDeferred<Unit>()
        val reset = CompletableDeferred<Unit>()
        CoreNodeLaunch.resetIdentity(this, shutdown::await) { reset.complete(Unit) }
        assertFalse(reset.isCompleted)

        shutdown.complete(Unit)
        reset.await()
    }

    @Test
    fun identityResetWithoutDiagnosticsIsSynchronous() = runTest {
        var reset = false
        CoreNodeLaunch.resetIdentity(this, null) { reset = true }
        assertTrue(reset)
    }

    @Test
    fun persistedGenesisIsReusedWithoutSigningAgain() {
        val first = SignedMembershipOp("00".repeat(32), byteArrayOf(1, 2, 3))
        CoreGenesisFile(directory.toFile()).loadOrCreate { first }

        val saved = CoreGenesisFile(directory.toFile()).loadOrCreate { error("genesis was already signed") }
        assertEquals(first.opId, saved.opId)
        assertContentEquals(first.envelope, saved.envelope)
    }

    @Test
    fun existingStoreWithoutGenesisRequiresItsOriginalBootstrap() {
        directory.resolve("node.sqlite").toFile().writeText("existing")
        val file = CoreGenesisFile(directory.toFile())
        assertFailsWith<IllegalStateException> {
            file.loadOrCreate { SignedMembershipOp("00".repeat(32), byteArrayOf(1)) }
        }
        assertFalse(directory.resolve("genesis-v1.txt").toFile().exists())
        assertEquals("existing", directory.resolve("node.sqlite").toFile().readText())
    }

    @Test
    fun signedBootstrapCannotReplaceTheSavedGenesisOrPublishOnFailedStart() = runTest {
        val file = CoreGenesisFile(directory.toFile())
        val first = SignedMembershipOp("00".repeat(32), byteArrayOf(1, 2, 3))
        var stopped = false
        assertFailsWith<IllegalStateException> {
            file.startWithGenesis(first, { "started" }, { stopped = true }) { error("inactive host") }
        }
        assertTrue(stopped)
        assertFalse(directory.resolve("genesis-v1.txt").toFile().exists())
        val unexpectedStop: suspend () -> Unit = { error("unexpected stop") }
        assertEquals("started", file.startWithGenesis(first, { "started" }, unexpectedStop) { assertEquals("started", it) })
        assertEquals("reopened", file.startWithGenesis(first, { "reopened" }, unexpectedStop) { assertEquals("reopened", it) })
        for (conflict in listOf(first.copy(opId = "11".repeat(32)), first.copy(envelope = byteArrayOf(9)))) {
            assertFailsWith<IllegalArgumentException> {
                file.startWithGenesis(conflict, { error("unexpected start") }, unexpectedStop) { error("unexpected validation") }
            }
        }
        val saved = file.loadOrCreate { error("genesis was already signed") }
        assertEquals(first.opId, saved.opId)
        assertContentEquals(first.envelope, saved.envelope)
    }

    @Test
    fun failedMarkerPublicationStopsTheHostAndPreservesTheExistingMarker() = runTest {
        val marker = directory.resolve("genesis-v1.txt").toFile()
        val genesis = SignedMembershipOp("00".repeat(32), byteArrayOf(1))
        var stopped = false
        assertFailsWith<IllegalStateException> {
            CoreGenesisFile(directory.toFile()).startWithGenesis(genesis, { "started" }, { stopped = true }) {
                marker.writeText("concurrent identity")
            }
        }
        assertTrue(stopped)
        assertEquals("concurrent identity", marker.readText())
    }

    @Test
    fun unreadableGenesisDoesNotSilentlyFoundAnotherConstellation() {
        val target = directory.resolve("genesis-v1.txt").toFile()
        target.writeText("incomplete")
        assertFailsWith<IllegalArgumentException> {
            CoreGenesisFile(directory.toFile()).loadOrCreate { error("invalid state must not be overwritten") }
        }
        assertEquals("incomplete", target.readText())
    }
}
