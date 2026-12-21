package ca.oculair.baken.ui.host

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private const val INITIAL_FRACTION = 0.62f
private val PeekHeight = 224.dp
private val DismissTravel = 64.dp

/** Nonmodal counterpart of the shared sheet. Only its grip takes drags; the page behind stays interactive. */
@Composable
internal fun LettaResizableSheet(
    label: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var fraction by rememberSaveable { mutableFloatStateOf(INITIAL_FRACTION) }
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        val available = constraints.maxHeight.coerceAtLeast(1).toFloat()
        val minimum = (PeekHeight / maxHeight).coerceAtMost(1f)
        val dismissAt = minimum - DismissTravel / maxHeight
        val drag = rememberDraggableState { delta ->
            fraction = (fraction - delta / available).coerceIn(0f, 1f)
        }
        // Read the changing fraction during measurement, not composition. Keep a single content mount.
        Surface(
            modifier = Modifier.testTag(LettaPaneTags.SHEET).fillMaxWidth().layout { measurable, bounds ->
                val height = (available * fraction.coerceAtLeast(minimum)).roundToInt().coerceAtMost(bounds.maxHeight)
                val child = measurable.measure(bounds.copy(minHeight = height, maxHeight = height))
                layout(child.width, child.height) { child.place(0, 0) }
            },
            color = BottomSheetDefaults.ContainerColor,
            shape = BottomSheetDefaults.ExpandedShape,
        ) {
            Column {
                Box(
                    Modifier.fillMaxWidth().height(48.dp)
                        .semantics {
                            contentDescription = label
                            expand { fraction = 1f; true }
                            collapse { fraction = minimum; true }
                            dismiss { onDismiss(); true }
                        }
                        .draggable(drag, Orientation.Vertical, onDragStopped = {
                            if (fraction <= dismissAt) onDismiss()
                            fraction = fraction.coerceAtLeast(minimum)
                        }),
                    contentAlignment = Alignment.Center,
                ) { BottomSheetDefaults.DragHandle() }
                content()
            }
        }
    }
}
