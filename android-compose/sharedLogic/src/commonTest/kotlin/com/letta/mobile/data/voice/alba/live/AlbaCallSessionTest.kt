package com.letta.mobile.data.voice.alba.live

import com.letta.mobile.data.voice.alba.AlbaFallbackReason
import com.letta.mobile.data.voice.alba.frame.AlbaFrame
import com.letta.mobile.data.voice.alba.frame.AlbaFrameCodec
import com.letta.mobile.data.voice.alba.frame.DelegateEvent
import com.letta.mobile.data.voice.alba.frame.FlushEvent
import com.letta.mobile.data.voice.alba.frame.HelperEvent
import com.letta.mobile.data.voice.alba.frame.PlaybackAck
import com.letta.mobile.data.voice.alba.frame.PlaybackEvent
import com.letta.mobile.data.voice.alba.frame.SeedEvent
import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.AlbaText
import com.letta.mobile.data.voice.alba.wire.HelperRequestId
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.PlaybackEpoch
import com.letta.mobile.data.voice.alba.wire.TriageRid
import com.letta.mobile.data.voice.engine.VoiceCancelOutcome
import com.letta.mobile.data.voice.engine.VoiceReply
import com.letta.mobile.data.voice.engine.VoiceReplyEvent
import com.letta.mobile.data.voice.engine.VoiceResponder
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.VoiceUtterance
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The duplex call: handshake gating, the ledger's acks, flush, delegation and endings. */
@OptIn(ExperimentalCoroutinesApi::class)
class AlbaCallSessionTest {
    private val codec = AlbaFrameCodec()
    private val rate = 24_000
    private val frame = rate * 8 / 100

    private class FakeSocket : AlbaCallSocket {
        val inbound = Channel<SocketEvent>(Channel.UNLIMITED)
        val sent = mutableListOf<ByteArray>()
        var closedWith: Int? = null
        var failSend = false
        override val events: Flow<SocketEvent> = inbound.receiveAsFlow()
        override suspend fun send(message: ByteArray) {
            if (failSend) error("socket down")
            sent += message
        }
        override suspend fun close(code: Int, reason: String) {
            closedWith = code
        }
    }

    private class FakeDecoder(private val samplesPerPacket: Int) : AlbaDownlinkDecoder {
        var closed = false
        override fun decode(bytes: ByteArray): ShortArray = ShortArray(samplesPerPacket) { 100 }
        override fun close() { closed = true }
    }

    private class FakeEncoder : AlbaUplinkEncoder {
        var closed = false
        val encoded = mutableListOf<Int>()
        override fun headerPages(): ByteArray = byteArrayOf(0x4F, 0x67)
        override fun encode(pcm: ShortArray): ByteArray { encoded += pcm.size; return byteArrayOf(pcm.size.toByte()) }
        override fun close() { closed = true }
    }

    private class Rig(
        scope: TestScope,
        val socket: FakeSocket = FakeSocket(),
        request: CallRequest,
        delegate: DelegateBridge? = null,
        val decoder: FakeDecoder = FakeDecoder(8),
        val encoder: FakeEncoder = FakeEncoder(),
        connector: AlbaCallConnector? = null,
        config: CallConfig = CallConfig(),
        val playback: DuplexPlaybackBuffer = DuplexPlaybackBuffer(PlaybackBufferConfig(sampleRateHz = 24_000, maxBufferedSeconds = 10.0)),
    ) {
        var queries = listOf<List<Pair<String, String>>>()
        val session = AlbaCallSession(
            request, connector ?: AlbaCallConnector { query -> queries += listOf(query); socket }, decoder, encoder, scope, playback, delegate, config = config,
        )
    }

    private fun request(seed: SeedMode = SeedMode.None, delegate: Boolean = false) = CallRequest(
        AlbaDeviceId("dphone000001"), LeaseEpoch(3), AlbaText("persona"), seed, delegateToClient = delegate,
    )

    private fun FakeSocket.push(frame: AlbaFrame) = inbound.trySend(SocketEvent.Message(codec.encode(frame)))

    private fun FakeSocket.sentFrames(): List<AlbaFrame> = sent.map(codec::decode)

