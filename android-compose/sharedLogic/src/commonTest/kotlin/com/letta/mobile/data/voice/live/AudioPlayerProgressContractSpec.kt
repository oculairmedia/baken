package com.letta.mobile.data.voice.live

import com.letta.mobile.data.voice.audio.AudioPlayer
import com.letta.mobile.data.voice.audio.PcmChunk
import com.letta.mobile.data.voice.audio.PcmFormat
import com.letta.mobile.data.voice.audio.PlaybackProgress
import com.letta.mobile.testing.contract.ContractScope
import com.letta.mobile.testing.contract.ContractSpec
import com.letta.mobile.testing.contract.ContractSubject
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope

/**
 * A tracked player and the one thing a test cannot do through the port: let the device render. [render]
 * makes the device play up to [total] samples of the stream (cumulative, in the samples of the chunks
 * submitted), whatever it takes for the implementation under test.
 */
internal class TrackedPlayerUnderTest(
    /** The player under test. */
    val player: AudioPlayer,
    /** Lets the device render up to the cumulative sample count. */
    val render: suspend (total: Long) -> Unit,
    /** Suspends until the player has taken the cumulative sample count from its input. */
    val awaitSubmitted: suspend (total: Long) -> Unit,
)

/**
 * The playback-progress laws every player offering tracked playback satisfies: progress never goes
 * backwards, played never exceeds submitted, and cancelling reports a final boundary before it
 * returns. The live driver's honesty rests on these.
 */
internal abstract class AudioPlayerProgressContractSpec(
    subject: ContractSubject<TrackedPlayerUnderTest>,
) : ContractSpec<TrackedPlayerUnderTest>(subject, { progressLaws() })

private const val ITERATIONS = 20
private val FORMAT = PcmFormat(24_000, 1)

private fun ContractScope<TrackedPlayerUnderTest>.progressLaws() {
    law("played never exceeds submitted and never goes backwards, for any rendering schedule") {
        checkAll(ITERATIONS, Arb.list(Arb.int(1..400), 1..12), Arb.list(Arb.int(0..2_000), 1..12)) { sizes, targets ->
            val seen = mutableListOf<PlaybackProgress>()
            val chunks = Channel<PcmChunk>(Channel.UNLIMITED)
            coroutineScope {
                val playing = launch(start = CoroutineStart.UNDISPATCHED) {
                    player.playTracked(chunks.receiveAsFlow(), {}) { seen += it }
                }
                sizes.forEach { chunks.trySend(PcmChunk(ShortArray(it), FORMAT)) }
                awaitSubmitted(sizes.sumOf { it }.toLong())
                targets.forEach { render(it.toLong()) }
                playing.cancel()
                playing.join()
            }
            seen.shouldNotBeEmpty()
            var last = 0L
            seen.forEach {
                it.played shouldBeLessThanOrEqual it.submitted
                (it.played >= last) shouldBe true
                last = it.played
            }
        }
    }
    law("cancelling reports a final boundary no larger than what was submitted") {
        val seen = mutableListOf<PlaybackProgress>()
        val chunks = Channel<PcmChunk>(Channel.UNLIMITED)
        coroutineScope {
            val playing = launch(start = CoroutineStart.UNDISPATCHED) {
                player.playTracked(chunks.receiveAsFlow(), {}) { seen += it }
            }
            chunks.trySend(PcmChunk(ShortArray(1_000), FORMAT))
            awaitSubmitted(1_000)
            render(400)
            playing.cancel()
            playing.join()
        }
        seen.shouldNotBeEmpty()
        seen.last().played shouldBeLessThanOrEqual seen.last().submitted
        seen.last().submitted shouldBe 1_000L
    }
}
