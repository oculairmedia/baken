package io.ak1.drawbox

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import io.ak1.drawbox.domain.model.Intent
import io.ak1.drawbox.domain.model.State
import io.ak1.drawbox.presentation.PanFling
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DrawingPinchTest {
    @Test
    fun replacingPinchFingerRestartsBaseline() = runTest {
        val intents = mutableListOf<Intent>()
        val pinch = DrawingPinch(PanFling(this) {}, { State() }) { intents.add(it) }
        pinch.update(listOf(finger(1, 40f), finger(2, 90f), finger(3, 190f)))
        pinch.update(listOf(finger(1, 40f, pressed = false), finger(2, 90f), finger(3, 190f)))
        assertTrue(intents.isEmpty())

        pinch.update(listOf(finger(2, 100f), finger(3, 200f)))
        assertEquals(Intent.PanBy(Offset(10f, 0f)), intents.last())
    }

    private fun finger(id: Long, x: Float, pressed: Boolean = true) = PointerInputChange(
        id = PointerId(id),
        uptimeMillis = 20L,
        position = Offset(x, 60f),
        pressed = pressed,
        pressure = 1f,
        previousUptimeMillis = 10L,
        previousPosition = Offset(x, 60f),
        previousPressed = true,
        isInitiallyConsumed = false,
        type = PointerType.Touch,
    )
}
