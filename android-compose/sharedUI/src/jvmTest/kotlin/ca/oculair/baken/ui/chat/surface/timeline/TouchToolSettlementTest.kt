@file:OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)

package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import ca.oculair.baken.data.chat.send.ConversationSendQueue
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.chat.send.QueuedChatSend
import ca.oculair.baken.data.chat.send.QueuedSendId
import ca.oculair.baken.data.runtime.LoopPhase
import ca.oculair.baken.data.runtime.RuntimeLiveStatus
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import kotlinx.coroutines.flow.MutableStateFlow
import ca.oculair.baken.data.model.AssistantMessage
import ca.oculair.baken.data.model.ToolCall
import ca.oculair.baken.data.model.ToolCallMessage
import ca.oculair.baken.data.model.ToolReturnMessage
import ca.oculair.baken.data.model.UserMessage
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.surface.ChatSurfaceUiTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertTrue

class TouchToolSettlementTest {
    private val conversation = TimelineUiFrameRecorder.CONVERSATION
    private val ready = ChatUiState(conversationState = ConversationState.Ready(conversation), isLoadingMessages = false)
    private val history = (20 downTo 1).map {
        AssistantMessage(id = "old-$it", contentRaw = JsonPrimitive("Prior answer $it"), date = "2026-10-01T01:00:%02dZ".format(it))
    }
    private val prompt = UserMessage(
        id = "cm-user-test", otid = "test", contentRaw = JsonPrimitive("Check status"), date = "2026-10-01T01:01:00Z",
    )
    private val call = ToolCallMessage(
        id = "tool", toolCalls = listOf(ToolCall(id = "call", name = "Bash", arguments = "{}")),
        runId = "run-1", date = "2026-10-01T01:01:01Z",
    )
    private val result = ToolReturnMessage(
        id = "result", toolCallId = "call", toolReturnRaw = JsonPrimitive("ok"), date = "2026-10-01T01:01:02Z",
    )
    private val reply = AssistantMessage(
        id = "reply", contentRaw = JsonPrimitive("All good."), runId = "run-2", date = "2026-10-01T01:01:03Z",
    )

    @Test
    fun toolReplySettlesWithoutReversing() = replayTurn(::checkMotion)

    @Test
    fun queuedThenStartedDoesNotRemoveTheRunningPrompt() = replayTurn { frames ->
        val before = frames.last { it.step == "tool" }
        val key = before.keys.single { it.contains("test") }
        frames.filter { it.step == "queued" || it.step == "started" }.forEach { frame ->
            assertTrue(frame.keys.count { it == key } == 1, frame.toString())
        }
    }

    private fun replayTurn(check: (List<UiFrame>) -> Unit) = runComposeUiTest {
        val main = ManualMainDispatcher()
        Dispatchers.setMain(main)
        try {
            val rig = runBlocking { TimelineDomainRig.open(TimelineScope("backend", conversation, "agent")) }
            try {
                TimelineUiFrameRecorder(this, rig, main).use { replay(rig, it); check(it.frames) }
            } finally {
                runBlocking { rig.close() }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun replay(rig: TimelineDomainRig, recorder: TimelineUiFrameRecorder) {
        val port = ChatSurfaceUiTest.TestPort(ready)
        runBlocking { rig.openOn(history) }
        val status = MutableStateFlow(RuntimeLiveStatus())
        recorder.mountTouch(object : ChatSessionPort by port {
            override val liveStatus = status
        })
        recorder.advanceUntil("open", 30) { recorder.frames.last().rows.size > 3 && recorder.isQuiet }
        port.ui.value = ready.copy(isStreaming = true, isAgentTyping = true)
        val stream = runBlocking {
            rig.send(prompt)
            rig.beginStream().also { it.emit(prompt); it.emit(call) }
        }
        recorder.advance("tool", 24)
        val working = port.ui.value
        val send = QueuedChatSend(QueuedSendId("test"), QueueConversationId(conversation), prompt.content)
        port.ui.value = working.copy(sendQueue = ConversationSendQueue(queuedOnServer = send))
        recorder.advance("queued", 4)
        port.ui.value = working
        recorder.advance("started", 4)
        runBlocking { stream.emit(result) }
        recorder.advance("return", 6)
        runBlocking { stream.emit(reply) }
        recorder.advance("reply", 6)
        runBlocking { stream.done() }
        status.value = RuntimeLiveStatus(phase = LoopPhase.ProcessingResponse)
        recorder.advance("closed", 14)
        port.ui.value = ready
        recorder.advance("visual", 3)
        status.value = RuntimeLiveStatus()
        recorder.advance("idle", 2)
        runBlocking { rig.settle(listOf(reply, result, call, prompt.copy(id = "msg-prompt")) + history) }
        recorder.advanceUntil("rest", 40) { rig.drained && recorder.isQuiet }
        recorder.writeFrameLog("touch-tool")
    }

    private fun checkMotion(frames: List<UiFrame>) {
        val window = frames.drop(frames.indexOfLast { it.step == "reply" })
        val first = window.first()
        assertTrue(first.atNewestEdge)
        val anchors = first.rows.filter { it.key.contains("old-") && it.top >= 0 }
        assertTrue(anchors.isNotEmpty(), first.toString())
        for (anchor in anchors) {
            val tops = window.map { frame -> frame.rows.single { it.key == anchor.key }.top }
            assertTrue(tops == tops.sorted(), "${anchor.key}: $tops")
        }
        assertTrue(window.last().atNewestEdge)
    }
}
