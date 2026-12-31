package ca.oculair.baken.ui.chat.session

import ca.oculair.baken.data.chat.runtime.ChatComposerState
import ca.oculair.baken.data.chat.runtime.ChatSessionState
import ca.oculair.baken.data.chat.runtime.SendId
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest

class DraftWriterRaceTest {
    @Test
    fun editingAndFinishingTenThousandTimes() = runTest {
        val memory = MutableStateFlow(ChatSessionState())
        val port = TimelineChatSessionPort(
            FakeTimelineChatSession(), TimelineChatTarget("a", "agent", "c"), backgroundScope,
            TimelineChatSessionOptions(memory = memory),
        )
        port.actions.updateComposerText("initial")
        val barrier = CyclicBarrier(2)
        val writer = thread {
            repeat(10_000) {
                barrier.await()
                port.actions.updateComposerText("input-$it")
                barrier.await()
            }
        }
        var lost = 0
        repeat(10_000) {
            val id = SendId(memory.value.draftKey, ChatComposerState(text = "previous"))
            memory.update { current -> id.handOver(id.reserve(current)) }
            barrier.await()
            memory.update { current -> id.settle(current) }
            barrier.await()
            if (memory.value.composer.text != "input-$it") lost++
        }
        writer.join()
        assertEquals(0, lost)
    }
}
