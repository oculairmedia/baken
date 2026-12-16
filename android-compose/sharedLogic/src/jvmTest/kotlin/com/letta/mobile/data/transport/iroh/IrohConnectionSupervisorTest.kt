package com.letta.mobile.data.transport.iroh

import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.TelemetryRecorder
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class IrohConnectionSupervisorTest {
    private val configA = IrohConnectConfig("iroh://ticket-a", "token", "device", "client")
    private val configB = IrohConnectConfig("iroh://ticket-b", "token", "device", "client")

    @Test
    fun concurrentReadyCallersShareOneDial() = runTest {
        var dials = 0
        val gate = CompletableDeferred<Unit>()
        val supervisor = supervisor(config = { configA }) {
            dials += 1
            gate.await()
            fakeHandle(it, "a")
        }

        val first = async { supervisor.ready() }
        val second = async { supervisor.ready() }
        runCurrent()
        assertEquals(1, dials)

        gate.complete(Unit)
        advanceUntilIdle()
        assertSame(first.await(), second.await())
        assertEquals(1, dials)
    }

    @Test
    fun connectionLostDegradesThenAutomaticallyRedialsToReady() = runTest {
        var dials = 0
        val supervisor = supervisor(config = { configA }) {
            dials += 1
            fakeHandle(it, "dial-$dials")
        }

        val first = supervisor.ready()
        supervisor.onConnectionLost("idle_timeout")
        runCurrent()
        assertIs<IrohConnectionState.Degraded>(supervisor.state.value)

        advanceTimeBy(500)
        advanceUntilIdle()
        val ready = assertIs<IrohConnectionState.Ready>(supervisor.state.value)
        assertTrue(ready.handle.sessionId != first.sessionId)
        assertEquals(2, dials)
    }


    @Test
    fun recoveryMeasuresOneOutageAcrossBackoffFailedDialAndHandshakeWithoutPrivateFields() = runTest {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            var dials = 0
            val supervisor = supervisor(config = { configA }) {
                dials++
                if (dials == 2) {
                    delay(20.milliseconds)
                    error("private-host dial failure")
                }
                delay(30.milliseconds)
                fakeHandle(it, "private-session")
            }
            val first = supervisor.ready()
            assertTrue(recorder.recoveries().isEmpty())
            advanceTimeBy(70)
            supervisor.onConnectionLost("private-host lost", first)
            assertNotSame(first, supervisor.ready())
            supervisor.onConnectionLost("private-host duplicate", first)
            supervisor.close("private-host shutdown")
            assertEquals(3, dials)
        }
        val recovery = recorder.recoveries().single()
        // The initial dial and the time spent connected are outside the outage.
        assertEquals(500L + 20L + 1_000L + 30L, recovery.durationMs)
        assertEquals(setOf("carrier"), recovery.attrs.keys)
        assertEquals("direct", recovery.attrs.getValue("carrier").toString())
        assertTrue(recorder.snapshot().none { "private-" in it.toLine() || configA.baseShimUrl in it.toLine() })
    }

    @Test
    fun cancelledDialCannotInstallOrCountItsLateResultOnTheSameConfiguration() = runTest {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            var dials = 0
            val supervisor = supervisor(config = { configA }) {
                dials++
                val attempt = dials
                if (attempt == 2) withContext(NonCancellable) { delay(250.milliseconds) }
                if (attempt == 3) delay(500.milliseconds)
                fakeHandle(it, "attempt-$attempt")
            }
            supervisor.onConnectionLost("lost", supervisor.ready())
            advanceTimeBy(500)
            runCurrent()
            assertEquals(2, dials)
            supervisor.disconnect("private-disconnect")
            assertEquals("attempt-3", supervisor.ready().sessionId)
            supervisor.close()
        }
        assertTrue(recorder.recoveries().isEmpty())
        assertTrue(recorder.snapshot().none { "private-disconnect" in it.toLine() })
    }

    @Test
    fun replacingTheConfigurationDuringBackoffDoesNotCountAsRecovery() = runTest {
        val recorder = TelemetryRecorder()
        Telemetry.installRecorder(recorder).use {
            var config = configA
            val supervisor = supervisor(config = { config }) { fakeHandle(it, "private-session") }
            supervisor.onConnectionLost("lost", supervisor.ready())
            config = configB
            supervisor.refreshConfig()
            assertEquals(configB, supervisor.ready().config)
            assertTrue(recorder.recoveries().isEmpty())
            advanceTimeBy(10_000) // a stable session resets the rapid-close backoff
            supervisor.onConnectionLost("lost again")
            supervisor.ready()
            supervisor.close()
        }
        assertEquals(500L, recorder.recoveries().single().durationMs)
    }

    private fun TelemetryRecorder.recoveries() =
        snapshot().filter { it.tag == "IrohSupervisor" && it.name == "reconnect.ready" }

    @Test
    fun connectionLostInvalidatesReadyHandleBeforeRetry() = runTest {
        var dials = 0
        val supervisor = supervisor(config = { configA }) {
            dials += 1
            fakeHandle(it, "dial-$dials")
        }

        val first = supervisor.ready()
        supervisor.onConnectionLost("admin_rpc_failed")
        val retry = async { supervisor.ready() }
        runCurrent()

        assertIs<IrohConnectionState.Degraded>(supervisor.state.value)
        assertTrue(!retry.isCompleted)
        advanceTimeBy(500)
        advanceUntilIdle()
        val second = retry.await()

        assertNotSame(first, second)
        assertEquals("dial-2", second.sessionId)
        assertEquals(2, dials)
    }

    @Test
    fun revokedSessionCannotRedialOrStopADifferentGeneration() = runTest {
        var dials = 0
        val closed = mutableListOf<String>()
        val supervisor = supervisor(config = { configA }) {
            dials++
            fakeHandle(it, "same-ticket") { reason -> closed.add(reason) }
        }
        val current = supervisor.ready()
        supervisor.onPeerRefused(current.copy())
        assertIs<IrohConnectionState.Ready>(supervisor.state.value)
        supervisor.onPeerRefused(current)
        supervisor.onConnectionLost("reader_exit", current)
        advanceUntilIdle()
        assertIs<IrohConnectionState.AuthFailed>(supervisor.state.value)
        assertEquals(listOf("auth_failed"), closed)
        assertEquals(1, dials)
    }

    @Test
    fun refusalBeforeInstallationWinsOverAnOrdinaryTransportLoss() = runTest {
        var dials = 0
        lateinit var connection: IrohConnectionSupervisor
        connection = supervisor(config = { configA }) {
            dials++
            val pending = fakeHandle(it, "revoked")
            connection.onPeerRefused(pending)
            connection.onConnectionLost("reader_exit", pending)
            pending
        }
        assertFailsWith<IllegalStateException> { connection.ready() }
        advanceUntilIdle()
        assertIs<IrohConnectionState.AuthFailed>(connection.state.value)
        assertEquals(1, dials)
    }

    @Test
    fun authFailureBecomesTerminalAndDoesNotRedial() = runTest {
        var dials = 0
        val supervisor = supervisor(config = { configA }) {
            dials += 1
            throw IrohAuthFailure("bad token")
        }

        val error = assertFailsWith<IllegalStateException> {
            supervisor.ready(timeout = 100.milliseconds)
        }
        runCurrent()
        advanceTimeBy(5_000)
        advanceUntilIdle()

        assertTrue(error.message.orEmpty().contains("bad token"))
        assertIs<IrohConnectionState.AuthFailed>(supervisor.state.value)
        assertEquals(1, dials)
    }

    /** letta-mobile-by4vm.121.11: the on-device runtime's single launch is over; redialling every 8 s fixes nothing. */
    @Test
    fun terminalDialFailureStopsRedialingAndFailsReadyAtOnce() = runTest {
        var dials = 0
        val supervisor = supervisor(config = { configA }) {
            dials += 1
            throw IllegalStateException("dial failed", TerminalFailure("On-device runtime stopped. Restart the app."))
        }

        assertFailsWith<IllegalStateException> { supervisor.ready(timeout = 100.milliseconds) }
        runCurrent()
        advanceTimeBy(60_000)
        advanceUntilIdle()

        assertEquals(1, dials, "no redial after a terminal failure")
        val failed = assertIs<IrohConnectionState.Failed>(supervisor.state.value)
        assertEquals("dial failed", failed.reason)
        val again = assertFailsWith<IllegalStateException> { supervisor.ready(timeout = 180_000.milliseconds) }
        assertEquals("dial failed", again.message, "a later caller fails at once with the reason, not after its timeout")
        assertEquals(1, dials)
    }

    @Test
    fun terminalFailureClearsWhenTheConfigChanges() = runTest {
        var config = configA
        var dials = 0
        val supervisor = supervisor(config = { config }) {
            dials += 1
            if (it == configA) throw TerminalFailure("runtime stopped")
            fakeHandle(it, "b")
        }
        assertFailsWith<IllegalStateException> { supervisor.ready(timeout = 100.milliseconds) }
        runCurrent()

        config = configB
        supervisor.refreshConfig()
        assertEquals("b", supervisor.ready(timeout = 1_000.milliseconds).sessionId)
        assertEquals(2, dials)
    }

    private class TerminalFailure(message: String) :
        IllegalStateException(message),
        com.letta.mobile.data.transport.TerminalConnectionFailure

    @Test
    fun zeroTimeoutStillStartsDial() = runTest {
        var dials = 0
        val supervisor = supervisor(config = { configA }) {
            dials++
            fakeHandle(it, "dial")
        }
        assertFailsWith<IllegalStateException> { supervisor.ready(timeout = 0.milliseconds) }
        runCurrent()
        assertEquals(1, dials)
        supervisor.close()
    }

    @Test
    fun timeoutUsesVirtualTimeAcrossRetries() = runTest {
        val supervisor = supervisor(config = { configA }) { throw IllegalStateException("no route") }
        val started = testScheduler.currentTime
        val error = assertFailsWith<IllegalStateException> { supervisor.ready(timeout = 1_200.milliseconds) }
        assertEquals(1_200L, testScheduler.currentTime - started)
        assertEquals("App Server connection not ready after 1200ms: no route", error.message)
        supervisor.close()
    }

    @Test
    fun readyRespectsScheduledBackoffAfterFailure() = runTest {
        var dials = 0
        val supervisor = supervisor(config = { configA }) {
            dials += 1
            if (dials == 1) throw IllegalStateException("temporary outage")
            fakeHandle(it, "dial-$dials")
        }

        assertFailsWith<IllegalStateException> {
            supervisor.ready(timeout = 1.milliseconds)
        }
        assertEquals(1, dials)

        val retry = async { supervisor.ready(timeout = 2_000.milliseconds) }
        runCurrent()
        advanceTimeBy(499)
        runCurrent()
        assertEquals(1, dials)
        assertTrue(!retry.isCompleted)

        advanceTimeBy(1)
        advanceUntilIdle()
        assertEquals("dial-2", retry.await().sessionId)
        assertEquals(2, dials)
    }

    @Test
    fun readyAtElapsedBackoffDoesNotWaitAnotherBackoff() = runTest {
        var dials = 0
        val supervisor = supervisor(config = { configA }) {
            dials++
            fakeHandle(it, "dial-$dials")
        }
        supervisor.ready()
        supervisor.onConnectionLost("test_loss")
        runCurrent()
        advanceTimeBy(500)
        assertEquals("dial-2", supervisor.ready(timeout = 10.milliseconds).sessionId)
        assertEquals(500L, testScheduler.currentTime)
        assertEquals(2, dials)
        supervisor.close()
    }

    @Test
    fun disconnectAllowsLaterReconnect() = runTest {
        var dials = 0
        val closed = mutableListOf<String>()
        val supervisor = supervisor(config = { configA }) {
            dials += 1
            fakeHandle(it, "dial-$dials") { reason -> closed += reason }
        }

        val first = supervisor.ready()
        supervisor.disconnect("user_disconnect")
        advanceUntilIdle()
        assertIs<IrohConnectionState.Disconnected>(supervisor.state.value)

        val second = supervisor.ready()

        assertNotSame(first, second)
        assertEquals("dial-2", second.sessionId)
        assertEquals(listOf("user_disconnect"), closed)
    }

    @Test
    fun readerExitClosesStaleHandleOnceDegradesAndRedials() = runTest {
        var dials = 0
        val closed = mutableListOf<String>()
        val supervisor = supervisor(config = { configA }) {
            dials += 1
            fakeHandle(it, "dial-$dials") { reason -> closed += reason }
        }

        supervisor.ready()
        supervisor.onConnectionLost("reader_stopped:Stream")
        supervisor.onConnectionLost("reader_stopped:Control")
        runCurrent()

        assertEquals(listOf("reader_stopped:Stream"), closed)
        assertIs<IrohConnectionState.Degraded>(supervisor.state.value)

        advanceTimeBy(500)
        advanceUntilIdle()

        val ready = assertIs<IrohConnectionState.Ready>(supervisor.state.value)
        assertEquals("dial-2", ready.handle.sessionId)
        assertEquals(2, dials)
    }

    @Test
    fun staleConnectionLossForSupersededHandleIsIgnored() = runTest {
        // letta-mobile-r3i1z: a dead transport reports its loss up to twice
        // (close watcher + reader exit) and the SECOND report lands after the
        // supervisor has already redialed. It must be attributed to the dead
        // handle and IGNORED — not treated as a loss of the healthy new
        // connection (which used to tear down the redialed handle and the
        // observer-ingestion collector that had just re-armed against it).
        var dials = 0
        val closed = mutableListOf<String>()
        val supervisor = supervisor(config = { configA }) {
            dials += 1
            val sessionId = "dial-$dials"
            fakeHandle(it, sessionId) { reason -> closed += "$sessionId:$reason" }
        }

        val first = supervisor.ready()
        // Genuine loss of dial-1 (attributed) -> degrade + automatic redial.
        supervisor.onConnectionLost("connection_closed: timed out", first)
        runCurrent()
        assertIs<IrohConnectionState.Degraded>(supervisor.state.value)
        advanceTimeBy(500)
        advanceUntilIdle()
        assertEquals("dial-2", assertIs<IrohConnectionState.Ready>(supervisor.state.value).handle.sessionId)

        // dial-1's late duplicate loss report (triggered by closing it) lands
        // AFTER the redial completed: stale, must not touch dial-2.
        supervisor.onConnectionLost("reader_stopped:Stream", first)
        advanceUntilIdle()

        val still = assertIs<IrohConnectionState.Ready>(supervisor.state.value)
        assertEquals("dial-2", still.handle.sessionId)
        assertEquals(2, dials)
        assertTrue(closed.none { it.startsWith("dial-2") }, "healthy redialed handle must not be closed; closed=$closed")

        // Unattributed losses (legacy callers) keep today's behavior: they DO
        // invalidate whatever is current.
        supervisor.onConnectionLost("legacy_unattributed")
        runCurrent()
        assertIs<IrohConnectionState.Degraded>(supervisor.state.value)
    }

    @Test
    fun lossForDialedHandleBeforeReadyAbortsInstallInsteadOfGoingReadyOnDeadConnection() = runTest {
        // letta-mobile-r3i1z (review follow-up): a freshly dialed handle can report
        // a loss in the window AFTER dial() publishes it (its onConnectionLost is
        // wired at construction) but BEFORE the supervisor installs it as Ready.
        // That loss must ABORT the install (close + redial) — not be dropped as
        // "stale" — otherwise the supervisor goes Ready on an already-dead
        // connection and observer/admin traffic attaches to it until some later
        // failure forces another reconnect.
        var dials = 0
        val closed = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        lateinit var dial1: IrohConnectionHandle
        val supervisor = supervisor(config = { configA }) { config ->
            dials += 1
            val sessionId = "dial-$dials"
            val handle = fakeHandle(config, sessionId) { reason -> closed += "$sessionId:$reason" }
            if (dials == 1) {
                dial1 = handle
                gate.await() // hold dial-1 open: the handle exists but isn't installed yet
            }
            handle
        }

        val ready = async { runCatching { supervisor.ready() } }
        runCurrent() // dial-1's dialer is suspended at the gate; dial1 exists, not yet Ready

        // Its connection dies in the publish->install window: attributed loss for a
        // handle that is not (yet) the current handle.
        supervisor.onConnectionLost("connection_closed: timed out", dial1)
        runCurrent()

        // Release the dial: the install must detect the recorded loss and abort.
        gate.complete(Unit)
        runCurrent()
        assertTrue(
            closed.contains("dial-1:lost_before_ready"),
            "dead dial-1 handle must be closed, not installed as Ready; closed=$closed",
        )

        advanceTimeBy(500)
        advanceUntilIdle()
        val readyState = assertIs<IrohConnectionState.Ready>(supervisor.state.value)
        assertEquals("dial-2", readyState.handle.sessionId, "must redial to a live connection")
        assertEquals(2, dials)
        ready.cancel()
    }

    @Test
    fun configChangeCancelsInFlightDialAndStartsNewConfig() = runTest {
        var config = configA
        val firstDialGate = CompletableDeferred<Unit>()
        val seenConfigs = mutableListOf<IrohConnectConfig>()
        val supervisor = supervisor(config = { config }) {
            seenConfigs += it
            if (it == configA) firstDialGate.await()
            fakeHandle(it, it.baseShimUrl)
        }

        val first = async { supervisor.ready() }
        runCurrent()
        config = configB
        supervisor.refreshConfig()
        val second = async { supervisor.ready() }
        runCurrent()
        firstDialGate.complete(Unit)
        advanceUntilIdle()

        assertEquals("iroh://ticket-b", first.await().sessionId)
        assertEquals("iroh://ticket-b", second.await().sessionId)
        assertEquals(listOf(configA, configB), seenConfigs)
        val ready = assertIs<IrohConnectionState.Ready>(supervisor.state.value)
        assertEquals(configB, ready.handle.config)
    }

    @Test
    fun readyTimeoutThrowsWhenDialerKeepsFailing() = runTest {
        val supervisor = supervisor(config = { configA }) {
            throw IllegalStateException("no route")
        }

        val error = assertFailsWith<IllegalStateException> {
            supervisor.ready(timeout = 1_200.milliseconds)
        }
        assertTrue(error.message.orEmpty().contains("App Server connection not ready after 1200ms"))
        supervisor.close("test_done")
    }

    @Test
    fun backoffSequenceIsBounded() {
        val policy = IrohConnectionSupervisor.BackoffPolicy(initialMs = 500, maxMs = 8_000, jitterMs = 0)
        val delays = (1..8).map { attempt -> policy.delayMs(attempt) { 0 } }
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 8_000L, 8_000L, 8_000L), delays)
    }

    @Test
    fun unstableBackoffRisesPastTheStableCeiling() {
        val policy = IrohConnectionSupervisor.BackoffPolicy(initialMs = 500, maxMs = 8_000, jitterMs = 0, unstableMaxMs = 30_000)
        val delays = (5..8).map { attempt -> policy.delayMs(attempt, unstable = true) { 0 } }
        assertEquals(listOf(8_000L, 16_000L, 30_000L, 30_000L), delays)
    }

    /**
     * The host accepts the dial and closes the session at once (an auth rate limit). The first loss
     * redials at the base delay; after that each redial waits longer than the last instead of starting
     * again at the first attempt after every connect.
     */
    @Test
    fun sessionsClosedRightAfterConnectBackOff() = runTest {
        val dialTimes = mutableListOf<Long>()
        val supervisor = supervisor(config = { configA }) {
            dialTimes += testScheduler.currentTime
            fakeHandle(it, "dial-${dialTimes.size}")
        }

        supervisor.ready()
        repeat(7) {
            supervisor.onConnectionLost("auth_rate_limited")
            advanceUntilIdle()
            assertIs<IrohConnectionState.Ready>(supervisor.state.value)
        }

        val gaps = dialTimes.zipWithNext { earlier, later -> later - earlier }
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L), gaps)
        supervisor.close("test_done")
    }

    @Test
    fun aSessionThatStayedUpResetsTheBackoff() = runTest {
        val dialTimes = mutableListOf<Long>()
        val supervisor = supervisor(config = { configA }) {
            dialTimes += testScheduler.currentTime
            fakeHandle(it, "dial-${dialTimes.size}")
        }

        supervisor.ready()
        repeat(3) {
            supervisor.onConnectionLost("closed")
            advanceUntilIdle()
        }
        advanceTimeBy(10_000)
        supervisor.onConnectionLost("idle_timeout")
        advanceUntilIdle()

        val gaps = dialTimes.zipWithNext { earlier, later -> later - earlier }
        assertEquals(listOf(500L, 1_000L, 2_000L, 10_500L), gaps)
        supervisor.close("test_done")
    }

    @Test
    fun configChangeClosesOldHandleAndRedials() = runTest {
        var config = configA
        val closed = mutableListOf<String>()
        val supervisor = supervisor(config = { config }) {
            fakeHandle(it, it.baseShimUrl) { reason -> closed += "${it.baseShimUrl}:$reason" }
        }

        val first = supervisor.ready()
        config = configB
        supervisor.refreshConfig()
        advanceUntilIdle()

        val readyState = assertIs<IrohConnectionState.Ready>(supervisor.state.value)
        assertEquals(configB, readyState.handle.config)
        val second = readyState.handle

        assertTrue(first.sessionId != second.sessionId)
        assertEquals(listOf("iroh://ticket-a:config_changed"), closed)
        assertEquals("iroh://ticket-b", second.sessionId)
    }

    private fun TestScope.supervisor(
        config: () -> IrohConnectConfig?,
        dialer: suspend (IrohConnectConfig) -> IrohConnectionHandle,
    ): IrohConnectionSupervisor = IrohConnectionSupervisor(
        scope = this,
        configProvider = config,
        dialer = dialer,
        backoffPolicy = IrohConnectionSupervisor.BackoffPolicy(initialMs = 500, maxMs = 8_000, jitterMs = 0),
        randomJitterMs = { 0 },
        timeSource = testScheduler.timeSource,
    )

    private fun fakeHandle(
        config: IrohConnectConfig,
        sessionId: String,
        close: suspend (String) -> Unit = {},
    ): IrohConnectionHandle = IrohConnectionHandle(
        config = config,
        ticket = config.baseShimUrl.removePrefix("iroh://"),
        sessionId = sessionId,
        close = close,
    )
}
