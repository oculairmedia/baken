package ca.oculair.baken.data.chat.tools.bundled

import ca.oculair.baken.data.chat.tools.ToolPresenter

/**
 * File tools: Read, Write, Edit, Glob, Grep.
 *
 * One area's registration entries, each presenter in its own file: the builder of this area adds
 * a line here, and [BundledToolPresenters] combines the areas, so no two areas share a list.
 */
internal object FileToolPresenters {
    val tools: List<ToolPresenter> = listOf(
        ReadToolPresenter,
        WriteToolPresenter,
        EditToolPresenter,
        GlobToolPresenter,
        GrepToolPresenter,
    )
}
