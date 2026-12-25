package ca.oculair.baken.data.transport.appserver.stop

import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.chat.stop.RunningReplyStop
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@OptIn(ExperimentalCoroutinesApi::class)
class DisplayedStopControllerTest {
    private val calls = mutableListOf<Pair<DisplayedStop, RequestId>>()
    private val replies = Channel<StopAnswer>(Channel.UNLIMITED)
    private val notices = mutableListOf<StopAnswer.Refused>()
    private var refreshes = 0
    private var failRefresh = false
    private val endpoint = object : StopEndpoint {
        override suspend fun stop(agent: AgentId, conversation: ConversationId, turn: AppServerTurnId, key: RequestId): StopAnswer {
            calls += DisplayedStop(agent, conversation, turn, this) to key
            return replies.receive()
        }
        override suspend fun resync(agent: AgentId, conversation: ConversationId) {
            refreshes++
            check(!failRefresh)
        }
    }
    private val t = DisplayedStop(AgentId("a"), ConversationId("default"), AppServerTurnId("T"), endpoint)
    private val u = t.copy(turn = AppServerTurnId("U"))
    private val unknown = StopAvailability.Unknown(t.agent to t.conversation, endpoint)
    private val availability = MutableSharedFlow<StopAvailability>()
    private lateinit var controller: StopController

    private suspend fun TestScope.start() {
        controller = StopController(backgroundScope, availability)
        backgroundScope.launch { controller.notices.toList(notices) }
        runCurrent()
        show(StopAvailability.Offered(t))
    }

    private suspend fun TestScope.show(value: StopAvailability) {
        availability.emit(value)
        runCurrent()
    }

    private fun TestScope.answer(value: StopAnswer) {
        replies.trySend(value)
        runCurrent()
    }

    @Test fun joiningPlainStopHoldsThroughSharedAnswer() = runTest {
        start()
        val first = async { controller.stopRunning() }
        runCurrent()
        val holds = mutableListOf<String>()
        controller.press(t) {
            holds += "installed"
            val settle: suspend (Boolean) -> Unit = { keep -> holds += "settled:$keep" }
            settle
        }
        runCurrent()
        assertEquals(listOf("installed"), holds)
        show(StopAvailability.Idle)
        answer(StopAnswer.Accepted)
        assertEquals(RunningReplyStop.Accepted, first.await())
        assertEquals(listOf("installed", "settled:true"), holds)
        assertEquals(1, calls.size)
    }

    @Test fun joiningAfterPendingReturnsPending() = runTest {
        start()
        failRefresh = true
        val first = async { controller.stopRunning() }
        runCurrent()
        answer(StopAnswer.Pending)
        assertEquals(RunningReplyStop.Pending, first.await())
        assertEquals(RunningReplyStop.Pending, controller.stopRunning())
        assertEquals(1, calls.size)
    }

    @Test fun sendNowJoinsExactStopAndDoesNotRetarget() = runTest {
        start()
        val first = async { controller.stopRunning() }
        runCurrent()
        assertEquals(t, calls.single().first)
        val duplicate = async { controller.stopRunning() }
        runCurrent()
        show(StopAvailability.Offered(u))
        answer(StopAnswer.Stale)
        assertEquals(RunningReplyStop.Stale, first.await())
        assertEquals(RunningReplyStop.Stale, duplicate.await())
        assertEquals(listOf(t), calls.map { it.first })
    }

    @Test fun sendNowWithUnknownStateDoesNotSendACommand() = runTest {
        start()
        show(unknown)
        assertEquals(RunningReplyStop.Unknown, controller.stopRunning())
        assertEquals(emptyList(), calls)
    }

    @Test fun offersCompareByHandle() = runTest {
        start()
        val stop = controller.chatStop()
        val first = stop.value
        assertEquals(first, stop.value)
        show(StopAvailability.Offered(u))
        assertNotEquals(first, stop.value)
    }

    @Test fun capturedAfterReplacement() = runTest {
        start()
        show(StopAvailability.Offered(u))
        controller.press(t)
        answer(StopAnswer.Accepted)
        assertEquals(listOf(t), calls.map { it.first })
        assertEquals(StopButton.Offered(u), controller.state.value)
        controller.press(u)
        runCurrent()
        assertEquals(u, calls.last().first)
    }

