package com.letta.mobile.cli.commands.movecheck

import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class MoveReceipt(
    val id: String,
    val constellation: String,
    val eligible: Set<String>,
    val parity: String,
)

/** One endpoint lifetime. A restart invalidates a measurement even when its total has already caught up. */
internal class MoveCounter(val node: String, private val generation: String, private val sent: ULong) {
    fun difference(end: MoveCounter): JsonObject {
        check(node == end.node && generation == end.generation)
        check(end.sent > sent)
        return buildJsonObject {
            put("node_id", node)
            put("start", sent.toString())
            put("end", end.sent.toString())
            put("delta", (end.sent - sent).toString())
        }
    }
}

internal data class Scratch(val agent: String, val conversation: String, val name: String)

internal data class Replica(
    val hashes: List<String>,
    val epochs: List<Long>,
    val checkpoint: String?,
    val installed: String?,
    val slowAnswer: Boolean,
    val memory: String?,
)

internal data class Ownership(val holder: String, val epoch: Long)

internal interface MoveHost {
    suspend fun receipt(): MoveReceipt
    suspend fun counter(): MoveCounter
    suspend fun createAgent(): Scratch
    suspend fun createConversation(scratch: Scratch): String
    suspend fun adopt(scratch: Scratch): Ownership
    suspend fun owner(scratch: Scratch): Ownership?
    suspend fun transfer(scratch: Scratch, target: String): Ownership
    suspend fun turn(scratch: Scratch, text: String)
    suspend fun refusal(scratch: Scratch): String
    suspend fun remember(scratch: Scratch, value: String)
    suspend fun snapshot(scratch: Scratch): Replica
    suspend fun prompts(): List<String>
    suspend fun delete(scratch: Scratch)
}

internal class QuiesceTimeout : Exception()

