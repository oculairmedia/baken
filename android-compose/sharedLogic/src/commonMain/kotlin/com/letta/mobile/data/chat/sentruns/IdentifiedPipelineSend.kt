package com.letta.mobile.data.chat.sentruns

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/** A probe can reserve this send's id without yet accepting it into either delivery path. */
internal interface SendIdentityBookkeeping {
    fun probeOtid(): String
    fun nextOtid(): String
    fun refuse(otid: String)
}

/**
 * A send pipeline's identified send: one text sent through the pipeline's own locked send, and the
 * otid it was enqueued under.
 *
 * The coordinator takes each new otid only once a send is about to be enqueued. Identified sends
 * carry isolated bookkeeping through suspension, while the coordinator serializes ordinary sends.
 * [target] is read in the caller's turn and [sendLocked] runs in [scope].
 *
 * Once started, a send is not withdrawn by its caller's cancellation: the enqueue runs to its end
 * and the caller still receives the otid it was enqueued under, so a message that went out always
 * has an identity its sender can follow or stop. Likewise when the pipeline's work after accepting
 * the send fails (a timeline write, say): the failure goes to [failedAfterAccept] and the caller
 * still receives the otid. A failure before the send was accepted reaches the caller, with no otid.
 */
internal class IdentifiedPipelineSend(
    private val scope: CoroutineScope,
    private val generateOtid: () -> String,
    private val failedAfterAccept: (Throwable) -> Unit,
    private val target: () -> String?,
    private val sendLocked: suspend (text: String, target: String?, identity: SendIdentityBookkeeping) -> Unit,
) {
    /** Ordinary sends also need an id isolated from other suspended steering probes. */
    fun ordinarySend(): SendIdentityBookkeeping = SendAttempt(generateOtid)

    /** This send as an [IdentifiedChatSend] over the pipeline's sent-run [ledger]. */
    fun binding(ledger: SentRunLedger): IdentifiedChatSend =
        IdentifiedSendBinding(ledger.state) { text -> send(OutgoingText(text, target()), ledger) }

    private suspend fun send(outgoing: OutgoingText, ledger: SentRunLedger): SentMessageId? {
        // The child returns its outcome as a value: a failure must reach this caller, never cancel [scope].
        val enqueued = scope.async { runCatching { enqueue(outgoing, ledger) } }
        return withContext(NonCancellable) { enqueued.await() }.getOrThrow()
    }

    /**
     * The coordinator owns lifecycle serialization. Waiting for an active-turn acknowledgement
     * must leave that lock available to terminal handling.
     */
    private suspend fun enqueue(outgoing: OutgoingText, ledger: SentRunLedger): SentMessageId? {
        val attempt = SendAttempt(generateOtid)
        val failure = runCatching {
            sendLocked(outgoing.text, outgoing.conversation, attempt)
        }.exceptionOrNull()
        if (failure == null) return attempt.acceptedId()
        if (failure is CancellationException) throw failure
        return acceptedDespite(failure, ledger, attempt)
    }

    /**
     * The send threw [failure]: the otid taken, when [ledger] shows the pipeline had already
     * accepted that send (the failure goes to [failedAfterAccept]); otherwise [failure] is rethrown.
     */
    private fun acceptedDespite(
        failure: Throwable,
        ledger: SentRunLedger,
        attempt: SendAttempt,
    ): SentMessageId {
        val sent = attempt.acceptedId()?.takeIf(ledger::wasSent) ?: throw failure
        failedAfterAccept(failure)
        return sent
    }
}

private class SendAttempt(
    private val generateOtid: () -> String,
) : SendIdentityBookkeeping {
    private var taken: String? = null
    private var accepted = false

    override fun probeOtid(): String = taken ?: generateOtid().also { taken = it }

    override fun nextOtid(): String = probeOtid().also { accepted = true }

    override fun refuse(otid: String) {
        if (otid == taken) accepted = false
    }

    fun acceptedId(): SentMessageId? = taken?.takeIf { accepted }?.let(::SentMessageId)
}

/** A text to send and the conversation it goes to, as read in the caller's turn. */
private class OutgoingText(val text: String, val conversation: String?)
