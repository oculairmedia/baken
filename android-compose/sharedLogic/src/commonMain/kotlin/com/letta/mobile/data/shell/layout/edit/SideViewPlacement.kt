package com.letta.mobile.data.shell.layout.edit

import com.letta.mobile.data.shell.layout.ModuleSlot
import com.letta.mobile.data.shell.layout.ShellLanes
import com.letta.mobile.data.shell.layout.ShellLayoutConfig
import com.letta.mobile.data.shell.layout.ShellViews

/**
 * A view the person shows beside the page and hides again from a menu, as a layout change: showing puts [slot] first
 * in the side lane, beside the page (the main agent's chat stays where it is); hiding takes it out of whichever lane
 * holds it. The change goes through [ShellLayoutEdits], so it obeys the same rules as an agent's edit and is undoable
 * like one. The view names no object.
 */
open class SideViewPlacement(val slot: ModuleSlot) {
    /** True when [config] already shows the view in the main or side lane. */
    fun shown(config: ShellLayoutConfig): Boolean = lanesHolding(config).isNotEmpty()

    /** What the toggle reads: in a [compact] window the view the person sees, else the view the layout holds. */
    fun shownFor(config: ShellLayoutConfig, compact: Boolean): Boolean =
        if (compact) visibleOverCompactPage(config) else shown(config)

    /**
     * True when a compact window draws the view over the page: [config] shows it in either lane, and the compact main
     * lane (room for one module, the page first) does not draw it itself. The menu's shown state and a phone's view
     * therefore agree wherever an agent placed it.
     */
    fun overCompactPage(config: ShellLayoutConfig): Boolean = shown(config) && slot !in config.mainLane(room = 1)

    /**
     * Whether a compact window draws this view now: of the side views a layout holds, a compact window draws only the
     * first ([overCompactPageView]), so another may cover this one while the layout still holds it.
     */
    fun visibleOverCompactPage(config: ShellLayoutConfig): Boolean = config.overCompactPageView() == slot

    /**
     * [config] with the view shown or hidden, or why it cannot be (a full side lane). In a [compact] window a view the
     * layout holds but another covers is brought to the front rather than hidden, so the toggle does what its label
     * says: it hides only what the person sees.
     */
    fun toggled(config: ShellLayoutConfig, compact: Boolean = false): ShellLayoutEditResult {
        val holding = lanesHolding(config)
        val covered = compact && holding.isNotEmpty() && !visibleOverCompactPage(config)
        val ops = when {
            holding.isEmpty() -> listOf(ShellLayoutOp.Add(ShellLanes.SIDE, slot, index = 0))
            covered -> holding.map { lane -> ShellLayoutOp.Remove(lane, slot) } + ShellLayoutOp.Add(ShellLanes.SIDE, slot, index = 0)
            else -> holding.map { lane -> ShellLayoutOp.Remove(lane, slot) }
        }
        return ShellLayoutEdits.apply(config, ops)
    }

    private fun lanesHolding(config: ShellLayoutConfig): List<String> = buildList {
        if (slot in config.mainLane()) add(ShellLanes.MAIN)
        if (slot in config.sideLane()) add(ShellLanes.SIDE)
    }
}

/** The person's "Shared notes" toggle: the document view beside the page. */
object SharedNotesPlacement : SideViewPlacement(ModuleSlot(ShellViews.DOCUMENT)) {
    /** The document view's slot; it names no object. */
    val SLOT: ModuleSlot = slot
}

/** The person's "Where it runs" toggle: the execution picker of the open agent beside the page. */
object ExecutionPlacement : SideViewPlacement(ModuleSlot(ShellViews.EXECUTION))

/**
 * The replication indicator's way in (replication-v1 R-10): the constellation's devices beside the page. A compact
 * window never draws it over the page (a phone leaves the members to Settings), so only a wide window offers it.
 */
object MembersPlacement : SideViewPlacement(ModuleSlot(ShellViews.MEMBERS))

/**
 * The view a compact window draws over the page when a layout holds several: the one the person showed last. Showing
 * a view puts it first in the side lane ([SideViewPlacement.toggled]), so the side lane is read before the main lane
 * (where an agent may have placed a view); within a lane the first wins. One order for Show and for the selector means
 * a Show always brings its view to the front, and a view another covers is still held, not lost.
 */
fun ShellLayoutConfig.overCompactPageView(): ModuleSlot? {
    val shownOver = listOf(SharedNotesPlacement, ExecutionPlacement).filter { it.overCompactPage(this) }.map { it.slot }
    return (sideLane() + mainLane()).firstOrNull { it in shownOver }
}