    @Test fun lateRefusal() = runTest {
        start()
        controller.press(t)
        runCurrent()
        show(StopAvailability.Offered(u))
        answer(StopAnswer.Refused("unsupported"))
        assertEquals(StopButton.Offered(u), controller.state.value)
        assertEquals(emptyList(), notices)
    }

    @Test fun unknownOncePerEpisode() = runTest {
        start()
        show(unknown)
        show(unknown)
        assertEquals(StopButton.Hidden, controller.state.value)
        assertEquals(1, refreshes)
        show(StopAvailability.Offered(t))
        show(unknown)
        assertEquals(2, refreshes)
    }

    @Test fun doublePress() = runTest {
        start()
        controller.press(t)
        controller.press(t)
        answer(StopAnswer.Accepted)
        controller.press(t)
        runCurrent()
        assertEquals(1, calls.size)
    }

    @Test fun acceptedAcrossReconnect() = runTest {
        start()
        controller.press(t)
        answer(StopAnswer.Accepted)
        show(unknown)
        assertEquals(StopButton.Stopping(t), controller.state.value)
        show(StopAvailability.Offered(t))
        assertEquals(StopButton.Stopping(t), controller.state.value)
        show(StopAvailability.Idle)
        assertEquals(StopButton.Hidden, controller.state.value)
    }

    @Test fun pendingRefreshCanConfirmAnUnchangedSnapshot() = runTest {
        start()
        controller.press(t)
        answer(StopAnswer.Pending)
        assertEquals(StopButton.Offered(t), controller.state.value)
        controller.press(t)
        runCurrent()
        assertEquals(2, calls.size)
        assertEquals(calls.first().second, calls.last().second)
    }

    @Test fun failedRefreshRequiresFreshOfferAndExplicitPress() = runTest {
        failRefresh = true
        start()
        controller.press(t)
        answer(StopAnswer.Pending)
        assertEquals(1, refreshes)
        assertEquals(StopButton.Stopping(t), controller.state.value)
        show(StopAvailability.Offered(t))
        assertEquals(StopButton.Offered(t), controller.state.value)
        assertEquals(1, calls.size)
        controller.press(t)
        runCurrent()
        assertEquals(2, calls.size)
        assertEquals(calls.first().second, calls.last().second)
    }

    @Test fun staleRefreshesSilently() = runTest {
        start()
        controller.press(t)
        answer(StopAnswer.Stale)
        assertEquals(1, refreshes)
        assertEquals(emptyList(), notices)
    }

    @Test fun refusalReoffersWithNewKey() = runTest {
        start()
        controller.press(t)
        val refusal = StopAnswer.Refused("abort_failed")
        answer(refusal)
        assertEquals(StopButton.Offered(t), controller.state.value)
        assertEquals(listOf(refusal), notices)
        controller.press(t)
        runCurrent()
        assertNotEquals(calls.first().second, calls.last().second)
    }

    @Test fun drawnStopStillTargetsItsOwnTurn() = runTest {
        start()
        val chat = controller.chatStop()
        runCurrent()
        val drawn = chat.value as? ChatStop.Offered
        show(StopAvailability.Offered(u))
        drawn?.press()
        runCurrent()
        assertEquals(listOf(t), calls.map { it.first })
        show(unknown)
        assertEquals(ChatStop.Hidden, chat.value)
    }

    @Test fun rebindingKeepsStoppingAndAnotherConversationIsIndependent() = runTest {
        start()
        val second = StopController(backgroundScope, availability)
        val chat = controller.chatStop()
        val other = second.chatStop()
        runCurrent()
        show(StopAvailability.Offered(t))
        (chat.value as? ChatStop.Offered)?.press()
        answer(StopAnswer.Accepted)
        val rebound = controller.chatStop()
        runCurrent()
        assertEquals(ChatStop.Stopping, rebound.value)
        assertEquals(true, other.value is ChatStop.Offered)
    }
}
