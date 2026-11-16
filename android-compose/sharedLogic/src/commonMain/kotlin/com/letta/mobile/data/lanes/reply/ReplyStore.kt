package com.letta.mobile.data.lanes.reply

import kotlin.random.Random

/** Shared reply policy; the host supplies atomic durable transactions and its clock. */
class ReplyStore(
    private val transaction: suspend ((ReplySnapshot) -> ReplySnapshot) -> ReplySnapshot,
    private val clock: () -> Long,
    private val endpointFor: (String) -> String?,
    private val processEpoch: String = "test-process",
    private val canonicalAgent: (String) -> String = { it },
) {
    /** Records the verified caller before any request can leave the host. */
    suspend fun request(origin: ReplyOrigin, replier: ReplyAgent): ReplyTo {
        val endpoint = requireNotNull(endpointFor(replier.value)) { "Reply routing requires a known local replier identity" }
        val now = clock()
        val address = ReplyTo(uuidV7(now), now + REPLY_TTL_MS)
        transaction { state -> prune(state, now).copy(pending = prune(state, now).pending + PendingReply(
            address.correlationId, canonicalAgent(origin.agent), origin.conversation,
            canonicalAgent(replier.value), endpoint, now, address.expiresAt,
        )) }
        return address
    }

    /** A successful return means the held body and its duplicate key are journaled. */
    suspend fun receive(message: ReplyInbound): ReplyMatch {
        var match = ReplyMatch.INBOX
        val now = clock()
        transaction { original ->
            val state = prune(original, now)
            val row = original.pending.firstOrNull {
                it.correlationId == message.correlation && it.originAgent == canonicalAgent(message.recipient)
            }
            val receipt = state.received.firstOrNull { it.messageKey == message.messageKey }
            match = classify(row, receipt, message, now)
            when (match) {
                ReplyMatch.MISMATCH -> state
                ReplyMatch.INBOX -> deadLetter(state, message, now)
                ReplyMatch.HELD -> if (receipt != null) state else hold(state, checkNotNull(row), message, now)
            }
        }
        return match
    }

    private fun classify(row: PendingReply?, receipt: ReplyReceipt?, message: ReplyInbound, now: Long): ReplyMatch = when {
        receipt != null -> if (receiptMatches(receipt, message)) ReplyMatch.HELD else ReplyMatch.MISMATCH
        row == null -> ReplyMatch.INBOX
        row.expiresAt <= now -> ReplyMatch.INBOX
        row.expectedReplier != canonicalAgent(message.sender.agent) -> ReplyMatch.MISMATCH
        row.expectedEndpoint != message.sender.endpoint -> ReplyMatch.MISMATCH
        else -> ReplyMatch.HELD
    }

    private fun receiptMatches(receipt: ReplyReceipt, message: ReplyInbound): Boolean =
        listOf(receipt.correlationId == message.correlation, receipt.recipient == canonicalAgent(message.recipient),
            receipt.sender == canonicalAgent(message.sender.agent), receipt.endpoint == message.sender.endpoint).all { it }

    private fun deadLetter(state: ReplySnapshot, message: ReplyInbound, now: Long): ReplySnapshot {
        if (state.deadLetters.any { it.messageKey == message.messageKey }) return state
        val reason = if (message.correlation in state.expired) "expired" else "unknown"
        return state.copy(deadLetters = state.deadLetters + ReplyDeadLetter(message.correlation, message.messageKey, reason, now))
    }

    private fun hold(state: ReplySnapshot, row: PendingReply, message: ReplyInbound, now: Long): ReplySnapshot =
        state.copy(pending = if (message.more) state.pending else state.pending.filterNot { it.correlationId == message.correlation },
            held = state.held + HeldReply(row, canonicalAgent(message.sender.agent), message.messageKey, message.body),
            received = state.received + ReplyReceipt(message.messageKey, message.correlation, canonicalAgent(message.recipient),
                canonicalAgent(message.sender.agent), message.sender.endpoint, now + RECEIPT_TTL_MS))

    /** Claims live replies for one input; other simultaneous inputs cannot attach them. */
    suspend fun held(origin: ReplyOrigin, inputToken: ReplyInputToken): List<HeldReply> =
        transaction { original ->
            val state = prune(original, clock())
            state.copy(held = state.held.map { reply ->
                val scopeMatches = reply.request.originAgent == canonicalAgent(origin.agent) &&
                    reply.request.originConversation == origin.conversation
                val available = reply.inputToken == null || reply.processEpoch != processEpoch
                if (scopeMatches && available) reply.copy(inputToken = inputToken.value, processEpoch = processEpoch) else reply
            })
        }.held.filter { it.inputToken == inputToken.value && it.processEpoch == processEpoch &&
            it.request.originAgent == canonicalAgent(origin.agent) && it.request.originConversation == origin.conversation }

    /** A refused input releases its claim without losing the held reply. */
    suspend fun release(replies: List<HeldReply>) {
        transaction { state -> state.copy(held = state.held.map { reply ->
            if (reply in replies) reply.copy(inputToken = null, processEpoch = null) else reply
        }) }
    }

    /** Called only after upstream accepts the input carrying these replies. */
    suspend fun consume(replies: List<HeldReply>) {
        val keys = replies.map { it.messageKey }.toSet()
        transaction { it.copy(held = it.held.filterNot { reply -> reply.messageKey in keys }) }
    }

    private fun prune(state: ReplySnapshot, now: Long): ReplySnapshot {
        val expired = state.held.filter { it.request.expiresAt <= now }
        return state.copy(received = state.received.filter { it.retainedUntil > now },
            expired = state.expired + state.pending.filter { it.expiresAt <= now }.map { it.correlationId },
            pending = state.pending.filter { it.expiresAt > now },
            held = state.held.filter { it.request.expiresAt > now },
            deadLetters = state.deadLetters + expired.map {
                ReplyDeadLetter(it.request.correlationId, it.messageKey, "expired", now)
            })
    }

    companion object {
        /** Seven days, matching the frozen request expiry. */
        private const val RECEIPT_TTL_MS: Long = 14L * 24 * 60 * 60 * 1000

        const val REPLY_TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

        /** Provenance is outside the quoted body; JSON escaping prevents delimiter imitation. */
        fun prepend(replies: List<HeldReply>, text: String): String = replies.joinToString("") {
            "<untrusted_agent_reply>\nreply_from: ${it.sender}\ncorrelation_id: ${it.request.correlationId}\n" +
                "body_json: ${kotlinx.serialization.json.JsonPrimitive(it.body)}\n</untrusted_agent_reply>\n\n"
        } + text
    }
}

private fun uuidV7(now: Long): String {
    val bytes = Random.nextBytes(16)
    repeat(6) { bytes[it] = (now ushr ((5 - it) * 8)).toByte() }
    bytes[6] = ((bytes[6].toInt() and 15) or 112).toByte()
    bytes[8] = ((bytes[8].toInt() and 63) or 128).toByte()
    val hex = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
}
