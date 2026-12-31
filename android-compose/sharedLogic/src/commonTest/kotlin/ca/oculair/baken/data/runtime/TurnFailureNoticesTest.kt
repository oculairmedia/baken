package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.delivery.DeliveryFailureNotices
import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * letta-mobile-br5g0: the dead-turn vs delivered-then-failed split and the
 * per-family copy that replaces the silent dead turn.
 */
class TurnFailureNoticesTest {
    @Test fun spentIsNotAnInvitationToResend() {
        val reason = "delivery spent"
        val kind = DeliveryFailureNotices.holderRefusalKind(reason)
        assertEquals("Outcome unknown. Check the agent's work first.", DeliveryFailureNotices.copyFor(kind, reason))
    }

    @Test
    fun holderRefusalsSurviveTheSanitizedFailurePath() {
        val cases = mapOf(
            "device offline; not sent" to "device is offline",
            "moving; not sent" to "agent is moving",
            "busy" to "agent is busy",
            "delivery unknown" to "Refresh to check",
            "not supported yet" to "not supported yet",
            "not_holder: agent lives on private-node" to "server does not hold the agent",
        )
        cases.forEach { (error, expected) ->
            val reason = InputAcceptance.NotEnqueued(error).failureReason
            val notice = assertNotNull(TurnFailureNotices.forFailedTerminal(reason, false))
            assertTrue(notice.message.contains(expected), notice.message)
            assertFalse(notice.message.contains("private-node"))
            if (error == "delivery unknown") assertFalse(notice.message.contains("not sent"))
            assertEquals(notice, TurnFailureNotices.forFailedTerminal(notice.message, false, kindHint = notice.kind))
        }
    }

