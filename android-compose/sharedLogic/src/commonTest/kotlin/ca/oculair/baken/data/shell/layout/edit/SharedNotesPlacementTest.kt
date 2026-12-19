package ca.oculair.baken.data.shell.layout.edit

import ca.oculair.baken.data.shell.layout.ModuleSlot
import ca.oculair.baken.data.shell.layout.ShellLanes
import ca.oculair.baken.data.shell.layout.ShellLayoutConfig
import ca.oculair.baken.data.shell.layout.ShellViews
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The person's shared-notes toggle is an ordinary checked layout edit beside the page. */
class SharedNotesPlacementTest {
    private val page = ModuleSlot(ShellViews.PAGE)
    private val sidePane = ModuleSlot(ShellViews.SIDE_PANE)

    private fun applied(config: ShellLayoutConfig) = assertIs<ShellLayoutEditResult.Applied>(SharedNotesPlacement.toggled(config)).after

    @Test
    fun showingPutsTheViewFirstInTheSideLaneAndKeepsThePage() {
        val shown = applied(ShellLayoutConfig.Default)

        assertEquals(listOf(SharedNotesPlacement.SLOT, sidePane), shown.sideLane())
        assertEquals(listOf(page), shown.mainLane())
        assertTrue(SharedNotesPlacement.shown(shown))
        assertTrue(SharedNotesPlacement.overCompactPage(shown))
    }

    @Test
    fun hidingTakesItOutOfWhicheverLaneHoldsIt() {
        val inMain = ShellLayoutConfig.Default.copy(
            lanes = ShellLayoutConfig.Default.lanes + (ShellLanes.MAIN to listOf(page, SharedNotesPlacement.SLOT)),
        )
        assertTrue(SharedNotesPlacement.shown(inMain))
        assertTrue(SharedNotesPlacement.overCompactPage(inMain), "a phone's main lane draws only the page, so the view goes over it")

        val hidden = applied(inMain)
        assertEquals(listOf(page), hidden.mainLane())
        assertFalse(SharedNotesPlacement.shown(hidden))
        assertFalse(SharedNotesPlacement.shown(applied(applied(ShellLayoutConfig.Default))))
        assertFalse(SharedNotesPlacement.overCompactPage(hidden))
    }

    @Test
    fun aFullSideLaneRefusesRatherThanDroppingAModule() {
        val full = ShellLayoutConfig.Default.copy(
            lanes = ShellLayoutConfig.Default.lanes + (
                ShellLanes.SIDE to listOf(sidePane, ModuleSlot(ShellViews.TASKS), ModuleSlot(ShellViews.CANVAS, "board"))
            ),
        )
        assertIs<ShellLayoutEditResult.Rejected>(SharedNotesPlacement.toggled(full))
    }

    @Test
    fun anAgentMayPlaceTheViewInTheMainOrSideLaneWithoutAnObject() {
        val main = ShellLayoutCatalog.lane(ShellLanes.MAIN)!!.view(ShellViews.DOCUMENT)
        val side = ShellLayoutCatalog.lane(ShellLanes.SIDE)!!.view(ShellViews.DOCUMENT)
        assertFalse(main!!.needsObject)
        assertEquals(main, side)
        val withObject = ShellLayoutOp.Add(ShellLanes.SIDE, ModuleSlot(ShellViews.DOCUMENT, "note"))
        val refused = assertIs<ShellLayoutEditResult.Rejected>(ShellLayoutEdits.apply(ShellLayoutConfig.Default, listOf(withObject)))
        assertEquals(ShellLayoutEditRule.OBJECT_NOT_ALLOWED, refused.errors.single().rule)
    }
}

/** The "Where it runs" toggle is the same checked edit as the shared-notes one, for the execution view. */
class ExecutionPlacementTest {
    private val page = ModuleSlot(ShellViews.PAGE)
    private val sidePane = ModuleSlot(ShellViews.SIDE_PANE)

    private fun applied(config: ShellLayoutConfig) = assertIs<ShellLayoutEditResult.Applied>(ExecutionPlacement.toggled(config)).after

    @Test
    fun showingPutsTheExecutionViewFirstInTheSideLaneAndHidingTakesItOut() {
        val shown = applied(ShellLayoutConfig.Default)
        assertEquals(listOf(ExecutionPlacement.slot, sidePane), shown.sideLane())
        assertEquals(listOf(page), shown.mainLane())
        assertEquals(ShellViews.EXECUTION, ExecutionPlacement.slot.view)
        assertTrue(ExecutionPlacement.shown(shown) && ExecutionPlacement.overCompactPage(shown))
        assertFalse(SharedNotesPlacement.shown(shown), "the two views are separate toggles")

        val hidden = applied(shown)
        assertFalse(ExecutionPlacement.shown(hidden))
        assertEquals(ShellLayoutConfig.Default.sideLane(), hidden.sideLane())
    }

    @Test
    fun aFullSideLaneRefusesRatherThanDroppingAModule() {
        val full = ShellLayoutConfig.Default.copy(
            lanes = ShellLayoutConfig.Default.lanes + (
                ShellLanes.SIDE to listOf(sidePane, ModuleSlot(ShellViews.TASKS), ModuleSlot(ShellViews.CANVAS, "board"))
            ),
        )
        assertIs<ShellLayoutEditResult.Rejected>(ExecutionPlacement.toggled(full))
    }

