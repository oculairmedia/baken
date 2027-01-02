package ca.oculair.baken.ui.chat.voice

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle

/** [text] with its first [spoken] characters in [bright] and the rest in [dim]. */
internal fun spokenAnnotated(text: String, spoken: Int, bright: Color, dim: Color): AnnotatedString {
    val split = spoken.coerceIn(0, text.length)
    return buildAnnotatedString {
        withStyle(SpanStyle(color = bright)) { append(text, 0, split) }
        withStyle(SpanStyle(color = dim)) { append(text, split, text.length) }
    }
}
