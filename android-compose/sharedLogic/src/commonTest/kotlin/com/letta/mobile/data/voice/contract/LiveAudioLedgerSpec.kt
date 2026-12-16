package com.letta.mobile.data.voice.contract

import com.letta.mobile.data.voice.host.v2.base.CallSample
import com.letta.mobile.data.voice.host.v2.live.LiveAudioLedger
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll

/** Laws of the live audio ledger over generated delivery and playback sequences: integer samples, truncation never above played. */
class LiveAudioLedgerSpec : FunSpec({
    /** One step: deliver a delta of `samples` at the running end, or report `played` cumulative samples (possibly beyond what exists). */
    data class Step(val deliver: Int, val playedTo: Long)

    val step: Arb<Step> = Arb.bind(Arb.int(0..1_920), Arb.long(0L..2_000_000L)) { delivered, playedTo ->
        Step(delivered, playedTo)
    }
    val steps: Arb<List<Step>> = Arb.list(step, 0..60)

    test("played never exceeds delivered, never moves back, and truncation equals played") {
        checkAll(steps) { sequence ->
            val ledger = LiveAudioLedger()
            var end = 0L
            var lastPlayed = 0L
            for (step in sequence) {
                ledger.deliver("i", CallSample(end), step.deliver)
                end += step.deliver
                ledger.play("i", CallSample(step.playedTo))
                val played = ledger.playedOf("i").value
                played shouldBeLessThanOrEqual ledger.deliveredOf("i").value
                played shouldBeGreaterThanOrEqual lastPlayed
                ledger.truncation("i").value shouldBe played
                lastPlayed = played
            }
            ledger.deliveredOf("i").value shouldBe end
        }
    }

    test("items are counted apart") {
        val ledger = LiveAudioLedger()
        ledger.deliver("a", CallSample(0), 100)
        ledger.deliver("b", CallSample(0), 40)
        ledger.play("a", CallSample(100))
        ledger.play("b", CallSample(1_000))
        ledger.playedOf("a").value shouldBe 100
        ledger.playedOf("b").value shouldBe 40
    }

    test("an unknown item has nothing delivered, played or dropped") {
        val ledger = LiveAudioLedger()
        ledger.deliveredOf("x").value shouldBe 0
        ledger.truncation("x").value shouldBe 0
        ledger.droppedOf("x") shouldBe emptyList()
    }

    test("a malformed delta counts no samples") {
        LiveAudioLedger().samplesOf("***not base64***") shouldBe 0
    }
})
