package com.letta.mobile.data.controller.node.iroh.feed

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Durable evidence reducer for the host-side agent-exchange-v1 projection. */
internal class AgentExchangeLedger(
    private val file: Path? = null,
    private val json: Json = Json { encodeDefaults = false; ignoreUnknownKeys = true },
) {
    private val lock = Any()
    private val observations = LinkedHashMap<String, AgentExchangeObservation>()

    init {
        load()
    }

    fun observe(observation: AgentExchangeObservation): AgentExchangeSnapshot? = synchronized(lock) {
        if (observations.containsKey(observation.id)) return null
        val before = snapshotFor(observation.exchangeId)
        if (!accepts(before, observation)) return null
        observations[observation.id] = observation
        val after = snapshotFor(observation.exchangeId)
        if (after == before) {
            observations.remove(observation.id)
            return null
        }
        runCatching(::persist).onFailure { error ->
            observations.remove(observation.id)
            throw error
        }
        after
    }

    private fun accepts(previous: AgentExchangeSnapshot?, input: AgentExchangeObservation): Boolean {
        val round = previous?.rounds?.find { it.roundId == input.roundId }
        val event = input.event ?: return false
        return when (input) {
            is AgentExchangeObservation.Submit -> previous == null && input.destination.authorized
            is AgentExchangeObservation.FollowUp -> previous?.destination == input.destination && round == null
            is AgentExchangeObservation.Reply -> previous != null && round.acceptsNext(event) &&
                event.state == "replied" && input.sender.agentId == previous.recipient.agentId &&
                input.sender.conversationId == previous.destination.conversationId
            is AgentExchangeObservation.Transition -> round.acceptsNext(event) && event.state != "replied"
        }
    }

    private fun AgentExchangeRound?.acceptsNext(event: AgentExchangeEvent): Boolean =
        this != null && state != "failed" && reply == null && event.sequence > events.last().sequence

    fun snapshots(): List<AgentExchangeSnapshot> = synchronized(lock) {
        observations.values.map { it.exchangeId }.distinct().mapNotNull(::snapshotFor)
    }

    fun openRound(clientMessageId: String, destination: AgentExchangeAddress): OpenAgentExchangeRound? = synchronized(lock) {
        observations.values.asSequence()
            .filter { it.clientMessageId == clientMessageId }
            .mapNotNull { input ->
                val snapshot = snapshotFor(input.exchangeId) ?: return@mapNotNull null
                val round = snapshot.rounds.find { it.roundId == input.roundId } ?: return@mapNotNull null
                if (round.reply != null || round.state == "failed") return@mapNotNull null
                if (
                    snapshot.recipient.agentId != destination.agentId ||
                    snapshot.destination.conversationId != destination.conversationId
                ) return@mapNotNull null
                OpenAgentExchangeRound(snapshot.exchangeId, round.roundId, round.events.last().sequence + 1)
            }
            .singleOrNull()
    }

    private fun snapshotFor(exchangeId: String): AgentExchangeSnapshot? {
        val exchangeObservations = observations.values.filter { it.exchangeId == exchangeId }
        val submit = exchangeObservations.filterIsInstance<AgentExchangeObservation.Submit>().firstOrNull() ?: return null
        val rounds = ArrayList<AgentExchangeRound>()
        val roundIds = exchangeObservations.map { it.roundId }.distinct()
        for (roundId in roundIds) {
            val created = exchangeObservations.firstOrNull { it.roundId == roundId && it.message != null } ?: continue
            val events = exchangeObservations
                .filter { it.roundId == roundId }
                .mapNotNull { observation -> observation.event?.let { observation.id to it } }
                .distinctBy { it.first }
                .map { it.second }
                .sortedBy { it.sequence }
            val validReply = exchangeObservations.filterIsInstance<AgentExchangeObservation.Reply>().firstOrNull { reply ->
                reply.roundId == roundId &&
                    reply.sender.agentId == submit.recipient.agentId &&
                    reply.sender.conversationId == submit.destination.conversationId
            }
            val completedReply = validReply
            rounds += AgentExchangeRound(
                roundId = roundId,
                outgoing = AgentExchangeOutgoing(checkNotNull(created.message)),
                state = completedReply?.event?.state ?: events.lastOrNull()?.state ?: "sent",
                events = events,
                reply = completedReply?.let { AgentExchangeReply(it.messageValue, it.sender) },
            )
        }
        if (rounds.isEmpty()) return null
        return AgentExchangeSnapshot(
            exchangeId = exchangeId,
            origin = submit.origin,
            recipient = submit.recipient,
            destination = submit.destination,
            state = rounds.last().state,
            rounds = rounds,
        )
    }

    private fun load() {
        val source = file?.takeIf(Files::isRegularFile) ?: return
        Files.newBufferedReader(source, StandardCharsets.UTF_8).useLines { lines ->
            lines.filter(String::isNotBlank).forEach { line ->
                val input = json.decodeFromString<AgentExchangeObservation>(line)
                if (accepts(snapshotFor(input.exchangeId), input)) observations.putIfAbsent(input.id, input)
            }
        }
    }

    private fun persist() {
        val target = file ?: return
        Files.createDirectories(target.toAbsolutePath().parent)
        val temp = Files.createTempFile(target.toAbsolutePath().parent, "exchange-", ".tmp")
        try {
            Files.writeString(temp, observations.values.joinToString("\n", postfix = "\n") { json.encodeToString(it) })
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

@Serializable
internal sealed class AgentExchangeObservation {
    abstract val id: String
    @SerialName("exchange_id") abstract val exchangeId: String
    @SerialName("round_id") abstract val roundId: String
    abstract val event: AgentExchangeEvent?
    abstract val message: String?
    @SerialName("client_message_id") abstract val clientMessageId: String?

    @Serializable
    @SerialName("submit")
    data class Submit(
        override val id: String,
        @SerialName("exchange_id") override val exchangeId: String,
        @SerialName("round_id") override val roundId: String,
        val origin: AgentExchangeOrigin,
        val recipient: AgentExchangeAddress,
        val destination: AgentExchangeDestination,
        override val message: String,
        override val event: AgentExchangeEvent,
        @SerialName("client_message_id") override val clientMessageId: String? = null,
    ) : AgentExchangeObservation()

    @Serializable
    @SerialName("follow_up")
    data class FollowUp(
        override val id: String,
        @SerialName("exchange_id") override val exchangeId: String,
        @SerialName("round_id") override val roundId: String,
        val destination: AgentExchangeDestination,
        override val message: String,
        override val event: AgentExchangeEvent,
        @SerialName("client_message_id") override val clientMessageId: String? = null,
    ) : AgentExchangeObservation()

    @Serializable
    @SerialName("transition")
    data class Transition(
        override val id: String,
        @SerialName("exchange_id") override val exchangeId: String,
        @SerialName("round_id") override val roundId: String,
        override val event: AgentExchangeEvent,
    ) : AgentExchangeObservation() {
        override val message: String? = null
        override val clientMessageId: String? = null
    }

    @Serializable
    @SerialName("reply")
    data class Reply(
        override val id: String,
        @SerialName("exchange_id") override val exchangeId: String,
        @SerialName("round_id") override val roundId: String,
        val sender: AgentExchangeAddress,
        @SerialName("message") val messageValue: String,
        override val event: AgentExchangeEvent,
        @SerialName("client_message_id") override val clientMessageId: String? = null,
    ) : AgentExchangeObservation() {
        override val message: String? get() = null
    }
}

@Serializable
internal data class AgentExchangeAddress(
    @SerialName("agent_id") val agentId: String,
    @SerialName("conversation_id") val conversationId: String? = null,
)

@Serializable
internal data class AgentExchangeOrigin(
    @SerialName("chat_task_id") val chatTaskId: String,
    val sender: AgentExchangeAddress,
)

@Serializable
internal data class AgentExchangeDestination(
    @SerialName("conversation_id") val conversationId: String,
    val authorized: Boolean,
)

@Serializable
internal data class AgentExchangeEvent(
    val sequence: Int,
    val state: String,
    val at: String? = null,
    val evidence: String,
)

@Serializable
internal data class AgentExchangeOutgoing(val message: String)

@Serializable
internal data class AgentExchangeReply(val message: String, val sender: AgentExchangeAddress)

@Serializable
internal data class AgentExchangeRound(
    @SerialName("round_id") val roundId: String,
    val outgoing: AgentExchangeOutgoing,
    val state: String,
    val events: List<AgentExchangeEvent>,
    val reply: AgentExchangeReply? = null,
)

@Serializable
internal data class AgentExchangeSnapshot(
    val version: Int = 1,
    @SerialName("exchange_id") val exchangeId: String,
    val origin: AgentExchangeOrigin,
    val recipient: AgentExchangeAddress,
    val destination: AgentExchangeDestination,
    val state: String,
    val rounds: List<AgentExchangeRound>,
)
internal data class OpenAgentExchangeRound(val exchangeId: String, val roundId: String, val nextSequence: Int)
