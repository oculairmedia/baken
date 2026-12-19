package ca.oculair.baken.ui.canvas.plugin

import ca.oculair.baken.data.canvas.CanvasDocumentFrame
import ca.oculair.baken.data.canvas.CanvasHistory
import ca.oculair.baken.data.canvas.CanvasOpProjector
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.movePluginElement
import ca.oculair.baken.data.canvas.plugin.CanvasPluginElement
import ca.oculair.baken.data.canvas.removePluginElement
import ca.oculair.baken.data.model.CanvasElementId

/**
 * What a person does to a plugin element on the board, through the session's own plugin element
 * writes (plan section 4): a move or resize writes ONLY the frame register,
 * owned by USER, so it never overwrites what the plugin writes to the element's state; a removal
 * removes it. Each returns its undo step for the board's history, or null when nothing changed.
 */
internal object PluginElementEdits {
    suspend fun move(session: CanvasSession, id: String, frame: CanvasDocumentFrame): CanvasHistory.Step.Documents? =
        session.movePluginElement(CanvasElementId(id), frame)

    suspend fun remove(session: CanvasSession, id: String): CanvasHistory.Step.Documents? = session.removePluginElement(CanvasElementId(id))

    /** The plugin elements on [session]'s board. */
    fun elementsOf(session: CanvasSession): List<CanvasPluginElement> = CanvasOpProjector.pluginElementsOf(session.sceneJsonOrEmpty())
}
