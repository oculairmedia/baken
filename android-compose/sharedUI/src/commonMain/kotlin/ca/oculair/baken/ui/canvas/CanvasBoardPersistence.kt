package ca.oculair.baken.ui.canvas

import ca.oculair.baken.ui.canvas.lifetime.DrawingBaseline
import ca.oculair.baken.ui.canvas.lifetime.DrawingKey
import ca.oculair.baken.util.attr
import androidx.compose.ui.graphics.Color
import ca.oculair.baken.data.canvas.CanvasHistory
import ca.oculair.baken.util.Telemetry
import io.ak1.drawbox.domain.model.DrawingSerializer
import io.ak1.drawbox.domain.model.Element
import io.ak1.drawbox.domain.model.PayLoad
import io.ak1.drawbox.domain.model.State
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** True when two controller states carry the same immutable drawing, regardless of tools/camera. */
internal fun State.matchesDrawing(other: State): Boolean = elements === other.elements && bgColor == other.bgColor

private fun CanvasBoard.draft() = controller.state.value.let { DrawingKey(it.elements, it.bgColor, ui.followsTheme) }

/**
 * Records that [elements] and [background] are stored and may be acknowledged.
 *
 * The acknowledgment names the elements list itself, so a controller still holding it shows
 * exactly what storage has, and a newer edit to the same canvas shows something else. Writes run
 * one at a time under the save mutex, so the save that lands is the newest one made: an older
 * drawing cannot acknowledge itself over it.
 */
internal fun CanvasBoardUi.acknowledgeDrawing(elements: List<Element>, background: Color) {
    acknowledgedDrawing = DrawingKey(elements, background, followsTheme)
}

/** Records the drawing actually imported, including DrawBox's defaults and normalization. */
internal suspend fun CanvasBoard.acceptDrawingBaseline() {
    val drawing = draft()
    // Undo can move the history cursor while serialization runs. Only storage tracks the captured draft.
    ui.historyElements = drawing.elements
    ui.drawingBaseline = withContext(Dispatchers.Default) { DrawingBaseline(drawing.serializeDrawing(), drawing.followsTheme) }
    ui.importedDrawing = drawing.elements to drawing.bgColor
    // Opening shows a scene the session already holds, so there is nothing of the drawing to save.
    ui.acknowledgedDrawing = drawing
}

/** Completes persistence before a viewer may dispose the board; failure keeps the draft mounted. */
internal suspend fun CanvasBoard.flushDrawing(): Boolean = ui.drawingSaveMutex.withLock { flushDrawingLocked() }

/** Caller holds [CanvasBoardUi.drawingSaveMutex], also used by remote imports. */
internal suspend fun CanvasBoard.flushDrawingLocked(): Boolean {
    if (hasNothingToFlush()) return true
    while (true) {
        val drawing = draft()
        if (ui.acknowledgedDrawing == drawing) return true
        val baseline = ui.drawingBaseline ?: return false
        if (!persistDrawingOrRetainDraft(drawing, baseline)) return false
    }
}

/**
 * True when the board owes storage nothing: it is not open yet, or the drawing on it is the one
 * already acknowledged, or the very same drawing is being written right now, which acknowledges
 * it when storage takes it and shows the error and keeps the draft when it does not. Writing for
 * that last case could only duplicate the retry and queue the identical document behind it.
 */
private fun CanvasBoard.hasNothingToFlush(): Boolean {
    if (!ui.initialLoadDone || session == null) return true
    val key = draft()
    return ui.acknowledgedDrawing == key || ui.pendingDrawingWrite == key
}

private suspend fun CanvasBoard.persistDrawingOrRetainDraft(drawing: DrawingKey, baseline: DrawingBaseline): Boolean = try {
    // Finish an acknowledged write even if a newer stroke cancels the debounce effect.
    withContext(NonCancellable) { persistDrawing(drawing, baseline) }
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (expectedFailure: Exception) {
    ui.statusMessage = "Error: Could not save drawing: ${expectedFailure.message ?: "Unknown"}"
    Telemetry.error("CanvasWorkspace", "drawing.save.failed", expectedFailure, "canvasId" attr requireNotNull(session).canvasId.value)
    false
}

private suspend fun CanvasBoard.persistDrawing(drawing: DrawingKey, baseline: DrawingBaseline) {
    ui.pendingStepRecorded = false
    ui.pendingDrawingWrite = drawing
    try {
        writeDrawing(drawing, baseline)
    } finally {
        if (ui.pendingDrawingWrite == drawing) ui.pendingDrawingWrite = null
    }
}

private suspend fun CanvasBoard.writeDrawing(drawing: DrawingKey, baseline: DrawingBaseline) {
    val json = withContext(Dispatchers.Default) {
        drawing.serializeDrawing().also { json ->
            val activeSession = requireNotNull(session)
            val policy = drawing.followsTheme.takeIf { it != baseline.followsTheme }
            activeSession.applyDrawingDraft(json, baseline.json, policy)
        }
    }
    // Acknowledge only this snapshot, never the merged session scene. Remote elements that are
    // still absent from the controller must be imported, rather than marked as already shown.
    ui.acknowledgedDrawing = drawing
    ui.drawingBaseline = DrawingBaseline(json, drawing.followsTheme)
    ui.lastExportedJson = json
    ui.lastDrawing = withContext(Dispatchers.Default) { CanvasWorkspaceSupport.drawingOf(json) }
    ui.importedDrawing = drawing.elements to drawing.bgColor
    if (!ui.pendingStepRecorded) recordDrawingStep(drawing.elements)
}

private fun DrawingKey.serializeDrawing(): String = DrawingSerializer.serialize(PayLoad(bgColor = bgColor, elements = elements))

internal fun CanvasBoard.recordHistoryBranch() {
    if (!ui.initialLoadDone || !kept.history.canRedo.value) return
    if (controller.canUndo.value) recordPendingInk()
}

/** Drain an older in-flight drawing before recording newer ink. Its eventual acknowledgement
 * must neither add a second step nor move the history cursor back to the older elements. */
internal fun CanvasBoard.recordPendingInk() {
    val pending = ui.pendingDrawingWrite
    if (pending != null && !ui.pendingStepRecorded) {
        recordDrawingStep(pending.elements)
        ui.pendingStepRecorded = true
    }
    recordDrawingStep(controller.state.value.elements)
}

/** A saved drawing change is one undo step, unless undo or redo made it. */
private fun CanvasBoard.recordDrawingStep(elementsNow: List<Element>) {
    val shouldRecord = CanvasWorkspaceSupport.shouldRecordDrawingStep(ui.historyElements, elementsNow, isApplyingHistory = false)
    ui.historyElements = elementsNow
    if (shouldRecord) {
        kept.history.record(CanvasHistory.Step.Drawing())
    }
}
