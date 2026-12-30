package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.attachment.AttachmentLimits
import ca.oculair.baken.data.chat.drafts.DraftKey
import ca.oculair.baken.data.model.MessageContentPart

/** The first entry belongs in the field; later entries are failed sends awaiting that field. */
typealias SessionDrafts = Map<DraftKey, List<ChatComposerState>>

fun ChatSessionState.switchDraft(target: String?, agent: String?): ChatSessionState {
    val destination = DraftKey(agent, target)
    val saved = if (composer.hasContent()) parked.prepend(draftKey, composer) else parked
    return copy(selectedConversationId = target, draftKey = destination, parked = saved, isSending = destination in inFlight).takeDraft()
}

/** Stage a new chat's text under its actual owner without selecting or opening it. */
fun ChatSessionState.handOverDraft(target: String): ChatSessionState {
    val created = conversations.firstOrNull { it.id == target } ?: return this
    if (selectedConversationId != null || !composer.hasContent()) return this
    return copy(composer = ChatComposerState(), parked = parked.prepend(DraftKey(created.agentId, target), composer))
}

internal fun ChatSessionState.reserve(draft: ChatComposerState): ChatSessionState =
    copy(inFlight = inFlight.prepend(draftKey, draft))

/** Release one attempt, leaving all other conversations' send gates alone. */
fun ChatSessionState.releaseSend(origin: DraftKey, draft: ChatComposerState): ChatSessionState {
    val pending = inFlight[origin] ?: return this
    val rest = pending - draft
    val remaining = if (rest.isEmpty()) inFlight - origin else inFlight + (origin to rest)
    return copy(inFlight = remaining, isSending = draftKey in remaining)
}

internal fun ChatSessionState.releaseCurrent(): ChatSessionState =
    inFlight[draftKey]?.firstOrNull()?.let { releaseSend(draftKey, it) } ?: this

fun ChatSessionState.forgetDrafts(): ChatSessionState =
    copy(composer = ChatComposerState(), parked = emptyMap(), inFlight = emptyMap(), isSending = false)

fun ChatSessionState.recoverDraft(origin: DraftKey, failed: ChatComposerState): ChatSessionState {
    if (origin == draftKey && !composer.hasContent()) return copy(composer = failed)
    return copy(parked = parked + (origin to (parked[origin].orEmpty() + failed)))
}

internal fun ChatSessionState.takeDraft(): ChatSessionState {
    val queue = parked[draftKey].orEmpty()
    val remaining = if (queue.size <= 1) parked - draftKey else parked + (draftKey to queue.drop(1))
    return copy(composer = queue.firstOrNull() ?: ChatComposerState(), parked = remaining)
}

private fun SessionDrafts.prepend(key: DraftKey, draft: ChatComposerState): SessionDrafts =
    this + (key to (listOf(draft) + this[key].orEmpty()))

private fun ChatComposerState.hasContent() = text.isNotEmpty() || pendingImageAttachments.isNotEmpty()

private const val MAX_IMAGES = 32
private const val MAX_BYTES = 64L * 1024 * 1024

internal fun ChatSessionState.attachWithinBudget(image: MessageContentPart.Image, limits: AttachmentLimits): ChatComposerState {
    val images = (parked.values + inFlight.values).flatten().flatMap { it.pendingImageAttachments } + composer.pendingImageAttachments
    return when {
        images.size >= MAX_IMAGES -> composer.copy(error = ChatComposerError.MaxAttachmentCountExceeded)
        images.sumOf { it.base64.length.toLong() } + image.base64.length > MAX_BYTES ->
            composer.copy(error = ChatComposerError.MaxTotalBase64BytesExceeded)
        else -> ChatComposerPolicy.attachImage(composer, image, limits)
    }
}
