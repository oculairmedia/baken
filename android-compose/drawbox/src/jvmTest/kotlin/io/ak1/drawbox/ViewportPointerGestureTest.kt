package io.ak1.drawbox

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.presentation.PanFling
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(InternalComposeUiApi::class, ExperimentalTestApi::class)
class ViewportPointerGestureTest {
    @Test
    fun nativePanUsesPixelsAndMatchesWheelDirection() = runDesktopComposeUiTest(width = 200, height = 200) {
        val intents = mountViewport()

        runOnIdle {
            val anchor = Offset(24f, 51f)
            scene.sendPointerEvent(PointerEventType.PanStart, anchor)
            scene.sendPointerEvent(PointerEventType.PanMove, anchor, panGestureOffset = Offset(10f, -20f))
            scene.sendPointerEvent(PointerEventType.PanEnd, anchor)
            scene.sendPointerEvent(PointerEventType.Scroll, anchor, scrollDelta = Offset(0f, -2f))

            assertEquals(listOf(Intent.PanBy(Offset(-10f, 20f)), Intent.PanBy(Offset(-0f, 100f))), intents)
        }
    }

    @Test
    fun wheelModifiersKeepTheirExistingZoomAndHorizontalPan() = runDesktopComposeUiTest(width = 200, height = 200) {
        val intents = mountViewport()

        runOnIdle {
            val anchor = Offset(24f, 51f)
            scene.sendPointerEvent(
                PointerEventType.Scroll, anchor, scrollDelta = Offset(0f, -1f),
                keyboardModifiers = PointerKeyboardModifiers(isCtrlPressed = true),
            )
            scene.sendPointerEvent(
                PointerEventType.Scroll, anchor, scrollDelta = Offset(0f, 1f),
                keyboardModifiers = PointerKeyboardModifiers(isShiftPressed = true),
            )

            assertEquals(listOf(Intent.ZoomBy(1.1f, anchor), Intent.PanBy(Offset(-50f, 0f))), intents)
        }
    }

    @Test
    fun nativePinchUsesItsAnchorAndSkipsAnAlreadyHandledEvent() = runDesktopComposeUiTest(width = 200, height = 200) {
        val intents = mountViewport()

        runOnIdle {
            val anchor = Offset(24f, 51f)
            pinch(anchor, 1.25f)
            pinch(anchor, 1f)
            pinch(Offset(150f, 51f), 1.25f)

            assertEquals(listOf(Intent.ZoomBy(1.25f, anchor)), intents)
        }
    }

    private fun DesktopComposeUiTest.mountViewport(): List<Intent> {
        val intents = mutableListOf<Intent>()
        setContent {
            val scope = rememberCoroutineScope()
            val fling = remember(scope) { PanFling(scope) { intents += Intent.PanBy(it) } }
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type == PointerEventType.ScaleChange) {
                                    event.changes.filter { it.position.x > 100f }.forEach { it.consume() }
                                }
                            }
                        }
                    }
                    .viewportPointerGestures(fling) { intents += it },
            )
        }
        return intents
    }

    private fun DesktopComposeUiTest.pinch(anchor: Offset, factor: Float) {
        scene.sendPointerEvent(PointerEventType.ScaleStart, anchor)
        scene.sendPointerEvent(PointerEventType.ScaleChange, anchor, scaleGestureFactor = factor)
        scene.sendPointerEvent(PointerEventType.ScaleEnd, anchor)
    }
}
