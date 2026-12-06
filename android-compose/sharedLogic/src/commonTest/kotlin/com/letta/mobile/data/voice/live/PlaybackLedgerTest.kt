package com.letta.mobile.data.voice.live

import com.letta.mobile.data.voice.live.port.LiveVoiceItemId
import com.letta.mobile.data.voice.live.port.LiveVoiceSampleRange
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

private val A = LiveVoiceItemId("a")
private val B = LiveVoiceItemId("b")
private const val ITERATIONS = 200

/** One step of a randomly generated call: audio arrives, the device renders, or playback is interrupted. */
private sealed interface Step {
    class Accept(val item: LiveVoiceItemId, val count: Int) : Step

    class Skip(val item: LiveVoiceItemId, val count: Int) : Step

    class Render(val total: Long) : Step

    data object Report : Step

    class Interrupt(val current: LiveVoiceItemId?) : Step
}

private fun step(code: Pair<Int, Int>): Step {
    val (kind, n) = code
    val item = if (n % 2 == 0) A else B
    return when (kind % 5) {
        0 -> Step.Accept(item, n % 700 + 1)
        1 -> Step.Skip(item, n % 300 + 1)
        2 -> Step.Render(n.toLong() % 4_000)
        3 -> Step.Report
        else -> Step.Interrupt(item.takeIf { n % 3 == 0 })
    }
}

private val steps = Arb.list(Arb.pair(Arb.int(0..4), Arb.int(0..10_000)), 1..40)

/** The ledger's laws over random calls: nothing is reported twice, nothing is lost, nothing is invented. */
class PlaybackLedgerTest {
    @Test
    fun renderedNeverGoesBackwardsAndNeverExceedsWhatWasAccepted() = runTest {
        checkAll(ITERATIONS, steps) { script ->
            val ledger = PlaybackLedger()
            var last = 0L
            script.map(::step).forEach {
                apply(ledger, it)
                assertTrue(ledger.rendered >= last, "rendered went backwards: ${ledger.rendered} < $last")
                assertTrue(ledger.rendered <= ledger.accepted, "rendered ${ledger.rendered} > accepted ${ledger.accepted}")
                assertEquals(ledger.accepted, ledger.rendered + ledger.dropped + ledger.unrendered)
                last = ledger.rendered
            }
        }
    }

    @Test
    fun everyAcceptedSampleIsPlayedOrDroppedExactlyOnceOnceInterrupted() = runTest {
        checkAll(ITERATIONS, steps) { script ->
            val ledger = PlaybackLedger()
            val played = HashSet<Long>()
            val dropped = HashSet<Long>()
            val acceptedStream = HashSet<Long>()
            script.map(::step).forEach {
                if (it is Step.Accept) acceptedStream += ledger.accept(it.item, it.count).samples()
                else record(ledger, it, played, dropped)
            }
            val last = ledger.interrupt()
            played.addOnce(last.played, "played")
            dropped.addOnce(last.dropped, "dropped")
            assertEquals(emptySet(), played intersect dropped)
            assertEquals(acceptedStream union dropped, played union dropped)
            assertEquals(0L, ledger.unrendered)
        }
    }

    @Test
    fun aCutIsItemRelativeAndNeverBeyondWhatWasReceivedOfThatItem() = runTest {
        checkAll(ITERATIONS, steps) { script ->
            val ledger = PlaybackLedger()
            val received = HashMap<LiveVoiceItemId, Long>()
            script.map(::step).forEach { s ->
                countReceived(received, s)
                apply(ledger, s).forEach {
                    val ofItem = received[it.item] ?: 0L
                    assertTrue(it.position.value in 0L..ofItem, "cut at ${it.position.value} outside 0..$ofItem")
                }
            }
        }
    }

    @Test
    fun aSingleItemsCutIsExactlyTheRenderedCount() = runTest {
        checkAll(ITERATIONS, Arb.list(Arb.int(1..500), 1..10), Arb.int(0..6_000)) { sizes, target ->
            val ledger = PlaybackLedger()
            sizes.forEach { ledger.accept(A, it) }
            ledger.render(target.toLong())
            val total = sizes.sum().toLong()
            val cut = ledger.interrupt(A).cuts.single()
            assertEquals(minOf(target.toLong(), total), cut.position.value)
        }
    }

    @Test
    fun theSecondPlayersCountsAreRelativeToItsOwnStart() = runTest {
        val ledger = PlaybackLedger()
        ledger.accept(A, 1_000)
        ledger.render(400)
        ledger.interrupt(A)
        ledger.accept(B, 500)
        ledger.render(200)
        assertEquals(listOf(1_000L, 1_200L), ledger.takePlayed().flatMap { listOf(it.start.value, it.end.value) })
        assertEquals(200L, ledger.interrupt(B).cuts.single().position.value)
    }
}

/** Applies [step] to [ledger]; returns the cuts an interruption made, none for any other step. */
private fun apply(ledger: PlaybackLedger, step: Step): List<LedgerCut> {
    when (step) {
        is Step.Accept -> ledger.accept(step.item, step.count)
        is Step.Skip -> ledger.skip(step.item, step.count)
        is Step.Render -> ledger.render(step.total)
        Step.Report -> ledger.takePlayed()
        is Step.Interrupt -> return ledger.interrupt(step.current).cuts
    }
    return emptyList()
}

/** Applies a non-accept step, collecting every stream sample reported played or dropped. */
private fun record(
    ledger: PlaybackLedger,
    step: Step,
    played: MutableSet<Long>,
    dropped: MutableSet<Long>,
) {
    when (step) {
        is Step.Accept -> error("Accept steps must be recorded separately")
        is Step.Skip -> dropped += ledger.skip(step.item, step.count).samples()
        is Step.Render -> ledger.render(step.total)
        Step.Report -> played.addOnce(ledger.takePlayed(), "played")
        is Step.Interrupt -> {
            val out = ledger.interrupt(step.current)
            played.addOnce(out.played, "played")
            dropped.addOnce(out.dropped, "dropped")
        }
    }
}

/** Counts the samples of each item that reached the client, kept or refused. */
private fun countReceived(received: MutableMap<LiveVoiceItemId, Long>, step: Step) {
    val (item, count) = when (step) {
        is Step.Accept -> step.item to step.count
        is Step.Skip -> step.item to step.count
        else -> return
    }
    received[item] = (received[item] ?: 0L) + count
}

private fun LiveVoiceSampleRange.samples(): LongRange = start.value until end.value

/** Adds every sample of [ranges], failing when one was already there: it would be [what] twice. */
private fun MutableSet<Long>.addOnce(ranges: List<LiveVoiceSampleRange>, what: String) {
    ranges.forEach { range -> range.samples().forEach { check(add(it)) { "$what twice" } } }
}
