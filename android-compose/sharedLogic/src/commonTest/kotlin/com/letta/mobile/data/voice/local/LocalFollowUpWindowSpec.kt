package com.letta.mobile.data.voice.local

import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.engine.VoiceEarEvent
import com.letta.mobile.data.voice.pipeline.SeenEvents
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private suspend fun waitFor(what: () -> Boolean) = withTimeout(5_000) { while (!what()) delay(2) }

/**
 * The bounded follow-up window is the local recogniser's own patience: silence once the window is open
 * closes it, speech heard first keeps it from closing, and nothing here is a timer of the loop's.
 */
class LocalFollowUpWindowSpec : FunSpec({
    class Rig {
        val recognizer = FakeLocalRecognizer()
        val ear = LocalVoiceEar(recognizer, null, LocalEarConfig(pauseDuringOutput = false))
        val scope = CoroutineScope(Dispatchers.Default)
        val events = SeenEvents<VoiceEarEvent>()
        val job: Job = scope.launch { ear.listen().collect { events.add(it) } }

        fun seen(): List<VoiceEarEvent> = events.snapshot()

        suspend fun recognition(count: Int) = waitFor { recognizer.recognitions.size >= count }

        fun stop() {
            job.cancel()
            scope.coroutineContext[Job]?.cancel()
        }
    }

    test("a local ear can bound a window, and silence in it closes it") {
        val rig = Rig()
        rig.recognition(1)
        rig.ear.openFollowUpWindow() shouldBe true
        rig.recognizer.current.send(LocalRecognitionEvent.Ready, LocalRecognitionEvent.Failed(LocalRecognitionError.SPEECH_TIMEOUT))
        waitFor { VoiceEarEvent.FollowUpClosed in rig.seen() }
        rig.seen().count { it == VoiceEarEvent.FollowUpClosed } shouldBe 1
        rig.stop()
    }

    test("a window closes once, and silence outside a window never reports one") {
        val rig = Rig()
        rig.recognition(1)
        rig.recognizer.current.send(LocalRecognitionEvent.Ready, LocalRecognitionEvent.Failed(LocalRecognitionError.NO_MATCH))
        rig.recognition(2)
        delay(50)
        (VoiceEarEvent.FollowUpClosed in rig.seen()) shouldBe false
        rig.ear.openFollowUpWindow()
        rig.recognizer.current.send(LocalRecognitionEvent.Ready, LocalRecognitionEvent.Failed(LocalRecognitionError.NO_MATCH))
        waitFor { VoiceEarEvent.FollowUpClosed in rig.seen() }
        rig.recognition(3)
        rig.recognizer.current.send(LocalRecognitionEvent.Ready, LocalRecognitionEvent.Failed(LocalRecognitionError.NO_MATCH))
        rig.recognition(4)
        delay(50)
        rig.seen().count { it == VoiceEarEvent.FollowUpClosed } shouldBe 1
        rig.stop()
    }

    test("speech heard in the window keeps it from closing on the silence that follows the turn") {
        val rig = Rig()
        rig.recognition(1)
        rig.ear.openFollowUpWindow()
        rig.recognizer.current.send(
            LocalRecognitionEvent.Ready,
            LocalRecognitionEvent.Partial(VoiceText("and one more thing")),
            LocalRecognitionEvent.EndOfSpeech,
            LocalRecognitionEvent.Final(VoiceText("and one more thing")),
        )
        rig.recognition(2)
        rig.recognizer.current.send(LocalRecognitionEvent.Ready, LocalRecognitionEvent.Failed(LocalRecognitionError.NO_MATCH))
        rig.recognition(3)
        delay(50)
        (VoiceEarEvent.FollowUpClosed in rig.seen()) shouldBe false
        rig.stop()
    }
})