    private fun FakeSocket.acks(): List<PlaybackAck> = sentFrames().filterIsInstance<AlbaFrame.Ack>().map { it.ack }

    private fun playbackEvent(epoch: Long = 7) = AlbaFrame.Event(PlaybackEvent(PlaybackEpoch(epoch), 0.08))

    private suspend fun TestScope.connect(rig: Rig) {
        rig.session.start()
        runCurrent()
        rig.socket.push(AlbaFrame.Handshake)
        runCurrent()
    }

    @Test
    fun noMicAudioIsSentBeforeTheHandshakeAndTheQueuedAudioFlowsAfterIt() = runTest {
        val rig = Rig(this, request = request())
        rig.session.start()
        runCurrent()
        rig.session.sendMic(ShortArray(100))
        assertTrue(rig.encoder.encoded.isEmpty(), "ignored while connecting")
        rig.socket.push(AlbaFrame.Handshake)
        runCurrent()
        assertEquals(CallPhase.Live, rig.session.phase.value)
        rig.session.sendMic(ShortArray(frame))
        assertEquals(listOf(frame), rig.encoder.encoded)
        val kinds = rig.socket.sentFrames()
        assertIs<AlbaFrame.Audio>(kinds.first(), "the encoder's header pages go first")
        rig.session.end()
    }

    @Test
    fun theQueryCarriesThePersonaTheEpochAndTheDeviceButNoSeedPrefillParameter() = runTest {
        val rig = Rig(this, request = request(SeedMode.Prefill(TriageRid("rid-1"), null), delegate = true))
        rig.session.start()
        runCurrent()
        val query = rig.queries.single().toMap()
        assertEquals("persona", query["text_prompt"])
        assertEquals("3", query["hf_epoch"])
        assertEquals("dphone000001", query["hf_device"])
        assertEquals("rid-1", query["hf_turn"])
        assertEquals("client", query["delegate"])
        assertTrue("seed_prefill" !in query)
        rig.session.end()
    }

    @Test
    fun aSeededCallKeepsTheMicClosedUntilTheSeedEventAndThenSendsWhatWasQueued() = runTest {
        val rig = Rig(this, request = request(SeedMode.Prefill(TriageRid("rid-1"), ShortArray(frame))))
        connect(rig)
        rig.socket.push(playbackEvent())
        runCurrent()
        rig.session.sendMic(ShortArray(500))
        assertTrue(rig.encoder.encoded.isEmpty(), "waiting for the seed")
        rig.socket.push(AlbaFrame.Event(SeedEvent(ok = true, frames = 28)))
        runCurrent()
        assertEquals(listOf(500), rig.encoder.encoded, "the speech heard while setting up is sent once the gate opens")
        rig.session.sendMic(ShortArray(200))
        assertEquals(listOf(500, 200), rig.encoder.encoded)
        rig.session.end()
    }

    @Test
    fun aFailedSeedReplaysTheUtteranceAndOpensTheMicOnceTheModelHasCaughtUp() = runTest {
        val replay = ShortArray(frame * 3)
        val rig = Rig(this, request = request(SeedMode.Prefill(TriageRid("rid-1"), replay)))
        connect(rig)
        rig.socket.push(playbackEvent())
        rig.socket.push(AlbaFrame.Event(SeedEvent(ok = false, error = "no valid seed")))
        runCurrent()
        assertEquals(listOf(frame * 3), rig.encoder.encoded, "the utterance is replayed through the encoder")
        rig.session.sendMic(ShortArray(100))
        assertEquals(listOf(frame * 3), rig.encoder.encoded, "the live mic still waits")
        repeat(3) { rig.socket.push(AlbaFrame.Audio(byteArrayOf(1))) }
        runCurrent()
        assertEquals(frame * 3 / 8 * 8, rig.playback.receivedSeconds.let { (it * rate).toInt() } / 8 * 8)
        assertEquals(listOf(frame * 3), rig.encoder.encoded, "not caught up yet: the decoder returned fewer samples than were replayed")
        rig.session.end()
    }

