package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.CoreNodeId

/**
 * The two things a person can do with an execution target. They are different acts and never share
 * a button: [RUN_NEXT_TURN] borrows a node for one turn and leaves the agent where it lives, and
 * [MOVE_NOW] changes where the agent lives (the epoch-fenced move of placement-v1).
 *
 * @property label the words on the action's button.
 */
enum class ExecutionAction(val label: String) {
    /** Run only the next turn on the target; placement does not change. */
    RUN_NEXT_TURN("Run the next turn there"),

    /** Move the agent to the target now; the target becomes its holder. */
    MOVE_NOW("Move now"),
}

/**
 * Why a target, or one action on it, is not offered, in the words the picker shows. The host's own
 * answers decide each one; nothing here guesses.
 *
 * @property text the plain reason shown beside the disabled target or button.
 */
enum class ExecutionBlock(val text: String) {
    /** The core's membership view revoked the device. */
    REVOKED("Revoked from this constellation"),

    /** The device moved to a new key; the old key is retired. */
    ROTATED("Moved to a new key"),

    /** No confirmed authenticated session to the device right now. */
    OFFLINE("Not reachable right now"),

    /** The holder does not list the device as a move target (node.move.targets MT-3), or this device is not the holder. */
    MOVE_UNSUPPORTED("Can't take over an agent"),

    /** The device refused the last move to it; offered again once the epoch, membership or its presence changes. */
    MOVE_REFUSED("Refused the last move. Shown again when something changes"),

    /** The target already holds the agent. */
    ALREADY_RUNS_HERE("Already runs this agent"),

    /** The placement gate reads `moving`: the current holder stays until the move is confirmed. */
    MOVING("A move is in progress"),

    /** Placement names no holder, so there is nobody to start a move from. */
    NO_HOLDER("No device holds this agent yet"),

    /** The core could not say where the agent lives (a store or log error), so nothing is known about its holder. */
    PLACEMENT_UNKNOWN("Can't tell where this agent runs right now. Try again"),

    /**
     * No seam runs one turn on a node that does not hold the agent: the placement gate refuses an `input`
     * with `not_holder`, and the turn engine retries only against the client that refused it.
     */
    TURN_ROUTING_MISSING("Not available yet. A turn runs only where the agent lives; use Move now to change that"),

    /** The host bound no way to start a move from this device. */
    MOVE_NOT_BOUND("Moving isn't available from this device"),

    /** A move was started and the host reported a failure before it committed, with no refusal code. */
    MOVE_FAILED("Couldn't start the move. Try again"),

    /** One turn was sent to the target and the host reported a failure. */
    RUN_FAILED("Couldn't run the turn there. Try again"),
}

/** One action on one target: whether it is offered now, and the reason when it is not. */
data class ExecutionActionState(val action: ExecutionAction, val blockedBy: ExecutionBlock?) {
    /** Whether the person may use the action now. */
    val enabled: Boolean get() = blockedBy == null
}

/**
 * One place that could run the agent: this device or a constellation node.
 *
 * @property node the member's core node id.
 * @property name what the roster calls it, or a short id when it is unnamed.
 * @property isThisDevice whether this is the device showing the picker.
 * @property isCurrentExecutor whether placement says this node holds the agent now.
 * @property unavailable why the target cannot be used at all; null when it can.
 * @property actions both actions, [ExecutionAction.RUN_NEXT_TURN] then [ExecutionAction.MOVE_NOW].
 * @property refusal the words for why this target refuses a move (its move check's P-31 code, MT-5), shown beside a
 *   Move now blocked by [ExecutionBlock.MOVE_REFUSED]; null otherwise.
 */
data class ExecutionTarget(
    val node: CoreNodeId,
    val name: String,
    val isThisDevice: Boolean,
    val isCurrentExecutor: Boolean,
    val unavailable: ExecutionBlock?,
    val actions: List<ExecutionActionState>,
    val refusal: String? = null,
    val refusalCode: String? = null,
) {
    /** Whether the target can be used at all. */
    val available: Boolean get() = unavailable == null

    /** Whether this target refused the move because the agent needs a model profile (`missing_profiles`). */
    val needsProfile: Boolean get() = refusalCode == MISSING_PROFILES_CODE

    /** The state of [action] on this target. */
    fun action(action: ExecutionAction): ExecutionActionState = actions.first { it.action == action }
}

/**
 * The picker as it is now.
 *
 * @property agent the agent whose execution is chosen.
 * @property loading true until the core's roster has been read.
 * @property moving whether placement reads `moving`: every action waits for the host's answer.
 * @property targets this device and the constellation's nodes, the current executor first.
 * @property failure why the last action did not start, or null.
 * @property placementUnknown true when the core could not answer where the agent lives: no holder is shown and no move
 *   is offered until a read succeeds, which is not the same as the core keeping no placement.
 * @property executionUnavailable true when an authenticated remote host reports no execution-core binding. No device
 *   is inferred and retry is not offered because this is not a failed placement read.
 * @property refusal the words for why the last move was refused (its P-31 or request code), or null; shown in place of
 *   [failure]'s generic text when present.
 */
data class ExecutionPickerState(
    val agent: AgentId,
    val loading: Boolean,
    val moving: Boolean,
    val targets: List<ExecutionTarget>,
    val failure: ExecutionBlock?,
    val placementUnknown: Boolean = false,
    val executionUnavailable: Boolean = false,
    val refusal: String? = null,
) {
    /** The target for [node], or null when it is not listed. */
    fun target(node: CoreNodeId): ExecutionTarget? = targets.firstOrNull { it.node == node }
}
