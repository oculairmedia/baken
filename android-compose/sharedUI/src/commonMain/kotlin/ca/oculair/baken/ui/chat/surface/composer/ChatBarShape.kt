package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarPlacement
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import ca.oculair.baken.ui.chat.surface.composer.chatbar.LocalBarTravel

@Composable
internal fun barShape(surface: BarSurface, radius: Dp): Shape = barShape(surface) { radius }

@Composable
internal fun barShape(surface: BarSurface, corner: () -> Dp): Shape {
    val travel = LocalBarTravel.current
    val flush = barPlacement(null, false) == BarPlacement.Flush
    return remember(corner, flush, travel, surface.placement) {
        object : Shape {
            override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
                val page = travel?.invoke() ?: if (surface.placement == BarPlacement.Flush) 1f else 0f
                val radius = corner()
                val foot = if (flush) radius * (1f - page) else radius
                return RoundedCornerShape(radius, radius, foot, foot).createOutline(size, layoutDirection, density)
            }
        }
    }
}
