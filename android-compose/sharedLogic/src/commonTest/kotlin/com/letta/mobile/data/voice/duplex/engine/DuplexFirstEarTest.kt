package com.letta.mobile.data.voice.duplex.engine

import com.letta.mobile.data.voice.duplex.DelegationAnswerer
import com.letta.mobile.data.voice.duplex.DuplexCallParts
import com.letta.mobile.data.voice.duplex.DuplexStartFailure
import com.letta.mobile.data.voice.duplex.DuplexStatus
import com.letta.mobile.data.voice.duplex.FakeConnector
import com.letta.mobile.data.voice.duplex.FakeDuplexAudio
import com.letta.mobile.data.voice.duplex.FakeDuplexServer
import com.letta.mobile.data.voice.duplex.FakeMicrophone
import com.letta.mobile.data.voice.duplex.wire.DuplexKinds
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.loop.EngineLog
import com.letta.mobile.data.voice.loop.FakeEar
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class DuplexFirstEarTest {
    private val log = EngineLog()
    private val cascade = FakeEar(log)
    private val status = MutableStateFlow<DuplexStatus?>(null)

    private fun ear(connector: FakeConnector) = DuplexFirstEar(
        parts = { DuplexCallParts(connector, "wss://alba.test", FakeDuplexAudio(), FakeMicrophone(), DelegationAnswerer { "a" }) },
        fallback = cascade,
        status = status,
    )

    @Test
    fun aBusyServerFallsBackToTheCascadeEar() = runTest {
        val server = FakeDuplexServer()
        val ear = ear(FakeConnector(server))
        val events = mutableListOf<VoiceEarEvent>()
        val listening = backgroundScope.launch { ear.listen().collect { events += it } }
        runCurrent()
        assertEquals(DuplexStatus.Connecting, status.value)
        assertTrue(!cascade.listening, "the cascade ear waits while Alba is tried")
        server.push(DuplexKinds.ERROR, "busy")
        runCurrent()
        assertEquals(DuplexStatus.FellBack(DuplexStartFailure.BUSY), status.value)
        assertTrue(cascade.listening, "the cascade takes over")
        assertEquals(listOf<VoiceEarEvent>(VoiceEarEvent.ListeningStarted), events)
        listening.cancel()
    }

    @Test
    fun aMissingHandshakeFallsBackAfterFifteenSeconds() = runTest {
        val ear = ear(FakeConnector(FakeDuplexServer()))
        val listening = backgroundScope.launch { ear.listen().collect {} }
        advanceTimeBy(15.seconds + 1.seconds)
        runCurrent()
        assertEquals(DuplexStatus.FellBack(DuplexStartFailure.HANDSHAKE_TIMEOUT), status.value)
        assertTrue(cascade.listening)
        listening.cancel()
    }

    @Test
    fun whileTheCallIsLiveTheCascadeEarStaysClosedAndAHangUpHandsOver() = runTest {
        val server = FakeDuplexServer()
        val ear = ear(FakeConnector(server))
        val listening = backgroundScope.launch { ear.listen().collect {} }
        runCurrent()
        server.handshake()
        runCurrent()
        assertIs<DuplexStatus.Live>(status.value)
        assertTrue(!cascade.listening)
        server.hangUp()
        runCurrent()
        assertTrue(cascade.listening, "after the call, the cascade listens")
        listening.cancel()
        runCurrent()
        // A later listen (the loop reopening the ear) never calls Alba again in this session.
        val again = backgroundScope.launch { ear.listen().collect {} }
        runCurrent()
        assertTrue(cascade.listening)
        again.cancel()
    }

    @Test
    fun stoppingTheSessionEndsTheCall() = runTest {
        val server = FakeDuplexServer()
        val ear = ear(FakeConnector(server))
        val listening = backgroundScope.launch { ear.listen().collect {} }
        runCurrent()
        server.handshake()
        runCurrent()
        listening.cancel()
        runCurrent()
        assertTrue(server.closed, "the socket is closed when voice mode stops")
    }
}