    @Test
    fun aMissingSeedEventFallsBackToReplayAfterTheSeedWait() = runTest {
        val rig = Rig(this, request = request(SeedMode.Prefill(TriageRid("rid-1"), ShortArray(frame))), config = CallConfig(seedWait = kotlin.time.Duration.parse("2s")))
        connect(rig)
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(listOf(frame), rig.encoder.encoded)
        rig.session.end()
    }

    @Test
    fun acksFlowAboutEveryHundredMillisecondsAfterThePlaybackEventOnly() = runTest {
        val rig = Rig(this, request = request(), decoder = FakeDecoder(frame))
        connect(rig)
        rig.socket.push(AlbaFrame.Audio(byteArrayOf(1)))
        runCurrent()
        rig.playback.read(ShortArray(frame))
        advanceTimeBy(200)
        runCurrent()
        assertTrue(rig.socket.acks().isEmpty(), "no ack before the playback event announces the epoch")
        rig.socket.push(playbackEvent(9))
        runCurrent()
        rig.socket.push(AlbaFrame.Audio(byteArrayOf(1)))
        runCurrent()
        rig.playback.read(ShortArray(frame * 2))
        advanceTimeBy(100)
        runCurrent()
        val ack = rig.socket.acks().single()
        assertEquals(PlaybackEpoch(9), ack.epoch)
        assertEquals(0.24, ack.pos, 1e-9)
        rig.session.end()
    }

    @Test
    fun aFlushForTheCurrentEpochDropsTheRangeAndAcksAtOnce() = runTest {
        val rig = Rig(this, request = request(), decoder = FakeDecoder(frame))
        connect(rig)
        rig.socket.push(playbackEvent(7))
        repeat(10) { rig.socket.push(AlbaFrame.Audio(byteArrayOf(1))) }
        runCurrent()
        rig.socket.push(AlbaFrame.Event(FlushEvent(PlaybackEpoch(7), 2, 0.16, 0.48)))
        runCurrent()
        val ack = rig.socket.acks().last()
        assertEquals(listOf(com.letta.mobile.data.voice.alba.frame.StreamRange(0.0, 0.48)), ack.drops.take(1).map { it.copy(from = 0.0) })
        assertEquals(0.48, ack.pos, 1e-9)
        assertEquals(0.0, ack.played, 1e-9)
        assertEquals(0.32, rig.playback.bufferedSeconds, 1e-9)
        rig.session.end()
    }

    @Test
    fun aFlushForAnotherEpochIsIgnored() = runTest {
        val rig = Rig(this, request = request(), decoder = FakeDecoder(frame))
        connect(rig)
        rig.socket.push(playbackEvent(7))
        repeat(5) { rig.socket.push(AlbaFrame.Audio(byteArrayOf(1))) }
        rig.socket.push(AlbaFrame.Event(FlushEvent(PlaybackEpoch(6), 2, 0.0, 0.3)))
        runCurrent()
        assertEquals(0.4, rig.playback.bufferedSeconds, 1e-9)
        assertTrue(rig.socket.acks().all { it.drops.isEmpty() })
        rig.session.end()
    }

    @Test
    fun helperEventsAreSurfacedAsChipsAndOnlyPlayedMeansHeard() = runTest {
        val rig = Rig(this, request = request())
        val seen = mutableListOf<CallEvent>()
        val collector = backgroundScope.launch { rig.session.events.collect { seen += it } }
        connect(rig)
        rig.socket.push(AlbaFrame.Event(HelperEvent(HelperRequestId(1), "checking", "lookup")))
        rig.socket.push(AlbaFrame.Event(HelperEvent(HelperRequestId(1), "played", "lookup")))
        rig.socket.push(AlbaFrame.Text(AlbaText("Hello")))
        runCurrent()
        assertEquals(listOf("checking", "played"), seen.filterIsInstance<CallEvent.Helper>().map { it.event.whatWire })
        assertEquals(1, seen.filterIsInstance<CallEvent.Text>().size)
        collector.cancel()
        rig.session.end()
    }