    @Test
    fun providerRefusalWithoutDeliveredContentGetsRefusalCopy() {
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = "Model provider error: Provider finish_reason: content_filter",
            deliveredAssistantContent = false,
        )
        assertNotNull(notice)
        assertEquals("content_filter", notice.kind)
        assertTrue(notice.message.contains("refused"))
    }

    @Test
    fun completedReplySuppressesTheNoticeEntirely() {
        assertNull(
            TurnFailureNotices.forFailedTerminal(
                reason = "Model provider error: Provider finish_reason: content_filter",
                deliveredAssistantContent = true,
                mainReplyCompleted = true,
            ),
        )
    }

    @Test
    fun partialDeliveredContentStillSurfacesANotice() {
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = "Model provider error: Provider finish_reason: content_filter",
            deliveredAssistantContent = true,
            mainReplyCompleted = false,
        )
        assertNotNull(notice)
        assertEquals("content_filter", notice.kind)
    }

    @Test
    fun missingReasonFallsBackToGenericCopy() {
        val notice = TurnFailureNotices.forFailedTerminal(reason = null, deliveredAssistantContent = false)
        assertNotNull(notice)
        assertEquals("other", notice.kind)
        assertEquals(TurnFailureNotices.GENERIC_MESSAGE, notice.message)
    }

    @Test
    fun cancelledTerminalGetsExplicitTypedCopy() {
        val notice = TurnFailureNotices.forCancelledTerminal()

        assertEquals(TurnFailureNotices.CANCELLED_KIND, notice.kind)
        assertEquals("Previous response cancelled.", notice.message)
        assertFalse(notice.message.contains("failed", ignoreCase = true))
    }

    @Test
    fun eachFamilyGetsItsOwnCopy() {
        val reasons = listOf(
            "Model provider error: Provider finish_reason: content_filter",
            "HTTP 429 rate limit exceeded",
            "request timed out after 60000ms",
            "Model provider error: upstream returned 500",
            "empty response from model",
            "Conversation conv-1 is busy with run local-run-7",
            "Run ended while waiting for approval of 1 tool call",
            "invalid tool call ids: toolu-abc",
            "turn aborted by client cancel",
        )
        val notices = reasons.map {
            TurnFailureNotices.forFailedTerminal(it, deliveredAssistantContent = false)!!
        }
        assertEquals(reasons.size, notices.map { it.kind }.toSet().size)
        assertEquals(reasons.size, notices.map { it.message }.toSet().size)
    }

    @Test
    fun copyNeverEchoesTheRawReason() {
        val secret = "Model provider error: token sk-live-abcdef leaked in prompt"
        val notice = TurnFailureNotices.forFailedTerminal(secret, deliveredAssistantContent = false)
        assertNotNull(notice)
        assertFalse(notice.message.contains("sk-live-abcdef"))
        assertFalse(notice.kind.contains("sk-live-abcdef"))
    }

    @Test
    fun onlyTerminalSuccessStopsCountAsMainReplyComplete() {
        assertTrue(TurnFailureNotices.isCompletedMainReplyStopReason("end_turn"))
        assertTrue(TurnFailureNotices.isCompletedMainReplyStopReason("stop_sequence"))
        assertTrue(TurnFailureNotices.isCompletedMainReplyStopReason("max_tokens"))
        assertTrue(TurnFailureNotices.isCompletedMainReplyStopReason("length"))
        assertFalse(TurnFailureNotices.isCompletedMainReplyStopReason("requires_approval"))
        assertFalse(TurnFailureNotices.isCompletedMainReplyStopReason("error"))
        assertFalse(TurnFailureNotices.isCompletedMainReplyStopReason("cancelled"))
        assertFalse(TurnFailureNotices.isCompletedMainReplyStopReason(null))
        assertFalse(TurnFailureNotices.isCompletedMainReplyStopReason(""))
    }

    @Test
    fun knownKindHintWinsOverReclassifyingTheCopy() {
        // letta-mobile-br5g0 (codex review): the Iroh path supplies the fixed
        // copy as `reason`; classifying it downgrades the family. A known
        // wire-carried kind must win.
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = TurnFailureNotices.messageFor("content_filter"),
            deliveredAssistantContent = false,
            kindHint = "content_filter",
        )
        assertEquals("content_filter", notice?.kind)
        assertEquals(TurnFailureNotices.messageFor("content_filter"), notice?.message)
    }

    @Test
    fun unknownKindHintFallsBackToClassifyingReason() {
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = "Model provider error: Provider finish_reason: content_filter",
            deliveredAssistantContent = false,
            kindHint = "app_server_turn_failed",
        )
        assertEquals("content_filter", notice?.kind)
    }

    @Test
    fun isKnownKindAcceptsOnlyClassifierFamilies() {
        assertTrue(TurnFailureNotices.isKnownKind("content_filter"))
        assertTrue(TurnFailureNotices.isKnownKind(TurnFailureNotices.CANCELLED_KIND))
        assertTrue(TurnFailureNotices.isKnownKind("other"))
        assertFalse(TurnFailureNotices.isKnownKind("app_server_turn_failed"))
        assertFalse(TurnFailureNotices.isKnownKind("cursor_expired"))
        assertFalse(TurnFailureNotices.isKnownKind(null))
        assertFalse(TurnFailureNotices.isKnownKind(""))
    }

    @Test
    fun anUnconfirmedDeliveryAsksForARefreshNotAResend() {
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = InputAcceptance.Unconfirmed.failureReason,
            deliveredAssistantContent = false,
        )
        assertEquals(DeliveryFailureNotices.DELIVERY_UNCONFIRMED_KIND, notice?.kind)
        assertEquals(
            "Message delivery could not be confirmed. Refresh to check before sending it again.",
            notice?.message,
        )
        assertEquals(DeliveryFailureNotices.DELIVERY_UNCONFIRMED_KIND, TurnFailureNotices.kindForMessage(notice?.message))
    }

    @Test
    fun aRefusedMessageNamesTheHostErrorAndAsksToCopyIt() {
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = InputAcceptance.NotEnqueued("Runtime is no longer active").failureReason,
            deliveredAssistantContent = false,
        )
        assertEquals(DeliveryFailureNotices.ENQUEUE_FAILED_KIND, notice?.kind)
        assertEquals("Failed to enqueue: Runtime is no longer active. Copy your message and try again.", notice?.message)
        assertEquals(DeliveryFailureNotices.ENQUEUE_FAILED_KIND, TurnFailureNotices.kindForMessage(notice?.message))
    }

    @Test
    fun aRefusalThatNamesAKnownFamilyKeepsThatFamilysCopy() {
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = InputAcceptance.NotEnqueued("Iroh App Server turn engine is already busy.").failureReason,
            deliveredAssistantContent = false,
        )
        assertEquals(TurnFailureNotices.OTHER_DEVICE_BUSY_KIND, notice?.kind)
    }

    @Test
    fun enqueueCopyCarriedOnTheWirePassesThroughUnchanged() {
        val copy = DeliveryFailureNotices.enqueueFailedMessage("Queue is full")
        val notice = TurnFailureNotices.forFailedTerminal(
            reason = copy,
            deliveredAssistantContent = false,
            kindHint = DeliveryFailureNotices.ENQUEUE_FAILED_KIND,
        )
        assertEquals(copy, notice?.message)
    }

    @Test
    fun enqueueCopyBoundsTheErrorAndNeverLeavesItBlank() {
        val long = DeliveryFailureNotices.enqueueFailedMessage("x".repeat(1_000))
        assertTrue(long.length < 300, "got ${long.length} chars")
        assertTrue(long.endsWith(". Copy your message and try again."))
        assertEquals(
            "Failed to enqueue: unknown error. Copy your message and try again.",
            DeliveryFailureNotices.enqueueFailedMessage("  "),
        )
        assertEquals(
            "Failed to enqueue: Queue is full. Copy your message and try again.",
            DeliveryFailureNotices.enqueueFailedMessage("Queue is full."),
        )
    }

    @Test
    fun deliveryGateKindsAreKnownToTheWire() {
        assertTrue(TurnFailureNotices.isKnownKind(DeliveryFailureNotices.DELIVERY_UNCONFIRMED_KIND))
        assertTrue(TurnFailureNotices.isKnownKind(DeliveryFailureNotices.ENQUEUE_FAILED_KIND))
    }

    @Test
    fun stopReasonFromStreamDeltaBodyReadsNestedAndBareForms() {
        assertEquals(
            "end_turn",
            TurnFailureNotices.stopReasonFromStreamDeltaBody(
                """{"type":"stream_delta","delta":{"message_type":"stop_reason","stop_reason":"end_turn"}}""",
            ),
        )
        assertEquals(
            "error",
            TurnFailureNotices.stopReasonFromStreamDeltaBody("""{"stop_reason":"error"}"""),
        )
        assertNull(TurnFailureNotices.stopReasonFromStreamDeltaBody("{not-json"))
        assertNull(TurnFailureNotices.stopReasonFromStreamDeltaBody("""{"delta":{}}"""))
    }
}
