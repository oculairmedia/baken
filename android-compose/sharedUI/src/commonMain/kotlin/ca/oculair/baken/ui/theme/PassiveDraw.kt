package ca.oculair.baken.ui.theme

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent

/** Installed only by an explicitly profiled desktop. Never observe snapshot state in draw. */
internal var countDraw: ((String) -> Unit)? = null

internal fun Modifier.probeDraw(tag: String): Modifier {
    val count = countDraw ?: return this
    return drawWithContent {
        count(tag)
        drawContent()
    }
}
