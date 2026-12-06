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
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.presentation.PanFling
import io.ak1.drawbox.presentation.testPanFling
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(InternalComposeUiApi::class, ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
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

    @Test
    fun parentPinchCancelsPendingCoastAndTheNextWheelBurstStillCoasts() =
        runDesktopComposeUiTest(width = 200, height = 200) {
            val flingTime = TestScope()
            val intents = mountViewport(flingTime)

            runOnIdle {
                val anchor = Offset(150f, 51f)
                wheelBurst(anchor, startMillis = 100L)
                val wheelSteps = intents.size
                assertEquals(5, wheelSteps)

                pinch(anchor, 1.25f)
                flingTime.advanceUntilIdle()
                assertEquals(wheelSteps, intents.size)

                wheelBurst(anchor, startMillis = 1_000L)
                scene.sendPointerEvent(
                    PointerEventType.Scroll, anchor, scrollDelta = Offset(1f, 0f), timeMillis = 1_100L,
                    keyboardModifiers = PointerKeyboardModifiers(isCtrlPressed = true),
                )
                flingTime.advanceUntilIdle()
                assertTrue(intents.size > wheelSteps + 5, "a consumed wheel event with no zoom delta should not stop coast")
            }
        }

    @Test
    fun parentCtrlAndMetaZoomCancelActiveAndPendingLegacyCoast() =
        runDesktopComposeUiTest(width = 200, height = 200) {
            val flingTime = TestScope()
            val intents = mountViewport(flingTime)

            runOnIdle {
                val anchor = Offset(150f, 51f)
                wheelBurst(anchor, startMillis = 100L)
                flingTime.advanceTimeBy(150)
                assertTrue(intents.size > 5, "coast must have started before the Ctrl-wheel zoom")
                val beforeCtrlZoom = intents.size
                scene.sendPointerEvent(
                    PointerEventType.Scroll, anchor, scrollDelta = Offset(0f, -1f), timeMillis = 300L,
                    keyboardModifiers = PointerKeyboardModifiers(isCtrlPressed = true),
                )
                flingTime.advanceUntilIdle()
                assertEquals(beforeCtrlZoom, intents.size)

                wheelBurst(anchor, startMillis = 1_000L)
                val beforeMetaZoom = intents.size
                assertEquals(beforeCtrlZoom + 5, beforeMetaZoom)
                scene.sendPointerEvent(
                    PointerEventType.Scroll, anchor, scrollDelta = Offset(0f, -1f), timeMillis = 1_100L,
                    keyboardModifiers = PointerKeyboardModifiers(isMetaPressed = true),
                )
                flingTime.advanceUntilIdle()
                assertEquals(beforeMetaZoom, intents.size)
            }
        }

    private fun DesktopComposeUiTest.mountViewport(flingTime: TestScope? = null): List<Intent> {
        val intents = mutableListOf<Intent>()
        setContent {
            val scope = rememberCoroutineScope()
            val fling = remember(scope, flingTime) {
                val onPan: (Offset) -> Unit = { intents += Intent.PanBy(it) }
                flingTime?.testPanFling(onPan) ?: PanFling(scope, onPan)
            }
            Box(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val parentZoom = when (event.type) {
                                    PointerEventType.ScaleStart, PointerEventType.ScaleChange -> true
                                    PointerEventType.Scroll -> event.keyboardModifiers.let {
                                        it.isCtrlPressed || it.isMetaPressed
                                    }
                                    else -> false
                                }
                                if (parentZoom) event.changes.filter { it.position.x > 100f }.forEach { it.consume() }
                            }
                        }
                    },
            ) {
                Box(Modifier.fillMaxSize().viewportPointerGestures(fling) { intents += it })
            }
        }
        return intents
    }

    private fun DesktopComposeUiTest.wheelBurst(anchor: Offset, startMillis: Long) {
        repeat(5) { index ->
            scene.sendPointerEvent(
                PointerEventType.Scroll, anchor, scrollDelta = Offset(0f, -2.5f),
                timeMillis = startMillis + index * 16L,
            )
        }
    }

    private fun DesktopComposeUiTest.pinch(anchor: Offset, factor: Float) {
        scene.sendPointerEvent(PointerEventType.ScaleStart, anchor)
        scene.sendPointerEvent(PointerEventType.ScaleChange, anchor, scaleGestureFactor = factor)
        scene.sendPointerEvent(PointerEventType.ScaleEnd, anchor)
    }
}
