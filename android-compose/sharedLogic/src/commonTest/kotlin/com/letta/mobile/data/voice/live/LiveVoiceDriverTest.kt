package com.letta.mobile.data.voice.live

import com.letta.mobile.data.voice.host.v2.base.EndProposalId

import com.letta.mobile.data.voice.VoiceErrorCode
import com.letta.mobile.data.voice.audio.SamplePosition
import com.letta.mobile.data.voice.live.port.LiveVoiceCommand
import com.letta.mobile.data.voice.live.port.LiveVoiceItemId
import com.letta.mobile.data.voice.live.port.LiveVoiceSampleRange
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val ITEM = LiveVoiceItemId("item-1")
private val NEXT_ITEM = LiveVoiceItemId("item-2")

/** A driver over the fakes, on the test scheduler: no real time, no threads. */
@OptIn(ExperimentalCoroutinesApi::class)
private class DriverHarness(
    private val test: TestScope,
    busy: Boolean = false,
    deferCancelAck: Boolean = false,
    reportEverySamples: Int = 1,
    val muted: MutableStateFlow<Boolean> = MutableStateFlow(false),
    val codec: FakeOpusCodec = FakeOpusCodec(),
) {
    val host = FakeLiveVoiceSession(busy, deferCancelAck)
    val capture = FakeCapture()
    val player = FakeTrackingPlayer()
    val driver = LiveVoiceDriver(
        host, capture, player, codec,
        LiveVoiceConfig(reportEverySamples = reportEverySamples),
        muted,
        StandardTestDispatcher(test.testScheduler),
    )
    val call = test.async { driver.run() }

    fun settle() = test.runCurrent()

    /** Makes the host speak [deltas] deltas and waits until the speaker has taken all of them. */
    suspend fun speakAndHear(item: LiveVoiceItemId, deltas: Int, samples: Int) {
        host.speak(item, deltas, samples)
        host.pump(deltas)
        settle()
        player.awaitSubmitted(deltas.toLong() * samples)
    }

    /** What the client sent, as the kinds of command, in order. */
    fun kinds(): List<String> = host.sent.map { it::class.simpleName.orEmpty() }

    fun playbacks(): List<LiveVoiceCommand.Playback> = host.sent.filterIsInstance<LiveVoiceCommand.Playback>()

    fun truncations(): List<LiveVoiceCommand.Truncate> = host.sent.filterIsInstance<LiveVoiceCommand.Truncate>()

    /** Ends the call from the person's side and returns its outcome. */
    suspend fun finish(): LiveVoiceOutcome {
        driver.end()
        settle()
        return call.await()
    }
}

private fun span(start: Long, end: Long) = LiveVoiceSampleRange(SamplePosition(start), SamplePosition(end))

@OptIn(ExperimentalCoroutinesApi::class)
class LiveVoiceDriverTest {
    @Test
    fun normalEndFlushesMicrophoneBeforeEndAndClosesCodecs() = runTest {
        val h = DriverHarness(this)
        h.codec.encoderTail = byteArrayOf(4, 5)
        h.settle()
        h.finish()
        val tail = h.host.sent.filterIsInstance<LiveVoiceCommand.AppendAudio>().single()
        assertContentEquals(byteArrayOf(4, 5), tail.audio)
        assertTrue(h.host.sent.indexOf(tail) < h.host.sent.indexOf(LiveVoiceCommand.End))
        assertEquals(1, h.codec.encoderFinishes)
        assertEquals(h.codec.encoders + h.codec.decoders, h.codec.closed)
    }

    @Test
    fun audioDonePlaysDecoderTailAndIgnoresLaterDeltas() = runTest {
        val h = DriverHarness(this)
        h.codec.decoderTail = shortArrayOf(7, 8)
        h.settle()
        h.speakAndHear(ITEM, 1, 2)
        h.host.finishAudio(ITEM)
        h.settle()
        h.player.awaitSubmitted(4)
        assertEquals(1, h.codec.decoderFinishes)
        h.host.inFlight(ITEM, 2)
        h.settle()
        assertEquals(1, h.codec.decoders)
        h.finish()
    }

    @Test
    fun responseDoneFallsBackWhenAudioDoneIsMissing() = runTest {
        val h = DriverHarness(this)
        h.codec.decoderTail = shortArrayOf(7, 8)
        h.settle()
        h.speakAndHear(ITEM, 1, 2)
        h.host.finishResponse()
        h.settle()
        h.player.awaitSubmitted(4)
        assertEquals(1, h.codec.decoderFinishes)
        h.host.finishAudio(ITEM)
        h.settle()
        assertEquals(1, h.codec.decoderFinishes)
        h.finish()
    }

