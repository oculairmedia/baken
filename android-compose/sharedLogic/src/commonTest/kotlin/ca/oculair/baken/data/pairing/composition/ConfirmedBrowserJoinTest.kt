package ca.oculair.baken.data.pairing.composition

import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.PairedHostStore
import ca.oculair.baken.data.pairing.PairingRedeemer
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.pairing.join.JoinChannel
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.JoinFrame
import ca.oculair.baken.data.pairing.join.JoinListener
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.join.machine.BrowserJoin
import ca.oculair.baken.data.pairing.join.machine.BrowserJoinState
import ca.oculair.baken.data.transport.identity.TransportPeerId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

class ConfirmedBrowserJoinTest {
    private val session = ConfirmedHostSession()
    private val device = TransportPeerId(JoinFixtures.browser.hex)
    private val primary = TransportPeerId(JoinFixtures.host.hex)
    private val target = TransportPeerId(JoinFixtures.otherHost.hex)

    @Test
    fun bothReviewedHostsBelongToTheListenerIdentityOnlyAfterSave() = runTest {
        val first = Login()
        first.stage = {
            assertTrue(first.listenerClosed && first.channelClosed)
            assertFalse(first.join.state.value is BrowserJoinState.Admitted)
            assertTrue(session.observe(device).first().isEmpty())
        }
        first.join.run()
        assertIs<BrowserJoinState.Admitted>(first.join.state.value)
        assertEquals(listOf(PairedHost(primary.value, primary.value)), first.saved)
        Login(JoinFixtures.otherHost).join.run()
        val hosts = session.observe(device).first()
        assertTrue(session.isCurrent(device, hosts.getValue(primary), hosts.getValue(target)))
        assertTrue(session.observe(primary).first().isEmpty())
    }

    @Test
    fun aDifferentAdmittingPeerOrRefusalNeverReachesStorage() = runTest {
        val different = Login().apply { terminalHost = JoinFixtures.otherHost }
        different.join.run()
        assertIs<BrowserJoinState.Expired>(different.join.state.value)
        val denied = Login().apply { terminal = JoinFrame.Refused }
        denied.join.run()
        assertIs<BrowserJoinState.Refused>(denied.join.state.value)
        assertTrue(different.saved.isEmpty() && denied.saved.isEmpty())
        assertTrue(session.observe(device).first().isEmpty())
    }

    @Test
    fun mismatchedListenerOrKeyReplacementDuringPreparationCannotSignIn() = runTest {
        for (changeDuringSave in listOf(false, true)) {
            val login = Login()
            if (changeDuringSave) login.stage = { login.identity = JoinFixtures.otherHost }
            else login.identity = JoinFixtures.otherHost
            assertFailsWith<IllegalStateException> { login.join.run() }
            assertFalse(login.join.state.value is BrowserJoinState.Admitted)
            assertTrue(login.saved.isEmpty())
            assertTrue(session.observe(device).first().isEmpty())
            assertTrue(session.observe(target).first().isEmpty())
        }
    }

    @Test
    fun forgetWhileComparingAndClearWhileSavingPreventLateActivation() = runTest {
        val forgotten = Login().apply { beforeDecision = { session.forget(primary) } }
        assertFailsWith<IllegalStateException> { forgotten.join.run() }
        val cleared = Login().apply { stage = { session.clear() } }
        assertFailsWith<IllegalStateException> { cleared.join.run() }
        assertTrue(forgotten.saved.isEmpty() && cleared.saved.isEmpty())
        assertTrue(session.observe(device).first().isEmpty())
    }

    @Test
    fun aFailedWriteDoesNotPublishSuccessOrInvalidateAnExistingHost() = runTest {
        Login().join.run()
        val login = Login(JoinFixtures.otherHost).apply { failWrite = true }
        assertFailsWith<IllegalStateException> { login.join.run() }
        assertFalse(login.join.state.value is BrowserJoinState.Admitted)
        assertEquals(setOf(primary), session.observe(device).first().keys)
    }

    @Test
    fun cancellationEvenDuringNonCancellablePreparationDoesNotCommit() = runTest {
        val pause = Pause()
        val login = Login().apply { stage = pause::hold }
        val job = launch { login.join.run() }
        pause.entered.await()
        job.cancel()
        pause.release.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(login.saved.isEmpty())
        assertFalse(login.join.state.value is BrowserJoinState.Admitted)
        assertTrue(session.observe(device).first().isEmpty())
    }

    @Test
    fun laterLoginWinsEvenIfThePreviousLoginFinishesLastOnADifferentHost() = runTest {
        val pause = Pause()
        val old = Login().apply { stage = pause::hold }
        val pending = async { assertFailsWith<IllegalStateException> { old.join.run() } }
        pause.entered.await()
        try {
            Login(JoinFixtures.otherHost).join.run()
        } finally {
            pause.release.complete(Unit)
        }
        pending.await()
        assertTrue(old.saved.isEmpty())
        assertEquals(setOf(target), session.observe(device).first().keys)
    }

    private class Pause {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun hold() = withContext(NonCancellable) {
            entered.complete(Unit)
            release.await()
        }
    }

    private inner class Login(private val host: JoinNodeId = JoinFixtures.host) : PairingPorts, PairingNetwork, JoinListener {
        override val confirmedHosts = session
        override val deviceName = "Browser"
        override val adminRpc = null
        override val network: PairingNetwork get() = this
        override val qrEncoder: QrEncoder get() = error("unused")
        override val hostStore = PairedHostStore { error("raw save") }
        override val self = JoinFixtures.browser
        var identity = self
        var terminalHost = host
        var terminal: JoinFrame = JoinFrame.Admitted()
        var beforeDecision: () -> Unit = {}
        var stage: suspend () -> Unit = {}
        var failWrite = false
        var listenerClosed = false
        var channelClosed = false
        val saved = mutableListOf<PairedHost>()

        val join = BrowserJoin(
            listen = { PairingComposition(this).browserListener({ this }, ::prepare) },
            onAdmitted = { error("unbound callback") },
            displayName = deviceName,
            randomBytes = { JoinFixtures.counting(0) },
            nowSec = { JoinFixtures.NOW_SEC },
        )

        private suspend fun prepare(paired: PairedHost): () -> Unit {
            stage()
            return {
                check(!failWrite)
                saved += paired
            }
        }

        override fun nowMs() = JoinFixtures.NOW_SEC * 1_000

        override suspend fun loadIdentityKey() = identity.bytes()

        override fun nodeIdOf(secretKey: ByteArray) = secretKey.toHexString()

        override fun redeemer(identityKey: suspend () -> ByteArray): PairingRedeemer = error("unused")

        override suspend fun close() {
            listenerClosed = true
        }

        override suspend fun accept(): JoinChannel = object : JoinChannel {
            override var remote = host
            private var received = 0

            override suspend fun receive(): String? = when (++received) {
                1 -> JoinFrame.encode(JoinFrame.Welcome(JoinFixtures.nonce.text, JoinFixtures.hostNonce.text))
                2 -> {
                    beforeDecision()
                    remote = terminalHost
                    JoinFrame.encode(terminal)
                }
                else -> null
            }

            override suspend fun send(frame: String): Unit = error("unexpected send")

            override suspend fun close() {
                channelClosed = true
            }
        }
    }
}
