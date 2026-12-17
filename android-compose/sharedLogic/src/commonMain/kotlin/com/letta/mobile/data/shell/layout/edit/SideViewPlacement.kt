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

    /**
     * True when a compact window draws the view over the page: [config] shows it in either lane, and the compact main
     * lane (room for one module, the page first) does not draw it itself. The menu's shown state and a phone's view
     * therefore agree wherever an agent placed it.
     */
    fun overCompactPage(config: ShellLayoutConfig): Boolean = shown(config) && slot !in config.mainLane(room = 1)

    /** [config] with the view shown or hidden, or why it cannot be (a full side lane). */
    fun toggled(config: ShellLayoutConfig): ShellLayoutEditResult {
        val holding = lanesHolding(config)
        val ops = if (holding.isEmpty()) {
            listOf(ShellLayoutOp.Add(ShellLanes.SIDE, slot, index = 0))
        } else {
            holding.map { lane -> ShellLayoutOp.Remove(lane, slot) }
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
 * The views a compact window draws over the page when a layout holds them: the first in lane order (main, then side;
 * a view the person showed last is first in the side lane), so two of them never fight for the one overlay.
 */
fun ShellLayoutConfig.overCompactPageView(): ModuleSlot? {
    val shownOver = listOf(SharedNotesPlacement, ExecutionPlacement).filter { it.overCompactPage(this) }.map { it.slot }
    return (mainLane() + sideLane()).firstOrNull { it in shownOver }
}
