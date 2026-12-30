package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.attachment.AttachmentLimits
import ca.oculair.baken.data.chat.drafts.DraftKey
import ca.oculair.baken.data.model.MessageContentPart

/** The first entry belongs in the field; later entries are failed sends awaiting that field. */
typealias SessionDrafts = Map<DraftKey, List<ChatComposerState>>

fun ChatSessionState.switchDraft(target: String?, agent: String?): ChatSessionState {
    val destination = DraftKey(agent, target)
    val saved = if (composer.hasContent()) parked.prepend(draftKey, composer) else parked
    return copy(selectedConversationId = target, draftKey = destination, parked = saved).takeDraft()
}

fun ChatSessionState.handOverDraft(target: String): ChatSessionState =
    if (selectedConversationId == null) copy(selectedConversationId = target, draftKey = draftKey.copy(conversation = target)) else this

fun ChatSessionState.forgetDrafts(): ChatSessionState = copy(composer = ChatComposerState(), parked = emptyMap())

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
    val images = parked.values.flatten().flatMap { it.pendingImageAttachments } + composer.pendingImageAttachments
    return when {
        images.size >= MAX_IMAGES -> composer.copy(error = ChatComposerError.MaxAttachmentCountExceeded)
        images.sumOf { it.base64.length.toLong() } + image.base64.length > MAX_BYTES ->
            composer.copy(error = ChatComposerError.MaxTotalBase64BytesExceeded)
        else -> ChatComposerPolicy.attachImage(composer, image, limits)
    }
}
