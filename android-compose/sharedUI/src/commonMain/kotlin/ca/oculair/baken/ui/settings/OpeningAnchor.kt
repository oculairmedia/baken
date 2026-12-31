package ca.oculair.baken.ui.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.layout

/** Propagate the selected descendant's top through padding and nested columns during measure. */
internal class OpeningAnchor(private var pending: Boolean) {
    private var followingTop: Int? = null

    /** When late Backend detail grows above the reader, preserve the following group's screen position. */
    fun retainFollowingGroup(scroll: ScrollState, next: Int) {
        val old = followingTop
        followingTop = next
        if (old == null || old == next) return
        if (scroll.value >= old) {
            scroll.dispatchRawDelta((next - old).toFloat())
        }
    }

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