    @Test
    fun aDelegateRequestIsAnsweredByTheResponderAndTheAnswerFrameIsSent() = runTest {
        val responder = ScriptedResponder("It is sunny.")
        val rig = Rig(this, request = request(delegate = true), delegate = DelegateBridge(responder))
        connect(rig)
        rig.socket.push(AlbaFrame.Event(DelegateEvent(HelperRequestId(4), AlbaText("what is the weather"), "lookup", AlbaText("what is the weather"))))
        runCurrent()
        val answer = rig.socket.sentFrames().filterIsInstance<AlbaFrame.Delegate>().single().answer
        assertEquals(HelperRequestId(4), answer.id)
        assertEquals("what is the weather", answer.turn.value, "the turn is echoed exactly")
        assertEquals("It is sunny.", answer.answer?.value)
        assertEquals("what is the weather", responder.asked.single())
        rig.session.end()
    }

    @Test
    fun aDelegateRequestWithoutAResponderIsAnsweredWithAnError() = runTest {
        val rig = Rig(this, request = request(delegate = true))
        connect(rig)
        rig.socket.push(AlbaFrame.Event(DelegateEvent(HelperRequestId(1), AlbaText("q"), "lookup", null)))
        runCurrent()
        val answer = rig.socket.sentFrames().filterIsInstance<AlbaFrame.Delegate>().single().answer
        assertEquals("unsupported", answer.error)
        assertEquals(null, answer.answer)
        rig.session.end()
    }

    @Test
    fun aFailedDelegateResponderBecomesAnErrorAnswerNotSilence() = runTest {
        val responder = ScriptedResponder(null)
        val rig = Rig(this, request = request(delegate = true), delegate = DelegateBridge(responder))
        connect(rig)
        rig.socket.push(AlbaFrame.Event(DelegateEvent(HelperRequestId(2), AlbaText("q"), "lookup", null)))
        runCurrent()
        val answer = rig.socket.sentFrames().filterIsInstance<AlbaFrame.Delegate>().single().answer
        assertEquals("agent failed", answer.error)
        rig.session.end()
    }

    @Test
    fun aDroppedHelperTurnCancelsItsDelegatedWork() = runTest {
        val responder = ScriptedResponder("late", hold = true)
        val rig = Rig(this, request = request(delegate = true), delegate = DelegateBridge(responder))
        connect(rig)
        rig.socket.push(AlbaFrame.Event(DelegateEvent(HelperRequestId(5), AlbaText("q"), "lookup", null)))
        runCurrent()
        rig.socket.push(AlbaFrame.Event(HelperEvent(HelperRequestId(5), "dropped", "lookup")))
        runCurrent()
        assertEquals(1, responder.cancelled)
        rig.session.end()
    }

    @Test
    fun closeCode4409EndsTheCallFencedAndSignalsTheFallback() = runTest {
        val rig = Rig(this, request = request())
        connect(rig)
        rig.socket.inbound.trySend(SocketEvent.Closed(4409, "another device is active"))
        runCurrent()
        val ended = assertIs<CallPhase.Ended>(rig.session.phase.value)
        assertEquals(CallEndCause.FENCED, ended.end.cause)
        assertEquals(AlbaFallbackReason.CALL_FENCED, ended.end.fallback)
        assertTrue(rig.decoder.closed && rig.encoder.closed)
    }

    @Test
    fun aSocketThatFailsBeforeTheHandshakeIsAFallback() = runTest {
        val rig = Rig(this, request = request(), connector = AlbaCallConnector { error("no route") })
        rig.session.start()
        runCurrent()
        val end = assertIs<CallPhase.Ended>(rig.session.phase.value).end
        assertEquals(CallEndCause.FAILED_BEFORE_HANDSHAKE, end.cause)
        assertEquals(AlbaFallbackReason.CALL_FAILED_BEFORE_HANDSHAKE, end.fallback)
    }

    @Test
    fun aCloseBeforeTheHandshakeIsAFallbackAndAfterItIsNot() = runTest {
        val early = Rig(this, request = request())
        early.session.start()
        runCurrent()
        early.socket.inbound.trySend(SocketEvent.Closed(1006, ""))
        runCurrent()
        assertEquals(CallEndCause.FAILED_BEFORE_HANDSHAKE, assertIs<CallPhase.Ended>(early.session.phase.value).end.cause)
        val late = Rig(this, request = request())
        connect(late)
        late.socket.inbound.trySend(SocketEvent.Closed(1000, ""))
        runCurrent()
        val end = assertIs<CallPhase.Ended>(late.session.phase.value).end
        assertEquals(CallEndCause.SERVER_CLOSED, end.cause)
        assertEquals(null, end.fallback)
    }