    @Test
    fun endingCallCountsUnrenderedSamplesAndDecoderTailAsDropped() = runTest {
        val h = DriverHarness(this)
        h.codec.decoderTail = shortArrayOf(7, 8)
        h.settle()
        h.speakAndHear(ITEM, 1, 2)
        h.finish()
        assertTrue(h.host.dropped.any { it == span(0, 2) })
        assertTrue(h.host.dropped.any { it == span(2, 4) })
    }

    @Test
    fun bargeInDropsDecoderTailAtAudioDone() = runTest {
        val h = DriverHarness(this, deferCancelAck = true)
        h.codec.decoderTail = shortArrayOf(7, 8)
        h.settle()
        h.speakAndHear(ITEM, 1, 2)
        h.driver.interrupt()
        h.settle()
        h.host.finishAudio(ITEM)
        h.settle()
        assertTrue(h.host.dropped.any { it.start.value == 2L && it.end.value == 4L })
        h.finish()
    }

    @Test
    fun manualTurnEndSendsEncoderTailBeforeCommit() = runTest {
        val h = DriverHarness(this)
        h.codec.encoderTail = byteArrayOf(4, 5)
        h.settle()
        h.driver.commitAudio()
        h.settle()
        val tail = h.host.sent.filterIsInstance<LiveVoiceCommand.AppendAudio>().single()
        assertContentEquals(byteArrayOf(4, 5), tail.audio)
        assertTrue(h.host.sent.indexOf(tail) < h.host.sent.indexOf(LiveVoiceCommand.CommitAudio))
        h.finish()
    }

    @Test
    fun aLocalEndReachesTheHostEvenWhenQueuedAudioOutlastsTheCloseTimeout() = runTest {
        val h = DriverHarness(this)
        h.codec.encoderTail = byteArrayOf(4, 5)
        h.settle()
        h.host.holdAppends = true
        assertEquals(LiveVoiceOutcome.Ended(byHost = false), h.finish())
        assertTrue(h.host.sent.any { it === LiveVoiceCommand.End }, "the host is told the call ended before the session closes")
        assertTrue(h.host.closed)
    }

