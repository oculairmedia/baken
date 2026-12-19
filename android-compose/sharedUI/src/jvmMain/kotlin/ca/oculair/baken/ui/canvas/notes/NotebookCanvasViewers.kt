package ca.oculair.baken.ui.canvas.notes

import ca.oculair.baken.data.canvas.NotebookLocalStore
import ca.oculair.baken.data.canvas.notes.LocalNotebookNoteBackend
import ca.oculair.baken.data.canvas.notes.NotebookCanvasIdentity
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerRegistry

/** The views a host whose canvases are all [notebooks] offers: the core ones, and each canvas's note. */
fun notebookCanvasViewers(notebooks: NotebookLocalStore): CanvasDocumentViewerRegistry =
    notebookCanvasViewers(NotebookCanvasIdentity(notebooks), LocalNotebookNoteBackend(notebooks))
