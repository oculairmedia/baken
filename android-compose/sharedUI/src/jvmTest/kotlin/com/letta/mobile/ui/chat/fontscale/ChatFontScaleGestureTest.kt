package com.letta.mobile.ui.chat.fontscale

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.chat.display.ChatFontScale
import com.letta.mobile.data.memory.graph.MemoryGraphZoomLimits
import com.letta.mobile.ui.canvas.WheelZoomRegions
import com.letta.mobile.ui.canvas.gestureEvent
import com.letta.mobile.ui.memory.MemoryGraphViewportState
import com.letta.mobile.ui.memory.handleGraphViewportGesture
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatFontScaleGestureTest {
    private val zoomRegions = WheelZoomRegions()

    @Test
    fun tinyPinchStepsAccumulateAndStayWithinFontScaleLimits() {
        val first = gestureEvent(PointerEventType.ScaleChange, scale = 1.003f)
        val second = gestureEvent(PointerEventType.ScaleChange, scale = 1.003f)
        val large = gestureEvent(PointerEventType.ScaleChange, scale = 4f)

        val firstScale = assertNotNull(consumeChatFontZoom(first, 1f, zoomRegions))
        assertEquals(1f, ChatFontScale.snap(firstScale))
        val secondScale = assertNotNull(consumeChatFontZoom(second, firstScale, zoomRegions))
        assertEquals(1.01f, ChatFontScale.snap(secondScale))
        assertEquals(ChatFontScale.MAX, consumeChatFontZoom(large, secondScale, zoomRegions))
        assertTrue(first.changes.single().isConsumed)
    }

    @Test
    fun ctrlWheelStillScalesWhilePlainWheelAndPanPassThrough() {
        val wheel = gestureEvent(PointerEventType.Scroll, scroll = Offset(0f, -1f))
        val ctrlWheel = gestureEvent(
            PointerEventType.Scroll, scroll = Offset(0f, -1f),
            modifiers = PointerKeyboardModifiers(isCtrlPressed = true),
        )
        val pan = gestureEvent(PointerEventType.PanMove, pan = Offset(3f, 15f))

        assertNull(consumeChatFontZoom(wheel, 1f, zoomRegions))
        assertNull(consumeChatFontZoom(pan, 1f, zoomRegions))
        assertFalse(wheel.changes.single().isConsumed)
        assertFalse(pan.changes.single().isConsumed)
        assertEquals(1.1f, consumeChatFontZoom(ctrlWheel, 1f, zoomRegions))
        assertTrue(ctrlWheel.changes.single().isConsumed)
    }

    @OptIn(InternalComposeUiApi::class)
    @Test
    fun graphConsumesPinchInMainBeforeTheFontHostHandlesFinal() {
        val scale = mutableFloatStateOf(1f)
        val graph = MemoryGraphViewportState(MemoryGraphZoomLimits(0.15f, 4f, 1f), 0f, 0f)
        val frames = FrameRecomposer(Dispatchers.Unconfined)
        val scene = CanvasLayersComposeScene(frames, size = IntSize(200, 200))
        try {
            scene.setContent {
                Box(Modifier.fillMaxSize().chatFontZoomGestures(zoomRegions, scale)) {
                    Box(Modifier.size(80.dp).pointerInput(graph) {
                        awaitPointerEventScope {
                            while (true) graph.handleGraphViewportGesture(awaitPointerEvent())
                        }
                    })
                }
            }
            repeat(8) { frame ->
                frames.performFrame(frame * 16_000_000L)
                scene.measureAndLayout()
            }
            val graphPoint = Offset(30f, 35f)
            scene.sendPointerEvent(PointerEventType.ScaleStart, graphPoint)
            scene.sendPointerEvent(PointerEventType.ScaleChange, graphPoint, scaleGestureFactor = 1.25f)
            scene.sendPointerEvent(PointerEventType.ScaleEnd, graphPoint)
            assertEquals(1.25f, graph.viewport.scale)
            assertEquals(1f, scale.floatValue)

            val chatPoint = Offset(150f, 150f)
            scene.sendPointerEvent(PointerEventType.ScaleStart, chatPoint)
            scene.sendPointerEvent(PointerEventType.ScaleChange, chatPoint, scaleGestureFactor = 1.25f)
            scene.sendPointerEvent(PointerEventType.ScaleEnd, chatPoint)
            assertEquals(1.25f, graph.viewport.scale)
            assertEquals(1.25f, scale.floatValue)
        } finally {
            scene.close()
            frames.close()
        }
    }

    @Test
    fun localZoomSurfacesKeepTheirOwnPinches() {
        val handled = gestureEvent(PointerEventType.ScaleChange, scale = 1.25f)
        handled.changes.single().consume()
        assertNull(consumeChatFontZoom(handled, 1f, zoomRegions))

        zoomRegions.register { Rect(0f, 0f, 80f, 80f) }
        val insideBoard = gestureEvent(PointerEventType.ScaleChange, scale = 1.25f)
        assertNull(consumeChatFontZoom(insideBoard, 1f, zoomRegions))
        assertFalse(insideBoard.changes.single().isConsumed)
    }
}
