package ca.oculair.baken.ui.theme

import ca.oculair.baken.ui.theme.tokens.countDraw
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent

internal fun Modifier.probeDraw(tag: String): Modifier {
    val count = countDraw ?: return this
    return drawWithContent {
        count(tag)
        drawContent()
    }
}
