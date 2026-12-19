package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.mailbox.MailboxParticipant
import ca.oculair.baken.data.messaging.IrohAgentMessageRouter
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Lanes v1: a send addressed by id to a lane:work conversation is dropped AND the sender is
 * told why. Drives the real receiver (router + respond) into the real ack classification the
 * sender runs; asserting only that the work conversation received nothing would pass even if
 * the sender saw a silent success.
 */
class LaneDropReachesSenderTest {
    private fun state(id: String, tag: String) = IrohAgentMessageRouter.ConversationState(
        Conversation(ConversationId(id), AgentId("target"), tags = listOf(tag)), busy = false,
    )

    private val delivered = mutableListOf<String>()
    private val observed = mutableListOf<IrohAgentMessage>()
    private val identityDir = kotlin.io.path.createTempDirectory("lane-identities").toFile()
    private val senderIdentity = IrohAgentIdentity.loadOrCreate("other", identityDir)

    @AfterTest
    fun cleanupIdentities() { identityDir.deleteRecursively() }

    private val receiver = IrohAgentMessageReceiver(
        router = IrohAgentMessageRouter("target"),
        conversationsFor = { agentId ->
            if (agentId == "target") {
                listOf(state("work-1", "lane:work"), state("home-conv", "lane:home"), state("inbox-1", "lane:inbox"))
            } else {
                emptyList()
            }
        },
        onDeliver = { message, decision ->
            observed += message
            when (decision) {
                is IrohAgentMessageRouter.RoutingDecision.Deliver -> {
                    delivered += decision.conversationId
                    DeliveryOutcome(true)
                }
                is IrohAgentMessageRouter.RoutingDecision.Dropped -> DeliveryOutcome(false, decision.reason)
                else -> error("unexpected $decision")
            }
        },
        authenticate = { message, peer -> message.isFromIdentityIn(identityDir, peer) },
    )

    private val sender = IrohAgentMessageSender(
        endpointProvider = { error("no dial in this test") },
        resolver = IrohAgentAddressResolver(
            HostEndpointAddressStore(
                java.io.File.createTempFile("lane-drop", ".kv").apply { deleteOnExit() },
                object : ca.oculair.baken.data.controller.node.iroh.LocalBackendAdminStore(
                    java.io.File.createTempFile("lane-drop-backend", ""),
                ) {
                    override fun agentExists(agentId: String): Boolean = true
                },
            ),
        ),
    )

    private fun senderSees(message: IrohAgentMessage, target: IrohAgentMessageReceiver = receiver): AgentSendResult = runBlocking {
        val outcome = target.respond(message, senderIdentity.nodeIdHex)
        sender.classifyAck(
            message,
            IrohAgentMessageAck(message.msgId, accepted = true, applicationDelivered = outcome.delivered, reason = outcome.reason),
        )
    }

    @Test
    fun sendToWorkConversationByIdIsRefusedAndTheSenderSeesWhy() {
        val result = senderSees(IrohAgentMessage("other", "target", "hi", "m-1", 1L, conversationId = "work-1"))
        val accepted = assertIs<AgentSendResult.Accepted>(result)
        assertEquals("target_is_work_lane", accepted.reason)
        assertTrue(delivered.isEmpty(), "nothing may reach any conversation")
    }

    @Test
    fun deniedLaneResultsAndRetriesKeepIdentityAndCorrelation() {
        val correlation = mapOf("bead" to "x=y", "moleculeRun" to "42")
        val messages = listOf(
            IrohAgentMessage("other", "target", "hi", "home-1", 1L, lane = "home", correlation = correlation) to
                "home_lane_forbidden",
            IrohAgentMessage("other", "target", "hi", "home-2", 1L, conversationId = "home-conv", correlation = correlation) to
                "home_lane_forbidden",
            IrohAgentMessage("other", "target", "hi", "work-1", 1L, conversationId = "work-1", correlation = correlation) to
                "target_is_work_lane",
        )
        for ((message, reason) in messages) {
            val first = assertIs<AgentSendResult.Accepted>(senderSees(IrohAgentMessage.decode(message.encode())))
            val retry = assertIs<AgentSendResult.Accepted>(senderSees(IrohAgentMessage.decode(message.encode())))
            assertEquals(reason, first.reason)
            // A definite rejection releases its reservation (conversation-lanes-v1), so the
            // retry is evaluated again and reports the same reason rather than a duplicate.
            assertEquals(reason, retry.reason)
            assertEquals(message.msgId, first.msgId)
            assertEquals(message.msgId, retry.msgId)
            assertEquals(correlation, IrohAgentMessage.decode(message.encode()).correlation)
        }
        // Policy drops return before application delivery (mr49w), so neither attempt is observed.
        assertTrue(observed.isEmpty())
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun anUnavailableMailboxIsUnaddressableEvenAfterTransportAcceptance() {
        val target = IrohAgentMessageReceiver(
            router = IrohAgentMessageRouter("target"),
            conversationsFor = { error("No chat lookup for a refused recipient") },
            onDeliver = { _, _ -> error("No delivery to a refused recipient") },
            authenticate = { message, peer -> message.isFromIdentityIn(identityDir, peer) },
            targetExists = { false },
        )
        val message = IrohAgentMessage("other", "missing", "hi", "m-missing", 1L)
        val result = senderSees(message, target)
        assertEquals(AgentSendResult.Unaddressable("missing", "target_not_authorized"), result)
    }

    @Test
    fun recipientRefusalRequiresAMatchingAcceptedAcknowledgement() {
        val message = IrohAgentMessage("other", "target", "hi", "m-ack", 1L)
        val ack = IrohAgentMessageAck(message.msgId, accepted = true, reason = "target_not_authorized")
        assertIs<AgentSendResult.Failed>(sender.classifyAck(message, ack.copy(msgId = "unrelated")))
        assertIs<AgentSendResult.Failed>(sender.classifyAck(message, ack.copy(accepted = false)))
        val pending = ack.copy(reason = "not_holder")
        assertEquals(AgentSendResult.Accepted(message.msgId, "target", "not_holder"), sender.classifyAck(message, pending))
    }

    @Test
    fun theSameSenderWithoutALaneReachesOnlyTheDurableInbox() {
        val store = ca.oculair.baken.data.mailbox.storage.FileAgentMailboxStore(identityDir.resolve("mailbox"))
        val target = IrohAgentMessageReceiver(
            router = IrohAgentMessageRouter("target"),
            conversationsFor = { error("No chat lookup for mailbox delivery") },
            onDeliver = { _, _ -> error("No chat delivery") },
            authenticate = { message, peer -> message.isFromIdentityIn(identityDir, peer) },
            targetExists = { it.toAgentId == "target" },
            mailboxStore = store,
        )
        val result = senderSees(IrohAgentMessage("other", "target", "hi", "m-2", 1L), target)
        assertIs<AgentSendResult.Delivered>(result)
        assertEquals("hi", store.list(MailboxParticipant("target"), "inbox").single().body)
        assertTrue(delivered.isEmpty())
    }
}
