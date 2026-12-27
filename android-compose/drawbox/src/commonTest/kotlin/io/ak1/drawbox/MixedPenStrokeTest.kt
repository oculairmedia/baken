package io.ak1.drawbox

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.domain.model.Mode
import io.ak1.drawbox.domain.model.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class MixedPenStrokeTest {
    @Test
    fun liftingNibDuringTemporaryPanEndsStroke() {
        var state = State(mode = Mode.PEN)
        val intents = mutableListOf<Intent>()
        val stroke = MixedPenStroke({ state }) { intents.add(it) }
        val finger = contact(2, PointerType.Touch, pressed = true, previousPressed = true)
        val down = contact(1, PointerType.Stylus, pressed = true, previousPressed = false)
        stroke.follow(listOf(down, finger), down, dragging = false)
        state = state.copy(tempPanActive = true)
        val up = contact(1, PointerType.Stylus, pressed = false, previousPressed = true)
        stroke.follow(listOf(up, finger), down, dragging = true)
        assertEquals(Intent.EndTransform, intents.last())

        state = state.copy(tempPanActive = false)
        intents.clear()
        val next = contact(3, PointerType.Stylus, pressed = true, previousPressed = false)
        stroke.follow(listOf(next, finger), next, dragging = false)
        assertIs<Intent.InsertNewPath>(intents.first())
    }

    private fun contact(id: Long, type: PointerType, pressed: Boolean, previousPressed: Boolean) = PointerInputChange(
        id = PointerId(id),
        uptimeMillis = 20L,
        position = Offset(40f, 60f),
        pressed = pressed,
        pressure = 1f,
        previousUptimeMillis = 10L,
        previousPosition = Offset(40f, 60f),
        previousPressed = previousPressed,
        isInitiallyConsumed = false,
        type = type,
    )
}
