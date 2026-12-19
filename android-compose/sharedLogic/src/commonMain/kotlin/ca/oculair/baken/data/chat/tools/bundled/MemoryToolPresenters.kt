package ca.oculair.baken.data.chat.tools.bundled

import ca.oculair.baken.data.chat.tools.ToolPresenter

/**
 * Memory tools: the memory tool, memory blocks and MemFS edits.
 *
 * One area's registration entries, each presenter in its own file: the builder of this area adds
 * a line here, and [BundledToolPresenters] combines the areas, so no two areas share a list.
 */
internal object MemoryToolPresenters {
    val tools: List<ToolPresenter> = listOf(MemoryBlockToolPresenter, MemfsToolPresenter)
}
