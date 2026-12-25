package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.layout.LayoutCoordinates

internal class ComposerAnchors<T : Any> {
    var height by mutableIntStateOf(0)
    var dock by mutableStateOf<LayoutCoordinates?>(null)
    var page by mutableStateOf<LayoutCoordinates?>(null)
    var mini by mutableStateOf<T?>(null)
    var root: LayoutCoordinates? = null

    private fun bounds(node: LayoutCoordinates?): Rect? {
        if (node?.isAttached != true) return null
        return root?.localBoundingBoxOf(node, clipBounds = false)
    }

    fun target(progress: Float): Rect? {
        val from = bounds(dock)
        val to = bounds(page)
        if (from == null) return to
        if (to == null) return from
        return lerp(from, to, progress)
    }
}
