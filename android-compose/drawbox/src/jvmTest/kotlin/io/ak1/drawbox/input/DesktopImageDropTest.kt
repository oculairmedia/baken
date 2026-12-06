package io.ak1.drawbox.input

import androidx.compose.ui.geometry.Offset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopImageDropTest {
    @Test
    fun taoCoordinatesAreAlreadyInWindowPixels() {
        assertEquals(Offset(40f, 72f), Offset(40f, 72f).toWindowDropPixels(density = 1.5f, isTao = true))
    }

    @Test
    fun awtCoordinatesAreScaledFromLogicalUnits() {
        assertEquals(Offset(60f, 108f), Offset(40f, 72f).toWindowDropPixels(density = 1.5f, isTao = false))
    }

    @Test
    fun windowsFileOfferCanArriveAfterTheDragStarts() {
        assertTrue(acceptsTaoFileOffer(emptyList(), null, emptyList()))
        assertTrue(acceptsTaoFileOffer(listOf("C:/Pictures/board.png"), null, emptyList()))
    }

    @Test
    fun textAndLinkDragsRemainAvailableToOtherTargets() {
        assertFalse(acceptsTaoFileOffer(emptyList(), "caption", emptyList()))
        assertFalse(acceptsTaoFileOffer(emptyList(), null, listOf("https://example.test/board.png")))
    }
}
