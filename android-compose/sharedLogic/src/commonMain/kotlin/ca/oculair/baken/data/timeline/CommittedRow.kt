package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.model.MessageId

/**
 * A row this page committed, and whether the page is what put it there. Position may pair only
 * against rows the page appended: a reconcile page is a window of recent history, not a turn,
 * so a row that was already resident would shift the count and pair the wrong two together.
 */
internal data class CommittedRow(
    val event: TimelineEvent.Confirmed,
    val identity: TimelineMessageId,
    val isNew: Boolean,
    val orderDate: String,
    val orderOtid: String,
)

internal fun TimelineLivePublication.adoptionsFrom(
    committed: List<CommittedRow>,
): Map<String, TimelineMessageId> {
    val unclaimed = committed.filterTo(mutableListOf()) { it.event.adoptionKey() != null }
    if (unclaimed.isEmpty()) return emptyMap()
    val adopted = linkedMapOf<String, TimelineMessageId>()
    val unpaired = mutableListOf<TimelineEvent.Confirmed>()
    for (event in block.events) {
        // The ledger may name the row exactly as the stream did (0.32.17 message.list returns
        // the streamed ui-msg ids). That row is this event; it must never be offered to the
        // positional fallback as someone else's.
        when (val claim = event.claimAdoption(unclaimed, aliases)) {
            is Adoption.Alias -> adopted[claim.streamedId.value] = claim.identity
            Adoption.AlreadyNamed -> Unit
            null -> if (event.messageType == TimelineMessageType.ASSISTANT) unpaired += event
        }
    }
    return adopted + positionalAdoptions(unpaired, unclaimed, adopted)
}

/**
 * The last honest join: what is left, in the order it happened.
 *
 * Both sides describe the same turn in the same order — the k-th streamed reply is the k-th
 * reply that turn committed — so when the two share no id and their text does not match,
 * position still pairs them. That is the case content cannot survive: a dropped tail delta
 * leaves the streamed row short of the stored one, the texts stop matching, and both render.
 * Measured on device 2026-09-11 at 368 characters against a stored 369.
 *
 * Deliberately narrow. Assistant rows only, rows this page appended only, inside one settling
 * turn, and only after every id and text match has been taken. Pairing stops at the shorter of
 * the two lists, so an unequal count leaves the remainder unadopted instead of guessing.
 */
private fun positionalAdoptions(
    unpaired: List<TimelineEvent.Confirmed>,
    unclaimed: List<CommittedRow>,
    alreadyAdopted: Map<String, TimelineMessageId>,
): Map<String, TimelineMessageId> {
    if (unpaired.isEmpty()) return emptyMap()
    val taken = alreadyAdopted.values.toSet()
    val candidates = unclaimed.filter {
        it.isNew && it.event.messageType == TimelineMessageType.ASSISTANT && it.identity !in taken
    }
    if (candidates.isEmpty()) return emptyMap()
    // A page can append an EARLIER turn's rows too (its own repair never ran), so this turn's
    // replies are the newest candidates: align the two lists at their newest ends.
    val count = minOf(unpaired.size, candidates.size)
    return unpaired.takeLast(count).zip(candidates.takeLast(count))
        .filter { (event, row) -> row.identity.value != event.serverId }
        .associate { (event, row) -> event.serverId to row.identity }
}

/**
 * What names the same message on both sides of the boundary. A tool call and its return are
 * named by the call, which the stream and the ledger agree on exactly. Assistant replies and
 * reasoning frames have no shared id: the stream and server each derive their otid from their
 * own name, so exact turn-local content is the remaining adoption evidence.
 */
private fun TimelineEvent.Confirmed.adoptionKey(): String? = when (messageType) {
    TimelineMessageType.TOOL_CALL -> toolCalls.firstNotNullOfOrNull { it.effectiveId.takeIf(String::isNotBlank) }
    TimelineMessageType.TOOL_RETURN -> toolReturnContentByCallId.keys.firstOrNull { it.isNotBlank() }
    TimelineMessageType.ASSISTANT, TimelineMessageType.REASONING -> content.takeIf { it.isNotBlank() }
    else -> null
}

/**
 * The types must agree, or a tool call could claim the assistant row it belongs to.
 *
 * A content match is consumed, because two replies that happen to read the same are still two
 * replies and must not collapse onto one row. An id match is not: one call can reach the
 * overlay under several names - a stream emits a synthetic return before the real one - and
 * every one of them is the same message as the single committed row, so all of them adopt it.
 */
/** Paired under a new name, paired under the name it already has, or not paired at all. */
private sealed interface Adoption {
    data class Alias(val streamedId: MessageId, val identity: TimelineMessageId) : Adoption
    data object AlreadyNamed : Adoption
}

private fun TimelineEvent.Confirmed.claimAdoption(
    unclaimed: MutableList<CommittedRow>,
    aliases: Map<String, TimelineMessageId>,
): Adoption? {
    if (serverId in aliases) return Adoption.AlreadyNamed
    // The ledger may name the row exactly as the stream did (0.32.17 message.list returns the
    // streamed ui-msg ids). That row is this event; it must never be offered to the positional
    // fallback as someone else's.
    if (unclaimed.removeFirstMatching { it.identity.value == serverId && it.event.messageType == messageType }) {
        return Adoption.AlreadyNamed
    }
    val match = contentMatch(unclaimed) ?: return null
    return if (match.identity.value == serverId) Adoption.AlreadyNamed
    else Adoption.Alias(MessageId(serverId), match.identity)
}

/** The committed row with this event's type and adoption key, consumed when it is a reply. */
private fun TimelineEvent.Confirmed.contentMatch(unclaimed: MutableList<CommittedRow>): CommittedRow? {
    val key = adoptionKey() ?: return null
    val match = unclaimed.firstOrNull {
        it.event.messageType == messageType && it.event.adoptionKey() == key
    } ?: return null
    if (messageType == TimelineMessageType.ASSISTANT || messageType == TimelineMessageType.REASONING) {
        unclaimed.remove(match)
    }
    return match
}
