package ca.oculair.baken.data.chat.tools.bundled

import ca.oculair.baken.data.chat.tools.ToolCallFacts
import ca.oculair.baken.data.chat.tools.ToolInset
import ca.oculair.baken.data.chat.tools.ToolMatcher
import ca.oculair.baken.data.chat.tools.ToolPresenter
import ca.oculair.baken.data.chat.tools.ToolPresenterScope
import ca.oculair.baken.data.chat.tools.ToolStepLine
import ca.oculair.baken.data.chat.tools.ToolVerb

/**
 * letta-code's `Read` (and its other toolsets' `read_file`): "Read src/Main.kt", its chip opening the
 * file in the preview at the lines it read (`offset`, `limit`). No inset: the file is the preview's to show.
 */
internal object ReadToolPresenter : ToolPresenter {
    override val id: String = "read"

    override val matcher: ToolMatcher = ToolMatcher(listOf("Read", "read_file", "read_file_gemini", "ReadFile"))

    override fun line(call: ToolCallFacts, scope: ToolPresenterScope): ToolStepLine = ToolStepLine(
        verb = ToolVerb.Read,
        target = call.filePath().orEmpty(),
        previews = filePreview(call.filePath(), linesRead(call)),
        presenterId = id,
    )

    // The approved mockup: a read is its chip; the file itself opens in the preview, not inline.
    override fun inset(call: ToolCallFacts, scope: ToolPresenterScope): ToolInset? = null

    /** The 1-based lines read: from `offset` (1 when absent) for `limit` lines; null when the whole file was read. */
    private fun linesRead(call: ToolCallFacts): IntRange? {
        val limit = call.int("limit")?.takeIf { it > 0 }
        val offset = call.int("offset")?.takeIf { it > 0 }
        if (limit == null && offset == null) return null
        val first = offset ?: 1
        return first until first + (limit ?: 1)
    }
}
