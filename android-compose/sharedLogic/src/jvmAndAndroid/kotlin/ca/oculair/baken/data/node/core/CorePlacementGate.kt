package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.CoreException
import ca.oculair.baken.core.ffi.InternalException
import ca.oculair.baken.core.ffi.PlacementStatus
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.placement.AgentPlacement
import ca.oculair.baken.data.node.placement.AgentPlacementGate
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.node.placement.decidePlacement

/**
 * The placement gate over the Rust core this node runs (node-protocol-v1 N-4.6a): an input starts a turn only when
 * the core's gate for its agent reads `active`, or on v1 when it keeps no placement for the agent. [core] is the core
 * running now; only the legacy gate can admit input with no running core. Any other
 * failure of the core refuses the input as unavailable, so a node never runs a turn its core could not vouch for.
 */
class CorePlacementGate(private val core: () -> CoreNodeAgentControl?) : AgentPlacementGate {
    internal var runningNode: (() -> CoreNodeHandle?)? = null
    internal var turnRegistry: TurnLedgerRegistry? = null

    private var managed = false

    /** Install once before any reader can see this gate. Local and embedded starts share the same writer check. */
    internal fun manage(registry: TurnLedgerRegistry, running: () -> CoreNodeHandle?) {
        check(!managed)
        turnRegistry = registry
        runningNode = running
        managed = true
    }

    /** A networked embedded host must keep the same running writer through the placement read. */
    internal suspend fun embeddedAdmission(agent: AgentId): InputAdmission {
        val current = runningNode ?: return if (managed) InputAdmission.Unavailable else legacyAdmission(agent)
        val node = current() ?: return InputAdmission.Unavailable
        if (!turnsAvailable() || !isRunningWriter(node)) return InputAdmission.Unavailable
        return readWhileRunning(agent, node, current)
    }

    private suspend fun readWhileRunning(
        agent: AgentId,
        node: CoreNodeHandle,
        current: () -> CoreNodeHandle?,
    ): InputAdmission {
        val answer = readPlacement(node, agent, InputAdmission.Unavailable)
        if (current() !== node || !node.isRunning) return InputAdmission.Unavailable
        return if (turnsAvailable()) answer else InputAdmission.Unavailable
    }

    private fun turnsAvailable(): Boolean = turnRegistry?.paused() == false

    private fun isRunningWriter(node: CoreNodeHandle): Boolean = node.isRunning && node === core()

    /** Admits an input for [agent] unless the core's gate for it reads anything but `active`. */
    override suspend fun admission(agent: AgentId): InputAdmission {
        return if (managed) embeddedAdmission(agent) else legacyAdmission(agent)
    }

    private suspend fun legacyAdmission(agent: AgentId): InputAdmission {
        val handle = core() ?: return InputAdmission.Admit
        return readPlacement(handle, agent, InputAdmission.Admit)
    }

    private suspend fun readPlacement(
        handle: CoreNodeAgentControl,
        agent: AgentId,
        notRunning: InputAdmission,
    ): InputAdmission = try {
        val status = handle.placement(agent)
        decidePlacement(status?.gate, status?.toAgentPlacement(), agent.takeIf { managed })
    } catch (_: CoreException.NotRunning) {
        notRunning
    } catch (_: CoreException) {
        InputAdmission.Unavailable
    } catch (_: InternalException) {
        InputAdmission.Unavailable
    }
}

/** The P-63 placement object of a core's placement status. */
internal fun PlacementStatus.toAgentPlacement(): AgentPlacement = AgentPlacement(
    agentId = AgentId(agentId),
    holderNodeId = holderNodeId,
    epochN = epochN.toLong(),
    epochClaimant = epochClaimant,
    state = state,
    retryAfterMs = retryAfterMs?.toLong(),
)
