package com.letta.mobile.data.mailbox

/** Identifies a durable mailbox record without exposing message contents to dispatch. */
data class MailboxMessageKey(
    val recipientAgentId: String,
    val senderAgentId: String,
    val msgId: String,
)

/**
 * Host boundary for recipient authorization and non-interrupting activation.
 *
 * The host performs recipient binding lookup, authorization, idleness, and its durable
 * notification claim in one operation. Callers never choose or infer a conversation.
 */
interface MailboxWakePort {
    suspend fun wakeAuthorizedExistingContext(message: MailboxMessageKey): MailboxWakeResult
}

/** Durable, atomic notification claim result; this is intentionally not a read or a claim. */
enum class MailboxWakeResult {
    WOKEN,
    ALREADY_NOTIFIED,
    BUSY,
    UNAUTHORIZED,
    NO_CONTEXT,
}

/**
 * Dispatches mailbox-arrival notifications only. Storing, reading, and claiming remain separate host
 * operations. Busy contexts remain pending until the host invokes [onSafeBoundary].
 */
class MailboxDispatchPolicy(
    private val wakePort: MailboxWakePort,
) {
    suspend fun onStored(message: MailboxMessageKey): MailboxDispatchOutcome = dispatch(message)

    suspend fun onSafeBoundary(message: MailboxMessageKey): MailboxDispatchOutcome = dispatch(message)

    private suspend fun dispatch(message: MailboxMessageKey): MailboxDispatchOutcome = when (
        wakePort.wakeAuthorizedExistingContext(message)
    ) {
        MailboxWakeResult.WOKEN -> MailboxDispatchOutcome.WOKEN
        MailboxWakeResult.ALREADY_NOTIFIED -> MailboxDispatchOutcome.COALESCED
        MailboxWakeResult.BUSY -> MailboxDispatchOutcome.PENDING_BUSY
        MailboxWakeResult.UNAUTHORIZED,
        MailboxWakeResult.NO_CONTEXT,
        -> MailboxDispatchOutcome.PENDING_NO_AUTHORIZED_CONTEXT
    }
}

sealed interface MailboxDispatchOutcome {
    data object WOKEN : MailboxDispatchOutcome
    data object COALESCED : MailboxDispatchOutcome
    data object PENDING_BUSY : MailboxDispatchOutcome
    data object PENDING_NO_AUTHORIZED_CONTEXT : MailboxDispatchOutcome
}
