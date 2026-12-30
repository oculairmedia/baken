package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.constrainHeight
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Measure the real list once, with its actual viewport. Only ease changes to the content,
 * never space returned by the keyboard or the bar. A capped body has no known natural height. */
@Composable
internal fun Modifier.easeBodyHeight(spec: AnimationSpec<Float>): Modifier {
    val scope = rememberCoroutineScope()
    val body = remember { BodyHeight() }
    return clipToBounds().layout { child, constraints ->
        val measured = child.measure(constraints)
        val next = measured.height
        if (body.target != next) {
            val start = body.height
            body.job?.cancel()
            val resized = body.atLimit && next > body.target || next == constraints.maxHeight && next < body.target
            body.target = next
            body.animation = if (start < 0 || resized) null else Animatable(start.toFloat())
            body.animation?.let { animation ->
                body.job = scope.launch { animation.animateTo(next.toFloat(), spec) }
            }
        }
        body.atLimit = next == constraints.maxHeight
        layout(measured.width, constraints.constrainHeight(body.height)) { measured.place(0, 0) }
    }
}

private class BodyHeight {
    var target = -1
    var atLimit = false
    var animation: Animatable<Float, androidx.compose.animation.core.AnimationVector1D>? = null
    var job: Job? = null
    val height get() = animation?.value?.roundToInt() ?: target
}
