package com.letta.mobile.desktop

import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.UserMessage
import com.letta.mobile.data.chat.voicecall.filing.VoiceCallFilings
import com.letta.mobile.data.timeline.CanonicalTimelineCoordinator
import com.letta.mobile.data.timeline.TimelineStreamFrame
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import com.letta.mobile.desktop.chat.DesktopChatController
import com.letta.mobile.desktop.chat.FakeDesktopChatGateway
import com.letta.mobile.desktop.chat.TEST_ROSTER
import com.letta.mobile.desktop.data.EmptyTimelineStore
import com.letta.mobile.desktop.data.NoTimelineTransport
import com.letta.mobile.desktop.data.openDesktopCanonicalPresentation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A finished turn that only filed a live voice call stays silent even when the person has since opened another conversation. */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopShellVoiceCallFilingTest {
    private val journalEntry = listOf(
        "<voice_call call=\"call-1\" started=\"2026-12-10T23:30:00Z\" ended=\"2026-12-10T23:32:05Z\">",
        "This is the transcript of a live voice call you just had with the user. Acknowledge it with only: Noted.",
        "[00:01] user: Remind me to call the dentist.",
        "[00:04] you (voice): I will.",
        "</voice_call>",
    ).joinToString("\n")

    @Test
    fun aFiledCallStaysSilentAfterAnotherConversationIsSelected() = runTest {
        val gateway = FakeDesktopChatGateway(conversationIds = listOf("conv-1", "conv-2"))
        val coordinator = CanonicalTimelineCoordinator(EmptyTimelineStore(), NoTimelineTransport)
        val owners = mutableMapOf<String, CanonicalTimelineCoordinator.Owner>()
        val controller = DesktopChatController(
            bootstrapState = defaultDesktopBootstrapState(), scope = this,
            rosterProvider = TEST_ROSTER, gatewayFactory = { gateway },
        )
        controller.canonicalEligible = { true }
        controller.canonicalOpen = { request ->
            val owner = coordinator.acquire(TimelineScope("backend", request.conversationId, request.agentId))
            owners[request.conversationId] = owner
            openDesktopCanonicalPresentation(coordinator, owner, request.scope)
        }
        val filings = VoiceCallFilings()
        controller.start()
        runCurrent()
        val following = launch {
            filings.follow(controller.canonicalPresentation) { controller.state.value.selectedConversationId?.let(::ConversationId) }
        }
        controller.selectConversation("conv-1")
        runCurrent()
        val owner = checkNotNull(owners["conv-1"])
        val fence = coordinator.beginLive(owner)
        val entry = UserMessage(
            id = "entry", contentRaw = JsonPrimitive(journalEntry), date = "2026-12-10T23:32:06Z",
            otid = "voice-call-call-1", runId = "run-1",
        )
        assertTrue(coordinator.ingest(owner, fence, TimelineStreamFrame.Message(entry)))
        runCurrent()

        controller.selectConversation("conv-2")
        runCurrent()

        assertTrue(controller.filesVoiceCall("conv-1", filings), "conv-1's turn filed a call, though conv-2 is selected now")
        assertFalse(controller.filesVoiceCall("conv-2", filings), "conv-2 filed nothing")
        following.cancel()
        controller.close()
        runCurrent()
    }
}