    @Test
    fun theCatalogLetsAnAgentPlaceTheViewWithoutAnObjectInTheMainAndSideLanes() {
        listOf(ShellLanes.MAIN, ShellLanes.SIDE).forEach { lane ->
            val spec = ShellLayoutCatalog.lane(lane)!!.view(ShellViews.EXECUTION)
            assertFalse(spec!!.needsObject)
        }
    }

    @Test
    fun aPhoneTogglesWhatItShowsNotAViewAnotherCoversAndAWideWindowTogglesWhatTheLayoutHolds() {
        val notes = assertIs<ShellLayoutEditResult.Applied>(SharedNotesPlacement.toggled(ShellLayoutConfig.Default)).after
        // Execution is shown last, so it is first in the side lane and covers the notes on a phone.
        val both = applied(notes)
        assertTrue(ExecutionPlacement.shownFor(both, compact = true) && !SharedNotesPlacement.shownFor(both, compact = true))
        assertTrue(SharedNotesPlacement.shownFor(both, compact = false), "a wide window shows both beside the page")

        val front = assertIs<ShellLayoutEditResult.Applied>(SharedNotesPlacement.toggled(both, compact = true)).after
        assertTrue(SharedNotesPlacement.shownFor(front, compact = true), "the covered view comes to the front instead of being removed")
        assertFalse(ExecutionPlacement.shownFor(front, compact = true))
        assertTrue(ExecutionPlacement.shown(front), "the view that was covered is still held")

        val hidden = assertIs<ShellLayoutEditResult.Applied>(SharedNotesPlacement.toggled(front, compact = true)).after
        assertFalse(SharedNotesPlacement.shown(hidden), "toggling the visible view hides it")
        assertEquals(ExecutionPlacement.slot, hidden.overCompactPageView())
    }

    private fun held(inMain: ModuleSlot) = ShellLayoutConfig.Default.copy(
        lanes = ShellLayoutConfig.Default.lanes + (ShellLanes.MAIN to listOf(page, inMain)),
    )

    @Test
    fun executionShownWhileNotesIsHeldInTheMainLaneIsTheViewAPhoneDrawsAndShowingItAgainHidesIt() {
        val config = held(inMain = SharedNotesPlacement.SLOT)
        assertEquals(SharedNotesPlacement.SLOT, config.overCompactPageView(), "before: the held notes view is drawn")

        val shown = assertIs<ShellLayoutEditResult.Applied>(ExecutionPlacement.toggled(config, compact = true)).after
        assertEquals(ExecutionPlacement.slot, shown.overCompactPageView(), "the view shown last wins over one held in main")
        assertTrue(ExecutionPlacement.shownFor(shown, compact = true) && !SharedNotesPlacement.shownFor(shown, compact = true))
        assertEquals(listOf(page, SharedNotesPlacement.SLOT), shown.mainLane(), "the page and the other held view are kept")

        val hidden = assertIs<ShellLayoutEditResult.Applied>(ExecutionPlacement.toggled(shown, compact = true)).after
        assertFalse(ExecutionPlacement.shown(hidden))
        assertEquals(SharedNotesPlacement.SLOT, hidden.overCompactPageView(), "the held notes view is drawn again")
    }

    @Test
    fun notesShownWhileExecutionIsHeldInTheMainLaneIsTheViewAPhoneDraws() {
        val config = held(inMain = ExecutionPlacement.slot)
        assertEquals(ExecutionPlacement.slot, config.overCompactPageView())

        val shown = assertIs<ShellLayoutEditResult.Applied>(SharedNotesPlacement.toggled(config, compact = true)).after
        assertEquals(SharedNotesPlacement.SLOT, shown.overCompactPageView())
        assertTrue(SharedNotesPlacement.shownFor(shown, compact = true) && !ExecutionPlacement.shownFor(shown, compact = true))
        assertEquals(listOf(page, ExecutionPlacement.slot), shown.mainLane())
        assertTrue(ExecutionPlacement.shown(shown), "the covered view is still held")
    }

    @Test
    fun aPhoneDrawsTheFirstSideViewOverThePageWhateverIsShown() {
        val notes = assertIs<ShellLayoutEditResult.Applied>(SharedNotesPlacement.toggled(ShellLayoutConfig.Default)).after
        val both = applied(notes)
        assertEquals(setOf(ExecutionPlacement.slot, SharedNotesPlacement.SLOT), both.sideLane().toSet() - sidePane)
        assertEquals(both.sideLane().first { it != sidePane }, both.overCompactPageView())
        assertEquals(null, ShellLayoutConfig.Default.overCompactPageView())
        val main = ShellLayoutConfig.Default.copy(
            lanes = ShellLayoutConfig.Default.lanes + (ShellLanes.MAIN to listOf(page, ExecutionPlacement.slot)),
        )
        assertEquals(ExecutionPlacement.slot, main.overCompactPageView(), "a phone's main lane draws only the page")
    }
}