/** All claims are derived from independent observations on the two hosts. */
internal class MoveCheckDriver(
    private val a: MoveHost,
    private val b: MoveHost,
    private val report: MoveReport,
    private val pairedTurn: (suspend (Scratch, String) -> Unit)? = null,
) {
    private val fact = token()
    private val memory = token()
    private lateinit var source: MoveReceipt
    private lateinit var target: MoveReceipt
    private lateinit var startA: MoveCounter
    private lateinit var startB: MoveCounter
    private lateinit var scratch: Scratch
    private var holder = a
    private var epoch = -1L
    private var deleted = false
    private var transferAttempted = false

    suspend fun run(): Boolean = try {
        steps().all { (name, action) -> report.step(name, action) }
    } finally {
        if (::scratch.isInitialized && !deleted && !report.cleanupAttempted) {
            withContext(NonCancellable) {
                report.cleanup {
                    if (transferAttempted) recoverHolder()
                    deleteScratch()
                }
            }
        }
    }

    private fun steps(): List<Pair<String, suspend () -> JsonObject>> = listOf(
        "members" to ::members,
        "parity" to ::parity,
        "adopt" to ::adopt,
        "turns_a" to ::turns,
        "replica" to ::replica,
        "move_ab" to ::moveOut,
        "store_b" to ::store,
        "turn_b" to ::turnB,
        "fenced_a" to ::fenceA,
        "epochs" to ::epochs,
        "busy_move" to ::busy,
        "move_ba" to ::moveBack,
        "cleanup" to ::cleanup,
    )

    private suspend fun members(): JsonObject {
        source = a.receipt()
        target = b.receipt()
        val ids = setOf(source.id, target.id)
        check(ids.size == 2 && source.constellation == target.constellation)
        check(source.eligible.containsAll(ids) && target.eligible.containsAll(ids))
        startA = a.counter()
        startB = b.counter()
        check(startA.node == source.id && startB.node == target.id)
        return buildJsonObject {
            put("a", source.id)
            put("b", target.id)
            put("constellation", source.constellation)
        }
    }

    private suspend fun parity(): JsonObject {
        check(source.parity == target.parity && "unknown" !in source.parity && source.constellation.isNotBlank())
        check(PARITY.matches(source.parity))
        return buildJsonObject { put("parity", source.parity) }
    }

    private suspend fun adopt(): JsonObject {
        // Register the verified agent for bounded cleanup before the next dial can be cancelled.
        scratch = a.createAgent()
        scratch = scratch.copy(conversation = a.createConversation(scratch))
        return opened(a, source.id, a.adopt(scratch))
    }

    private suspend fun turns(): JsonObject {
        val before = a.prompts().size
        val message = "Remember the fact $fact"
        if (pairedTurn == null) a.turn(scratch, message) else pairedTurn.invoke(scratch, message)
        a.remember(scratch, memory)
        check(a.snapshot(scratch).memory == memory)
        check(a.prompts().drop(before).size >= 2)
        return buildJsonObject {
            put("turns", 2)
            if (pairedTurn != null) {
                put("scoped_peer_turn", true)
                put("revoked_redial_denied", true)
            }
        }
    }

    private suspend fun replica(): JsonObject {
        awaitEvidence { b.owner(scratch) == Ownership(source.id, epoch) }
        return matchingLogs()
    }

    private suspend fun moveOut(): JsonObject {
        transferAttempted = true
        return opened(b, target.id, a.transfer(scratch, target.id))
    }

    /** A transfer can commit even when the reply never reaches the driver. Never guess which store to clean. */
    private suspend fun recoverHolder() {
        awaitEvidence {
            val placement = a.owner(scratch) ?: return@awaitEvidence false
            if (placement.epoch < epoch || b.owner(scratch) != placement) return@awaitEvidence false
            holder = when (placement.holder) {
                source.id -> a
                target.id -> b
                else -> error("Unexpected scratch holder")
            }
            true
        }
    }

    private fun opened(node: MoveHost, expected: String, result: Ownership): JsonObject {
        check(result.holder == expected && result.epoch > epoch)
        holder = node
        epoch = result.epoch
        return buildJsonObject {
            put("holder", expected)
            put("epoch", epoch)
        }
    }

    // The move receipt proves a signed open. The target still has to finish installing
    // and attach its runtime. Never retry the transfer or accept another active epoch.
    private suspend fun awaitWriter(node: MoveHost, expected: String) {
        val writer = Ownership(expected, epoch)
        awaitEvidence {
            val active = node.owner(scratch) ?: return@awaitEvidence false
            check(active == writer)
            true
        }
    }

    private suspend fun store(): JsonObject {
        awaitWriter(b, target.id)
        return installed(a, b)
    }

    private suspend fun installed(from: MoveHost, to: MoveHost): JsonObject {
        val manifest = checkNotNull(from.snapshot(scratch).checkpoint)
        val replica = to.snapshot(scratch)
        check(replica.memory == memory)
        val installed = checkNotNull(replica.installed)
        check(manifest.isNotBlank() && installed == manifest)
        return buildJsonObject {
            put("checkpoint", manifest)
            put("installed", installed)
        }
    }

    private suspend fun turnB(): JsonObject = continued(b)

    private suspend fun continued(node: MoveHost): JsonObject {
        val before = node.prompts().size
        node.turn(scratch, "What did you learn previously?")
        val requests = node.prompts().drop(before)
        check(requests.any { fact in it && memory in it })
        return buildJsonObject { put("new_requests", requests.size) }
    }

    private suspend fun fenceA(): JsonObject = fenced(a, target.id)

    private suspend fun fenced(node: MoveHost, expected: String): JsonObject {
        val before = node.prompts().size
        check(node.refusal(scratch) == "not_holder: agent lives on $expected")
        check(node.prompts().size == before)
        return buildJsonObject { put("refused_by_previous_holder", true) }
    }

    private suspend fun epochs(): JsonObject = matchingLogs()

    private suspend fun matchingLogs(): JsonObject {
        var evidence = JsonObject(emptyMap())
        awaitEvidence {
            val left = a.snapshot(scratch)
            val right = b.snapshot(scratch)
            val equal = left.hashes.isNotEmpty() && left.hashes == right.hashes && left.epochs == right.epochs
            if (equal) {
                check(left.epochs.distinct() == left.epochs && left.epochs.last() == epoch)
                evidence = buildJsonObject {
                    put("tip", left.hashes.last())
                    put("entries", left.hashes.size)
                    put("epoch", epoch)
                }
            }
            equal
        }
        return evidence
    }

    private suspend fun busy(): JsonObject = coroutineScope {
        val before = b.prompts().size
        val turn = async { b.turn(scratch, SLOW_REQUEST) }
        awaitEvidence { b.prompts().drop(before).any { SLOW_REQUEST in it } }
        check(!turn.isCompleted)
        val result = try {
            opened(a, source.id, b.transfer(scratch, source.id))
        } catch (_: QuiesceTimeout) {
            check(b.owner(scratch) == Ownership(target.id, epoch))
            buildJsonObject { put("abort", "quiesce_timeout") }
        }
        turn.await()
        if (holder === a) {
            awaitWriter(a, source.id)
            check(a.snapshot(scratch).slowAnswer)
        }
        result
    }

    private suspend fun moveBack(): JsonObject {
        if (holder === b) opened(a, source.id, b.transfer(scratch, source.id))
        awaitWriter(a, source.id)
        val files = installed(b, a)
        continued(a)
        fenced(b, source.id)
        val logs = matchingLogs()
        return JsonObject(files + logs)
    }

    private suspend fun deleteScratch() {
        holder.delete(scratch)
        deleted = true
    }

    private suspend fun cleanup(): JsonObject {
        deleteScratch()
        val sentA = startA.difference(a.counter())
        val sentB = startB.difference(b.counter())
        report.recordTraffic(sentA, sentB)
        return buildJsonObject { put("deleted", true) }
    }

    private suspend fun awaitEvidence(observe: suspend () -> Boolean) = withTimeout(30.seconds) {
        while (!observe()) delay(200.milliseconds)
    }

    private companion object {
        val PARITY = Regex("""letta-code@[^+]+\+lcp:[0-9a-f]{64}""")
        const val SLOW_REQUEST = "MOVE_CHECK_SLOW"
        fun token(): String = UUID.randomUUID().toString().takeLast(12)
    }
}