    @Test
    fun noHandshakeWithinTheTimeoutIsAFallback() = runTest {
        val rig = Rig(this, request = request(), config = CallConfig(handshakeTimeout = kotlin.time.Duration.parse("15s")))
        rig.session.start()
        runCurrent()
        advanceTimeBy(15_100)
        runCurrent()
        val end = assertIs<CallPhase.Ended>(rig.session.phase.value).end
        assertEquals(CallEndCause.HANDSHAKE_TIMEOUT, end.cause)
        assertEquals(AlbaFallbackReason.HANDSHAKE_TIMEOUT, end.fallback)
        assertEquals(1000, rig.socket.closedWith)
    }

    @Test
    fun aBusyErrorFrameEndsTheCallAsBusy() = runTest {
        val rig = Rig(this, request = request())
        rig.session.start()
        runCurrent()
        rig.socket.push(AlbaFrame.Error("busy"))
        runCurrent()
        val end = assertIs<CallPhase.Ended>(rig.session.phase.value).end
        assertEquals(CallEndCause.BUSY, end.cause)
        assertEquals(AlbaFallbackReason.CALL_BUSY, end.fallback)
    }

    @Test
    fun anotherServerErrorIsReportedAndTheCallContinues() = runTest {
        val rig = Rig(this, request = request())
        val seen = mutableListOf<CallEvent>()
        val collector = backgroundScope.launch { rig.session.events.collect { seen += it } }
        connect(rig)
        rig.socket.push(AlbaFrame.Error("Cannot pin 565 frames"))
        runCurrent()
        assertEquals(CallPhase.Live, rig.session.phase.value)
        assertEquals("Cannot pin 565 frames", seen.filterIsInstance<CallEvent.ServerError>().single().message)
        collector.cancel()
        rig.session.end()
    }

    @Test
    fun endingFromThisSideClosesTheSocketAndReleasesTheCodecsOnce() = runTest {
        val rig = Rig(this, request = request())
        connect(rig)
        val end = rig.session.end()
        assertEquals(CallEndCause.LOCAL_END, end.cause)
        assertEquals(null, end.fallback)
        assertEquals(1000, rig.socket.closedWith)
        assertTrue(rig.decoder.closed && rig.encoder.closed)
        assertEquals(end, rig.session.end(), "ending twice is harmless")
    }

    @Test
    fun unknownFramesDuringACallAreIgnored() = runTest {
        val rig = Rig(this, request = request())
        connect(rig)
        rig.socket.inbound.trySend(SocketEvent.Message(byteArrayOf(0x55, 1, 2)))
        rig.socket.inbound.trySend(SocketEvent.Message(ByteArray(0)))
        rig.socket.push(AlbaFrame.Ping)
        runCurrent()
        assertEquals(CallPhase.Live, rig.session.phase.value)
        rig.session.end()
    }

    private class ScriptedResponder(private val answer: String?, private val hold: Boolean = false) : VoiceResponder {
        val asked = mutableListOf<String>()
        var cancelled = 0

        override fun respond(utterance: VoiceUtterance): VoiceReply {
            asked += utterance.text.value
            val gate = CompletableDeferred<Unit>()
            return object : VoiceReply {
                override val events: Flow<VoiceReplyEvent> = flow {
                    if (hold) gate.await()
                    if (answer == null) {
                        emit(VoiceReplyEvent.Failed(com.letta.mobile.data.voice.VoiceError(com.letta.mobile.data.voice.VoiceErrorCode.RUN_FAILED, com.letta.mobile.data.voice.VoicePort.RESPONDER)))
                    } else {
                        emit(VoiceReplyEvent.Text(VoiceText(answer)))
                        emit(VoiceReplyEvent.Completed)
                    }
                }

                override suspend fun cancel(): VoiceCancelOutcome {
                    cancelled += 1
                    gate.complete(Unit)
                    return VoiceCancelOutcome.STOPPED
                }
            }
        }
    }
}
