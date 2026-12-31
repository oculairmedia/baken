package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.attachment.AttachmentLimits
import ca.oculair.baken.data.chat.drafts.DraftKey
import ca.oculair.baken.data.model.MessageContentPart

/** The first entry belongs in the field; later entries are failed sends awaiting that field. */
typealias SessionDrafts = Map<DraftKey, List<ChatComposerState>>

fun ChatSessionState.switchDraft(target: String?, agent: String?): ChatSessionState {
    val destination = DraftKey(agent, target)
    if (destination == draftKey) return copy(selectedConversationId = target)
    val saved = if (composer.hasContent()) parked.prepend(draftKey, composer) else parked
    return copy(selectedConversationId = target, draftKey = destination, parked = saved).takeDraft()
}

/** Stage a new chat's text under its actual owner without selecting or opening it. */
fun ChatSessionState.handOverDraft(target: String): ChatSessionState {
    val created = conversations.firstOrNull { it.id == target } ?: return this
    if (selectedConversationId != null || !composer.hasContent()) return this
    return copy(composer = ChatComposerState(), parked = parked.prepend(DraftKey(created.agentId, target), composer))
}

/** Absence from the reservation map means settled. */
enum class SendPhase { Reserved, HandedOver }

/**
 * Queued text is lost when the app quits. Queue ownership lasts only for this session.
 * One opaque attempt, never compared by payload. The in-flight map stores its handoff flag.
 *
 * All routes reserve when taking the composer. Only the owning attempt can hand over:
 * - Timeline port: local append before transport admission.
 * - Desktop canonical: queue admission or immediate local append.
 * - Desktop remote: local append notification from the loop.
 * - Web: the timeline port's append, not return from sending pictures.
 *
 * Refusal or cancellation before visibility returns the draft. Afterwards transport finish
 * (including failure) or cancellation releases the gate; the row owns retry. An unappended
 * queue drop returns its payload. Closing the owner forgets attempts and ignores late events.
 */
class SendId(
    /** Chat that owns this attempt. */
    val origin: DraftKey,
    /** Payload retained until settlement, including its image budget. */
    val draft: ChatComposerState,
) {
    /** Reserve exactly once at the point the composer hands off its contents. */
    fun reserve(state: ChatSessionState): ChatSessionState = state.copy(inFlight = state.inFlight + (this to SendPhase.Reserved))

    /** Once dispatch begins, cancellation alone cannot establish non-delivery. */
    fun handOver(state: ChatSessionState): ChatSessionState =
        if (this in state.inFlight) state.copy(inFlight = state.inFlight + (this to SendPhase.HandedOver)) else state

    /** Remove only this attempt. A late completion cannot release another attempt's gate. */
    fun settle(state: ChatSessionState, refusal: String? = null): ChatSessionState {
        val dispatched = state.inFlight[this] ?: return state
        val released = state.copy(inFlight = state.inFlight - this)
        val next = if (dispatched == SendPhase.Reserved || refusal != null) released.recoverDraft(origin, draft) else released
        if (origin != next.draftKey || next.isSending) return next
        return next.withOutcome(refusal ?: next.errorMessage)
    }

    private fun ChatSessionState.withOutcome(refusal: String?): ChatSessionState {
        if (connectionState != ChatConnectionState.Sending) return this
        return copy(
            connectionState = if (refusal == null) ChatConnectionState.Live else ChatConnectionState.SendFailed,
            statusMessage = if (refusal == null) "Live" else "Send failed",
            errorMessage = refusal,
        )
    }
}

internal fun ChatSessionState.releaseCurrent(): ChatSessionState {
    val id = inFlight.keys.singleOrNull { it.origin == draftKey } ?: return this
    return id.settle(id.handOver(this))
}

fun ChatSessionState.forgetDrafts(): ChatSessionState =
    copy(composer = ChatComposerState(), parked = emptyMap(), inFlight = emptyMap())

fun ChatSessionState.recoverDraft(origin: DraftKey, failed: ChatComposerState): ChatSessionState {
    if (origin == draftKey && !composer.hasContent()) return copy(composer = failed)
    return copy(parked = parked + (origin to (parked[origin].orEmpty() + failed)))
}

internal fun ChatSessionState.afterSend(draft: ChatComposerSendDraft): ChatSessionState =
    if (draft.nextState == ChatComposerState()) takeDraft() else copy(composer = draft.nextState)

internal fun ChatSessionState.takeDraft(): ChatSessionState {
    val queue = parked[draftKey].orEmpty()
    val remaining = if (queue.size <= 1) parked - draftKey else parked + (draftKey to queue.drop(1))
    return copy(composer = queue.firstOrNull() ?: ChatComposerState(), parked = remaining)
}

private fun SessionDrafts.prepend(key: DraftKey, draft: ChatComposerState): SessionDrafts =
    this + (key to (listOf(draft) + this[key].orEmpty()))

private fun ChatComposerState.hasContent() = text.isNotEmpty() || pendingImageAttachments.isNotEmpty() || appContext.isNotEmpty()

private const val MAX_IMAGES = 32
private const val MAX_BYTES = 64L * 1024 * 1024

internal fun ChatSessionState.attachWithinBudget(image: MessageContentPart.Image, limits: AttachmentLimits): ChatComposerState {
    val all = parked.values.flatten() + inFlight.keys.map { it.draft } + composer
    val images = all.flatMap { it.pendingImageAttachments }
    return when {
        images.size >= MAX_IMAGES -> composer.copy(error = ChatComposerError.MaxAttachmentCountExceeded)
        images.sumOf { it.base64.length.toLong() } + image.base64.length > MAX_BYTES ->
            composer.copy(error = ChatComposerError.MaxTotalBase64BytesExceeded)
        else -> ChatComposerPolicy.attachImage(composer, image, limits)
    }
}
