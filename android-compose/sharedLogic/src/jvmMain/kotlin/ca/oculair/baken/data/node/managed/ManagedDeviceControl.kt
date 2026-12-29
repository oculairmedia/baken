package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.managed.turn.HolderTurnResult
import ca.oculair.baken.data.node.managed.turn.HolderTurns
import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.MemberStatus
import ca.oculair.baken.core.ffi.PeerPresence
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JoinDenied
import ca.oculair.baken.data.node.core.device.JournalPhase
import ca.oculair.baken.data.node.core.device.deviceRights
import ca.oculair.baken.data.node.core.device.snapshot

/** A single private pipe serializes calls. Unconfirmed fingerprints are volatile. */
internal class ManagedDeviceControl(
    private val host: GenerationHost,
    private val core: CoreNodeHandle,
    private val connection: suspend () -> List<String>,
    private val now: () -> Long = System::currentTimeMillis,
    private val profileControl: ManagedProfileControl? = null,
    holderTurns: HolderTurns? = null,
    jobs: ManagedTurnJobs? = null,
    private val devicePath: ((String) -> String)? = null,
) {
    private val turns = ManagedTurnControl(host, core, holderTurns, jobs)
    private var pending: DevicePins? = null

    suspend fun answer(line: String): String = turns.answer(line) ?: answerLocal(line)

    private suspend fun answerLocal(line: String): String = try {
        val words = line.trim().split(Regex("\\s+"))
        when (words.first()) {
            "remove" -> refused("removal is not available yet")
            "identity" -> if (words.size == 1) identity() else refused("usage: identity")
            "status" -> if (words.size == 1) status() else refused("usage: status")
            "offer", "confirm" -> enroll(words)
            "check", "move" -> placement(words)
            "adopt" -> adopt(words)
            "profiles" -> profiles(words)
            else -> refused("unknown command")
        }
    } catch (failure: JoinDenied) {
        refused(failure.outcome)
    } catch (failure: CoreException.Refused) {
        refused(failure.reason)
    } catch (_: CoreException) {
        refused("core operation failed")
    } catch (_: IllegalArgumentException) {
        refused("invalid argument")
    }

    private suspend fun enroll(words: List<String>): String {
        val pins = fingerprints(words) ?: return refused("expected two full lowercase fingerprints")
        val inventory = inspectManagedSlot(ManagedJoinHandle(core), host, host.file.parentFile)
        return when {
            inventory is ManagedSlotInventory.Refused -> refused(inventory.reason)
            inventory != ManagedSlotInventory.Empty || !host.canOffer() -> refused("slot occupied")
            words.first() == "offer" -> {
                pending = pins
                ok("Repeat both fingerprints with confirm")
            }
            pending != pins -> refused("fingerprints do not match an unconfirmed offer")
            else -> {
                host.offer(pins, true, deviceRights)
                pending = null
                ok("Device may join now")
            }
        }
    }

    private suspend fun identity() = ok((connection() + "# Supply your own profilesFile and gatewayFile").joinToString("\n"))

    private suspend fun status(): String {
        val journal = host.snapshot()
        val held = core.localPlacements().filter { journal.peer != null && it.holderNodeId == journal.peer.core }
        val seconds = if (journal.phase == JournalPhase.OFFERED && !host.canOffer()) {
            ((300_000 - (now() - journal.issued)).coerceAtLeast(0) + 999) / 1_000
        } else 0
        val next = when {
            pending != null -> "confirm"
            host.canOffer() -> "offer"
            journal.phase == JournalPhase.OFFERED -> "device join"
            else -> "device resume or status"
        }
        val summary = "phase=${journal.phase} secondsLeft=$seconds held=${held.size} (as known here) " +
            held.mapNotNull { it.agentId?.take(8) }.joinToString(",") + " next=$next"
        val paths = if (devicePath == null) managedPathLines(core.presenceViews().first()) else {
            journal.peer?.let { listOf("device=${it.core.take(8)} ${devicePath.invoke(it.shell)}") }.orEmpty()
        }
        return ok((listOf(summary) + paths).joinToString("\n"))
    }

    private fun profiles(words: List<String>): String {
        val agent = words.getOrNull(1)?.takeIf(agentId::matches)
        val restore = words.size == 3 && words[2] == "restore"
        if (agent == null || (words.size != 2 && !restore)) return refused("usage: profiles <agent> [restore]")
        return profileControl?.answer(AgentId(agent), restore) ?: refused("no model profiles installed")
    }

    private suspend fun adopt(words: List<String>): String {
        val value = words.drop(1).singleOrNull()?.takeIf(agentId::matches)
            ?: return refused("expected a plain agent id")
        val agent = AgentId(value)
        val owner = host.initial.owner.core
        val before = core.placement(agent)
        if (before?.holderNodeId == owner && before.gate == "active") return ok("epoch=${before.epochN}")
        core.createAgent(agent)
        val placement = core.placement(agent)
        if (placement?.holderNodeId != owner || placement.gate != "active") return refused("host placement unavailable")
        return ok("epoch=${placement.epochN}")
    }

    private suspend fun placement(words: List<String>): String {
        val move = words.first() == "move"
        if (words.size != (if (move) 3 else 2)) return refused("invalid placement command")
        val agent = AgentId(words[1])
        val self = host.initial.owner.core
        val members = core.membership().members.filter { it.status == MemberStatus.ACTIVE }.map { it.nodeId }
        val targets = members.filterNot { it == self }
        return if (move) move(agent, targets, words[2]) else check(agent, targets)
    }

    private suspend fun move(agent: AgentId, targets: List<String>, prefix: String): String {
        if (prefix.length !in setOf(8, 64)) return refused("unknown or ambiguous target")
        val target = targets.singleOrNull { it.startsWith(prefix) } ?: return refused("unknown or ambiguous target")
        val epoch = withTimeoutOrNull(MOVE_WAIT_MS) { core.moveAgent(agent, CoreNodeId(target)) }
            ?: return managedReply(HolderTurnResult.Unknown("move may still complete"))
        return ok("epoch=$epoch")
    }

    private suspend fun check(agent: AgentId, targets: List<String>): String {
        if (targets.isEmpty()) return refused("no active target")
        val checks = core.moveCheck(agent, targets.map(::CoreNodeId))
        val check = targets.associateWith { target -> checks.singleOrNull { it.target == target } }
        val problems = check.mapNotNull { (target, result) ->
            val reason = if (result?.answered == true) result.reason else "no answer"
            reason?.let { "${target.take(8)} ${safeReason(it)}" }
        }
        return if (problems.isEmpty()) ok("ready=${targets.joinToString(",") { it.take(8) }}")
        else refused(problems.joinToString("; "))
    }

    private fun fingerprints(words: List<String>): DevicePins? {
        if (words.size != 3 || !words.drop(1).all { it.matches(fingerprint) }) return null
        return DevicePins(words[1], words[2])
    }

    private companion object {
        const val MOVE_WAIT_MS = 10_000L
        val agentId = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val fingerprint = Regex("[a-f0-9]{64}")
        fun ok(body: String) = "$body\nok"
        fun safeReason(reason: String) = reason.filterNot(Char::isISOControl).take(240)
        fun refused(reason: String) = "refused: ${safeReason(reason)}"
    }
}

internal fun managedPathLines(peers: List<PeerPresence>): List<String> = peers.filter { it.online }
    .map { "device=${it.nodeId.take(8)} path=unknown" }
