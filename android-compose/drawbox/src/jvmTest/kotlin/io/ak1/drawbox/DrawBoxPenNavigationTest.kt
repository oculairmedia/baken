package io.ak1.drawbox

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.domain.model.Mode
import io.ak1.drawbox.domain.model.State
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(InternalComposeUiApi::class, ExperimentalTestApi::class)
class DrawBoxPenNavigationTest {
    @Test
    fun restingFingersDoNotNavigateDuringEraserStroke() = runDesktopComposeUiTest(width = 800, height = 600) {
        val intents = mutableListOf<Intent>()
        val state = State(mode = Mode.ERASER)
        setContent { DrawBox(state, { intents.add(it) }) }
        waitForIdle()
        val pointers = mutableMapOf<Long, ComposeScenePointer>()
        var time = 1000L
        fun send(id: Long, event: PointerEventType, point: Offset) {
            val type = if (id == 1L) PointerType.Eraser else PointerType.Touch
            val down = event != PointerEventType.Release
            pointers[id] = ComposeScenePointer(PointerId(id), point, down, type)
            time += 16L
            val buttons = PointerButtons(isPrimaryPressed = down || pointers.size > 1)
            scene.sendPointerEvent(event, pointers.values.toList(), buttons, timeMillis = time)
            if (!down) pointers.remove(id)
        }
        send(1, PointerEventType.Press, Offset(120f, 120f))
        send(1, PointerEventType.Move, Offset(160f, 120f))
        send(2, PointerEventType.Press, Offset(300f, 300f))
        send(3, PointerEventType.Press, Offset(400f, 300f))
        send(3, PointerEventType.Move, Offset(460f, 320f))
        val before = intents.count { it is Intent.EraseAt }
        send(1, PointerEventType.Move, Offset(200f, 120f))
        assertTrue(intents.count { it is Intent.EraseAt } > before)
        assertTrue(intents.none { it is Intent.PanBy || it is Intent.ZoomBy })
        send(1, PointerEventType.Release, Offset(200f, 120f))
        send(2, PointerEventType.Release, Offset(300f, 300f))
        send(3, PointerEventType.Release, Offset(460f, 320f))
    }
}
