package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarPlacement
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel
import ca.oculair.baken.ui.theme.TouchComposerDimens
import ca.oculair.baken.ui.theme.shape.CorneredShape
import ca.oculair.baken.ui.theme.shape.squircleCorners
import ca.oculair.baken.ui.theme.shape.squirclePath

/** The bar's squircle; on a flush host its foot squares off as the card travels to the page's bottom edge. */
@Composable
internal fun barShape(surface: BarSurface): Shape {
    val travel = LocalBarTravel.current
    val flush = barPlacement(null, false) == BarPlacement.Flush
    return remember(flush, travel, surface.placement) {
        object : CorneredShape {
            override fun corners(size: Size, density: Density): RoundRect {
                val page = travel?.invoke() ?: if (surface.placement == BarPlacement.Flush) 1f else 0f
                val head = with(density) { TouchComposerDimens.corner.toPx() }
                return squircleCorners(size, head, foot = if (flush) head * (1f - page) else head)
            }

            override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
                Outline.Generic(squirclePath(corners(size, density)))
        }
    }
}
