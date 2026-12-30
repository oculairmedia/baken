package ca.oculair.baken.ui.settings.layout

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.layout

/** Propagate the selected descendant's top through padding and nested columns during measure. */
internal class OpeningAnchor(private var pending: Boolean) {
    private val top = HorizontalAlignmentLine(::minOf)

    val mark = Modifier.layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        layout(child.width, child.height, mapOf(top to 0)) { child.place(0, 0) }
    }

    /** Immediately inside verticalScroll, so its own measure clamps the offset before placement. */
    fun position(scroll: ScrollState): Modifier = Modifier.layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        if (pending) {
            pending = false
            val offset = child[top].takeUnless { it == AlignmentLine.Unspecified } ?: 0
            scroll.dispatchRawDelta((offset - scroll.value).toFloat())
        }
        layout(child.width, child.height) { child.place(0, 0) }
    }
}
