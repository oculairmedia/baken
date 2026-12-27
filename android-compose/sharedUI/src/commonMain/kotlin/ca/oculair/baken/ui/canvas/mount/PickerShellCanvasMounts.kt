package ca.oculair.baken.ui.canvas.mount

import ca.oculair.baken.data.canvas.mount.client.CanvasMountProblem
import ca.oculair.baken.data.canvas.mount.client.CanvasMountReach
import ca.oculair.baken.data.canvas.mount.client.CanvasPick
import ca.oculair.baken.data.canvas.mount.client.CanvasPickerState
import ca.oculair.baken.data.canvas.mount.client.ConversationCanvasPicker
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.ui.shell.sidebar.ShellCanvasMountState
import ca.oculair.baken.ui.shell.sidebar.ShellCanvasMounts
import ca.oculair.baken.ui.shell.sidebar.ShellCanvasPickOutcome
import ca.oculair.baken.ui.shell.sidebar.ShellCanvasPickPlan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The side menu's view of the window's [picker]: its state and picks in the menu's own terms. */
internal class PickerShellCanvasMounts(private val picker: ConversationCanvasPicker) : ShellCanvasMounts {
    override val state: Flow<ShellCanvasMountState> = picker.state.map(::menuStateOf)

    override fun pickPlan(): ShellCanvasPickPlan = when {
        picker.mountTarget() == null -> ShellCanvasPickPlan.Open
        picker.inCanvasMode() -> ShellCanvasPickPlan.Mount
        else -> ShellCanvasPickPlan.OpenAndMount
    }

    override fun ownOnScreen(): CanvasId? = picker.focus.onScreen.value?.ownCanvas

    override suspend fun pick(canvas: CanvasId): ShellCanvasPickOutcome = outcomeOf(picker.pick(canvas))

    override suspend fun useOwn(): ShellCanvasPickOutcome = outcomeOf(picker.useOwnCanvas())

    private companion object {
        fun menuStateOf(state: CanvasPickerState): ShellCanvasMountState = ShellCanvasMountState(
            mountsOnPick = state.mountsOnPick,
            mounted = state.mounted,
            own = state.target?.ownCanvas,
            deviceOnly = state.reach == CanvasMountReach.Device,
            notForPane = setOfNotNull(state.target?.ownCanvas, state.onBoard),
            shown = state.shown,
        )

        fun outcomeOf(pick: CanvasPick): ShellCanvasPickOutcome = when (pick) {
            CanvasPick.OpenAsBefore -> ShellCanvasPickOutcome.OpenAsBefore
            is CanvasPick.Mounted -> ShellCanvasPickOutcome.Mounted
            CanvasPick.Unsaved -> ShellCanvasPickOutcome.Unsaved
            is CanvasPick.Failed -> outcomeOf(pick.problem)
        }

        fun outcomeOf(problem: CanvasMountProblem): ShellCanvasPickOutcome = when (problem) {
            CanvasMountProblem.Denied -> ShellCanvasPickOutcome.Denied
            is CanvasMountProblem.InvalidInput -> ShellCanvasPickOutcome.Invalid
            is CanvasMountProblem.Unavailable -> ShellCanvasPickOutcome.Unavailable
            CanvasMountProblem.OutcomeUnknown -> ShellCanvasPickOutcome.Unknown
        }
    }
}
