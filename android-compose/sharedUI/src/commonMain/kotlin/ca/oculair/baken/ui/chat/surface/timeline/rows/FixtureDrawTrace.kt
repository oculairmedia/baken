package ca.oculair.baken.ui.chat.surface.timeline.rows

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import ca.oculair.baken.util.Telemetry

/** Opt-in stage markers for synthetic benchmark rows. Never includes message content in the trace. */
@Composable
internal fun rememberFixtureDrawTrace(text: String, prefix: String, key: Any, stage: String): Modifier {
    if (!text.startsWith(prefix) || !Telemetry.isTimelineOpenTraceEnabled()) return Modifier
    val prompt = text.removePrefix(prefix).substringBefore(' ')
    val id = prompt.substringAfterLast('-')
    if (id.length != 8 || !id.all { it in "0123456789abcdef" }) return Modifier
    return remember(key, stage, id) {
        var drawn = false
        Modifier.drawWithContent {
            drawContent()
            if (!drawn && size.width > 0f && size.height > 0f) {
                drawn = true
                Telemetry.measure("InteractiveSend", "$stage.$id") {}
            }
        }
    }
}
