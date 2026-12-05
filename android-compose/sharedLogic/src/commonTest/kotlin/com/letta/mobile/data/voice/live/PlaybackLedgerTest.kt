package com.letta.mobile.data.voice.live

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import kotlin.test.Test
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
                ledger.rendered shouldBeGreaterThanOrEqual last
                ledger.rendered shouldBeLessThanOrEqual ledger.accepted
                ledger.rendered + ledger.dropped + ledger.unrendered shouldBe ledger.accepted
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
            script.map(::step).forEach { s ->
                when (s) {
                    is Step.Accept -> {
                        val r = ledger.accept(s.item, s.count)
                        for (i in r.start.value until r.end.value) acceptedStream += i
                    }
                    is Step.Skip -> { val r = ledger.skip(s.item, s.count); for (i in r.start.value until r.end.value) dropped += i }
                    is Step.Render -> ledger.render(s.total)
                    Step.Report -> ledger.takePlayed().forEach { r ->
                        for (i in r.start.value until r.end.value) check(played.add(i)) { "played twice" }
                    }
                    is Step.Interrupt -> {
                        val out = ledger.interrupt(s.current)
                        out.played.forEach { r -> for (i in r.start.value until r.end.value) check(played.add(i)) { "played twice" } }
                        out.dropped.forEach { r -> for (i in r.start.value until r.end.value) check(dropped.add(i)) { "dropped twice" } }
                    }
                }
            }
            val last = ledger.interrupt()
            last.played.forEach { r -> for (i in r.start.value until r.end.value) check(played.add(i)) { "played twice" } }
            last.dropped.forEach { r -> for (i in r.start.value until r.end.value) check(dropped.add(i)) { "dropped twice" } }
            (played intersect dropped).size shouldBe 0
            (played union dropped) shouldBe (acceptedStream union dropped)
            ledger.unrendered shouldBe 0L
        }
    }

    @Test
    fun aCutIsItemRelativeAndNeverBeyondWhatWasReceivedOfThatItem() = runTest {
        checkAll(ITERATIONS, steps) { script ->
            val ledger = PlaybackLedger()
            val received = HashMap<LiveVoiceItemId, Long>()
            script.map(::step).forEach { s ->
                when (s) {
                    is Step.Accept -> { ledger.accept(s.item, s.count); received[s.item] = (received[s.item] ?: 0L) + s.count }
                    is Step.Skip -> { ledger.skip(s.item, s.count); received[s.item] = (received[s.item] ?: 0L) + s.count }
                    is Step.Render -> ledger.render(s.total)
                    Step.Report -> ledger.takePlayed()
                    is Step.Interrupt -> ledger.interrupt(s.current).cuts.forEach {
                        it.position.value shouldBeLessThanOrEqual (received[it.item] ?: 0L)
                        it.position.value shouldBeGreaterThanOrEqual 0L
                    }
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
            cut.position.value shouldBe minOf(target.toLong(), total)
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
        ledger.takePlayed().flatMap { listOf(it.start.value, it.end.value) }.shouldContainExactly(1_000L, 1_200L)
        ledger.interrupt(B).cuts.single().position.value shouldBe 200L
    }
}

private fun apply(ledger: PlaybackLedger, step: Step) {
    when (step) {
        is Step.Accept -> ledger.accept(step.item, step.count)
        is Step.Skip -> ledger.skip(step.item, step.count)
        is Step.Render -> ledger.render(step.total)
        Step.Report -> ledger.takePlayed()
        is Step.Interrupt -> ledger.interrupt(step.current)
    }
}
