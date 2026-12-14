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
    fun unreadableGenesisDoesNotSilentlyFoundAnotherConstellation() {
        val target = directory.resolve("genesis-v1.txt").toFile()
        target.writeText("incomplete")
        assertFailsWith<IllegalArgumentException> {
            CoreGenesisFile(directory.toFile()).loadOrCreate { error("invalid state must not be overwritten") }
        }
        assertEquals("incomplete", target.readText())
    }
}