    @Test
    fun manualTurnEndEncodesTheSamplesShortOfABlockBeforeCommit() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.capture.feed(pcmBytes(100, value = 7))
        h.settle()
        h.driver.commitAudio()
        h.settle()
        val appended = h.host.sent.filterIsInstance<LiveVoiceCommand.AppendAudio>().single()
        assertContentEquals(pcmBytes(100, value = 7), appended.audio.copyOfRange(0, 200))
        assertTrue(appended.audio.drop(200).all { it == 0.toByte() }, "the block is padded with silence")
        assertTrue(h.host.sent.indexOf(appended) < h.host.sent.indexOf(LiveVoiceCommand.CommitAudio))
        h.finish()
    }

    @Test
    fun aLocalEndEncodesTheSamplesShortOfABlockBeforeEnd() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.capture.feed(pcmBytes(100, value = 7))
        h.settle()
        h.finish()
        val appended = h.host.sent.filterIsInstance<LiveVoiceCommand.AppendAudio>().single()
        assertContentEquals(pcmBytes(100, value = 7), appended.audio.copyOfRange(0, 200))
        assertTrue(h.host.sent.indexOf(appended) < h.host.sent.indexOf(LiveVoiceCommand.End))
    }

    @Test
    fun aBlockBeingEncodedWhenTheTurnEndsIsStillSentBeforeCommit() = runTest {
        val h = DriverHarness(this)
        h.settle()
        // The block's encode is dispatched first, then the commit cancels the microphone before it returns.
        h.capture.feed(pcmBytes(1_920, value = 7))
        h.driver.commitAudio()
        h.settle()
        val appended = h.host.sent.filterIsInstance<LiveVoiceCommand.AppendAudio>().single()
        assertContentEquals(pcmBytes(1_920, value = 7), appended.audio)
        assertTrue(h.host.sent.indexOf(appended) < h.host.sent.indexOf(LiveVoiceCommand.CommitAudio))
        h.finish()
    }

    @Test
    fun aBlockWhoseEncodeIsRunningWhenTheTurnEndsIsStillSentBeforeCommit() = runTest {
        val h = DriverHarness(this)
        h.settle()
        // The turn ends while the codec holds the block: the commit is handled before the encode's result is resumed.
        h.codec.duringEncode = {
            h.codec.duringEncode = null
            h.driver.commitAudio()
        }
        h.capture.feed(pcmBytes(1_920, value = 7))
        h.settle()
        val appended = h.host.sent.filterIsInstance<LiveVoiceCommand.AppendAudio>().single()
        assertContentEquals(pcmBytes(1_920, value = 7), appended.audio)
        assertTrue(h.host.sent.indexOf(appended) < h.host.sent.indexOf(LiveVoiceCommand.CommitAudio))
        h.finish()
    }

    @Test
    fun anEncoderThatCannotEndItsStreamOnCommitFailsTheCall() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.codec.finishFailure = IllegalStateException("codec did not drain")
        h.driver.commitAudio()
        h.settle()
        assertEquals(LiveVoiceOutcome.Failed(VoiceErrorCode.ENGINE_FAILED), h.call.await())
        assertTrue(h.host.sent.none { it === LiveVoiceCommand.CommitAudio })
        assertTrue(h.host.closed)
        assertEquals(LiveVoicePhase.ENDED, h.driver.state.value.phase)
    }

    @Test
    fun anEncoderThatCannotEndItsStreamOnALocalEndFailsTheCall() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.codec.finishFailure = IllegalStateException("codec did not drain")
        assertEquals(LiveVoiceOutcome.Failed(VoiceErrorCode.ENGINE_FAILED), h.finish())
        assertTrue(h.host.sent.any { it === LiveVoiceCommand.End })
        assertTrue(h.host.closed)
    }

    @Test
    fun aCodecThatCannotBeCreatedFailsTheCallAndClosesTheSession() = runTest {
        val h = DriverHarness(this, codec = FakeOpusCodec().apply { newEncoderFailure = IllegalStateException("API 29") })
        h.settle()
        assertEquals(LiveVoiceOutcome.Failed(VoiceErrorCode.UNAVAILABLE), h.call.await())
        assertTrue(h.host.closed)
        assertEquals(LiveVoicePhase.ENDED, h.driver.state.value.phase)
    }

    @Test
    fun aResponseWhoseFirstAudioDecodedToNothingIsStillCancelledByAnInterrupt() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.host.inFlight(ITEM, 0) // an Ogg page split before any audio packet: decodes to no samples
        h.settle()
        h.driver.interrupt()
        h.settle()
        assertTrue(h.host.sent.any { it === LiveVoiceCommand.CancelResponse })
        assertTrue(h.truncations().isEmpty(), "nothing of the item was received, so there is nothing to cut")
        h.finish()
    }

    @Test
    fun clearingMicrophoneTurnDiscardsEncoderTail() = runTest {
        val h = DriverHarness(this)
        h.codec.encoderTail = byteArrayOf(4, 5)
        h.settle()
        h.driver.clearAudio()
        h.settle()
        assertTrue(h.host.sent.any { it == LiveVoiceCommand.ClearAudio })
        assertTrue(h.host.sent.none { it is LiveVoiceCommand.AppendAudio })
        assertEquals(0, h.codec.encoderFinishes)
        h.finish()
    }
    @Test
    fun theSessionIsConfiguredFirstAndTheMicrophoneOpensOnlyOnceTheHostIsReady() = runTest {
        val h = DriverHarness(this)
        assertFalse(h.capture.active, "nothing is captured before the host is ready")
        h.settle()
        assertEquals("SessionUpdate", h.kinds().first())
        assertTrue(h.capture.active)
        assertEquals(1, h.capture.opens)
        h.finish()
    }

    @Test
    fun capturedAudioIsEncodedInWholeBlocksAcrossChunkBoundaries() = runTest {
        val h = DriverHarness(this)
        h.settle()
        val block = 1_920 * 2
        val bytes = pcmBytes(1_920)
        h.capture.feed(bytes.copyOfRange(0, 1_001)) // splits a sample between two chunks
        h.settle()
        assertTrue(h.host.sent.none { it is LiveVoiceCommand.AppendAudio }, "no block is complete yet")
        h.capture.feed(bytes.copyOfRange(1_001, block))
        h.settle()
        val appended = h.host.sent.filterIsInstance<LiveVoiceCommand.AppendAudio>().single()
        assertEquals(block, appended.audio.size)
        h.finish()
    }

    @Test
    fun aMutedMicrophoneSendsSilenceSoTheHostsClockKeepsRunning() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.muted.value = true
        h.capture.feed(pcmBytes(1_920, value = 1_000))
        h.settle()
        val appended = h.host.sent.filterIsInstance<LiveVoiceCommand.AppendAudio>().single()
        assertTrue(appended.audio.all { it == 0.toByte() })
        h.finish()
    }

    @Test
    fun playedIsWhatTheDeviceRenderedAndIsReportedOnceAsStreamRanges() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 4, samples = 480)
        h.player.render(700)
        h.settle()
        h.player.render(1_200)
        h.settle()
        val reported = h.playbacks().flatMap { it.played }
        assertEquals(listOf(span(0, 700), span(700, 1_200)), reported)
        assertTrue(h.playbacks().all { it.dropped.isEmpty() })
        h.finish()
    }

    @Test
    fun aBargeInMidResponseTruncatesAtTheLastRenderedSampleAndReportsTheDroppedRemainder() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 4, samples = 480)
        h.player.render(700)
        h.settle()

        h.host.hearSpeech()
        h.settle()

        assertEquals(listOf(span(700, 1_920)), h.host.dropped)
        assertEquals(listOf(ITEM to 700L), h.host.truncations, "the host accepted a truncate at exactly the played sample")
        assertEquals(700L, h.host.playedOf(ITEM))
        assertTrue(h.host.sent.any { it === LiveVoiceCommand.CancelResponse })
        assertFalse(h.player.playing, "the queued remainder is flushed, not drained")
        assertTrue(h.host.sent.none { it is LiveVoiceCommand.Truncate && it.position.value > 700 })
        h.finish()
    }

    @Test
    fun theCancelAndTheBooksGoToTheHostInOrderCancelPlaybackTruncate() = runTest {
        val h = DriverHarness(this, reportEverySamples = 100_000)
        h.settle()
        h.speakAndHear(ITEM, deltas = 3, samples = 480)
        h.player.render(100)
        h.settle()
        h.host.hearSpeech()
        h.settle()
        val tail = h.kinds().dropWhile { it != "CancelResponse" }
        assertEquals(listOf("CancelResponse", "Playback", "Truncate"), tail.take(3))
        h.finish()
    }

    @Test
    fun audioAlreadyInFlightWhenTheResponseIsCancelledIsDroppedAndNeverPlayed() = runTest {
        val h = DriverHarness(this, deferCancelAck = true)
        h.settle()
        h.speakAndHear(ITEM, deltas = 2, samples = 480)
        h.player.render(300)
        h.settle()
        h.host.hearSpeech()
        h.settle()
        val opens = h.player.opens

        h.host.inFlight(ITEM, 480)
        h.settle()
        h.host.finishResponse()
        h.settle()

        assertEquals(opens, h.player.opens, "no new stream opens for audio of a cancelled response")
        assertFalse(h.player.playing)
        assertEquals(span(960, 1_440), h.host.dropped.last())
        assertEquals(listOf(ITEM to 300L), h.host.truncations)
        h.finish()
    }

    @Test
    fun aBargeInAfterEverythingWasPlayedStillTruncatesTheItemAtItsFullPlayedLength() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 2, samples = 480)
        h.player.render(960)
        h.settle()

        h.host.hearSpeech()
        h.settle()

        assertEquals(listOf(ITEM to 960L), h.host.truncations)
        assertTrue(h.host.dropped.isEmpty(), "nothing was left unplayed")
        h.finish()
    }

    @Test
    fun theNextResponseCountsFromItsOwnStartAcrossABargeIn() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 2, samples = 480)
        h.player.render(200)
        h.settle()
        h.host.hearSpeech()
        h.host.hearSilence()
        h.settle()

        h.host.speak(NEXT_ITEM, 2, 480)
        h.host.pump(2)
        h.settle()
        h.player.awaitSubmitted(960)
        h.player.render(300)
        h.settle()
        h.host.hearSpeech()
        h.settle()

        assertEquals(listOf(ITEM to 200L, NEXT_ITEM to 300L), h.host.truncations)
        assertEquals(300L, h.host.playedOf(NEXT_ITEM), "positions are item-relative: the first item's samples do not shift them")
        h.finish()
    }

    @Test
    fun aHostFlushDropsTheQueuedRemainderWithoutCancellingOrTruncating() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 4, samples = 480)
        h.player.render(480)
        h.settle()

        h.host.flush(480, 1_920)
        h.settle()

        assertEquals(listOf(span(480, 1_920)), h.host.dropped)
        assertTrue(h.host.sent.none { it === LiveVoiceCommand.CancelResponse })
        assertTrue(h.truncations().isEmpty())
        assertFalse(h.player.playing)
        h.finish()
    }

    @Test
    fun theDriversInterruptIsABargeInByThePerson() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 3, samples = 480)
        h.player.render(500)
        h.settle()

        h.driver.interrupt()
        h.settle()

        assertTrue(h.host.sent.any { it === LiveVoiceCommand.CancelResponse })
        assertEquals(listOf(ITEM to 500L), h.host.truncations)
        assertEquals(listOf(span(500, 1_440)), h.host.dropped)
        assertEquals(LiveVoicePhase.LISTENING, h.driver.state.value.phase)
        h.finish()
    }

    @Test
    fun aBusyHostEndsTheCallWithoutOpeningTheMicrophoneOrTheSpeaker() = runTest {
        val h = DriverHarness(this, busy = true)
        h.settle()
        assertEquals(LiveVoiceOutcome.Busy, h.call.await())
        assertEquals(0, h.capture.opens)
        assertEquals(0, h.player.opens)
        assertTrue(h.host.closed)
        assertTrue(h.host.sent.none { it === LiveVoiceCommand.End }, "a busy host has no call to end")
        assertEquals(LiveVoicePhase.ENDED, h.driver.state.value.phase)
    }

    @Test
    fun endingTheCallReleasesEverythingAndTellsTheHost() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 2, samples = 480)
        h.player.render(100)
        h.settle()

        assertEquals(LiveVoiceOutcome.Ended(byHost = false), h.finish())

        assertTrue(h.host.sent.any { it === LiveVoiceCommand.End })
        assertTrue(h.host.closed)
        assertFalse(h.capture.active)
        assertFalse(h.player.playing)
        assertEquals(h.codec.encoders + h.codec.decoders, h.codec.closed, "every codec opened is closed")
        assertEquals(listOf(span(100, 960)), h.host.dropped, "what was queued at the end is reported dropped")
        assertTrue(h.call.isCompleted)
    }

    @Test
    fun manualEndDiscardsThePartialMicrophoneBlock() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.capture.feed(pcmBytes(100))
        h.settle()

        assertEquals(LiveVoiceOutcome.Ended(byHost = false), h.finish())

        assertTrue(h.host.sent.none { it is LiveVoiceCommand.AppendAudio })
        assertTrue(h.host.sent.any { it === LiveVoiceCommand.End })
    }

    @Test
    fun theHostEndingTheCallEndsItWithoutAnotherEnd() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.host.hangUp()
        h.settle()
        assertEquals(LiveVoiceOutcome.Ended(byHost = true), h.call.await())
        assertTrue(h.host.sent.none { it === LiveVoiceCommand.End })
        assertFalse(h.capture.active)
        assertTrue(h.host.closed)
    }

    @Test
    fun hostEndingCallDoesNotReportDropsAfterTerminalEvent() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, 1, 2)
        h.host.hangUp()
        h.settle()
        assertEquals(LiveVoiceOutcome.Ended(byHost = true), h.call.await())
        assertTrue(h.host.dropped.isEmpty())
        assertFalse(h.player.playing)
    }

    @Test
    fun aHostErrorEndsTheCallWithItsCodeFromTheClosedSet() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.host.fail(VoiceErrorCode.UNAUTHORIZED)
        h.settle()
        assertEquals(LiveVoiceOutcome.Failed(VoiceErrorCode.UNAUTHORIZED), h.call.await())
        assertFalse(h.capture.active)
    }

    @Test
    fun aDroppedTransportFailsTheCallAsUnreachableAndReleasesEverything() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 1, samples = 480)
        h.host.dropTransport()
        h.settle()
        assertEquals(LiveVoiceOutcome.Failed(VoiceErrorCode.UNREACHABLE), h.call.await())
        assertFalse(h.capture.active)
        assertFalse(h.player.playing)
        assertTrue(h.host.closed)
    }

    @Test
    fun cancellingTheRunReleasesTheMicrophoneTheSpeakerAndTheSession() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 2, samples = 480)
        h.call.cancel()
        h.settle()
        assertTrue(h.call.isCancelled)
        assertFalse(h.capture.active)
        assertFalse(h.player.playing)
        assertTrue(h.host.closed)
    }

    @Test
    fun anAutoEndProposalIsShownAndCancellingItReachesTheHostOnce() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.driver.cancelAutoEnd()
        h.settle()
        assertTrue(h.host.sent.none { it is LiveVoiceCommand.CancelAutoEnd }, "nothing to cancel yet")

        h.host.proposeAutoEnd()
        h.settle()
        assertTrue(h.driver.state.value.autoEndProposed)

        h.driver.cancelAutoEnd()
        h.driver.cancelAutoEnd()
        h.settle()
        assertEquals(1, h.host.sent.count { it is LiveVoiceCommand.CancelAutoEnd })
        assertFalse(h.driver.state.value.autoEndProposed)
        assertFalse(h.host.autoEndPending)
        h.finish()
    }

    @Test
    fun staleProposalCannotCancelReplacementAndEndWinsOverQueuedCancel() = runTest {
        val h = DriverHarness(this)
        h.settle()
        val old = EndProposalId("end_1")
        val current = EndProposalId("end_2")
        h.host.proposeAutoEnd(old)
        h.settle()
        h.host.proposeAutoEnd(current)
        h.settle()

        h.driver.cancelAutoEnd(old)
        h.settle()
        assertEquals(current, h.driver.state.value.endProposal?.proposal)
        assertEquals(3000L, h.driver.state.value.endProposal?.graceMs)
        h.driver.cancelAutoEnd(current)
        h.driver.end()
        h.settle()

        assertEquals(LiveVoiceOutcome.Ended(byHost = false), h.call.await())
        assertTrue(h.host.sent.none { it is LiveVoiceCommand.CancelAutoEnd })
    }

    @Test
    fun anAcceptedAutoEndProposalIsTheHostEndingTheCall() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.host.proposeAutoEnd()
        h.host.hangUp()
        h.settle()
        assertEquals(LiveVoiceOutcome.Ended(byHost = true), h.call.await())
    }

    @Test
    fun theCallLeavesNoCoroutineBehindWhenItEnds() = runTest {
        val h = DriverHarness(this)
        h.settle()
        h.speakAndHear(ITEM, deltas = 2, samples = 480)
        h.finish()
        val children = coroutineContext[Job]!!.children.filter { it.isActive && it !== h.call }.toList()
        assertTrue(children.isEmpty(), "no worker outlives the call: $children")
    }

    @Test
    fun aSpeakerThatCannotAccountForPlaybackFailsTheCallInsteadOfGuessing() = runTest {
        val host = FakeLiveVoiceSession()
        val unaccounted = FakeTrackingPlayer()
        val driver = LiveVoiceDriver(
            host, FakeCapture(), object : com.letta.mobile.data.voice.audio.AudioPlayer {
                override suspend fun play(
                    chunks: kotlinx.coroutines.flow.Flow<com.letta.mobile.data.voice.audio.PcmChunk>,
                    onLevel: (com.letta.mobile.data.voice.AudioLevel) -> Unit,
                ) = unaccounted.play(chunks, onLevel)
            },
            FakeOpusCodec(), LiveVoiceConfig(), MutableStateFlow(false), StandardTestDispatcher(testScheduler),
        )
        val call = async { driver.run() }
        runCurrent()
        host.speak(ITEM, 1, 480)
        host.pump(1)
        runCurrent()
        assertEquals(LiveVoiceOutcome.Failed(VoiceErrorCode.PLAYBACK_FAILED), call.await())
        assertTrue(host.closed)
    }

    @Test
    fun theStatePhaseFollowsTheConversation() = runTest {
        val h = DriverHarness(this)
        assertEquals(LiveVoicePhase.CONNECTING, h.driver.state.value.phase)
        h.settle()
        assertEquals(LiveVoicePhase.LISTENING, h.driver.state.value.phase)
        h.host.hearSpeech()
        h.settle()
        assertEquals(LiveVoicePhase.HEARING, h.driver.state.value.phase)
        h.host.hearSilence()
        h.settle()
        assertEquals(LiveVoicePhase.THINKING, h.driver.state.value.phase)
        h.speakAndHear(ITEM, 1, 480)
        assertEquals(LiveVoicePhase.SPEAKING, h.driver.state.value.phase)
        h.host.sayText(ITEM, "The time in Lisbon is")
        h.player.render(480)
        h.settle()
        assertEquals(LiveVoicePhase.THINKING, h.driver.state.value.phase, "all played, the response is not done")
        assertEquals("The time in Lisbon is", h.driver.state.value.caption?.value)
        h.host.finishResponse()
        h.settle()
        assertEquals(LiveVoicePhase.LISTENING, h.driver.state.value.phase)
        h.finish()
        assertEquals(LiveVoicePhase.ENDED, h.driver.state.value.phase)
    }
}
