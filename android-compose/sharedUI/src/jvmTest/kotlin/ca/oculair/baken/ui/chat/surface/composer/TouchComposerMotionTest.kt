package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.ui.theme.TouchComposerDimens
import kotlin.test.Test
import kotlin.test.assertEquals
import androidx.compose.ui.unit.dp

/** letta-mobile-bglj6.1.19: the Touch composer's motion decisions. */
class TouchComposerMotionTest {
    @Test
    fun aPressedSheetRowRoundsAndLiftsAsTheLegacyRowDoes() {
        assertEquals(SheetRowLook(corner = 8.dp, elevation = 2.dp), sheetRowLook(pressed = false))
        assertEquals(SheetRowLook(corner = 12.dp, elevation = 4.dp), sheetRowLook(pressed = true))
        assertEquals(TouchComposerDimens.sheetItemCorner, sheetRowLook(pressed = false).corner)
    }
}
