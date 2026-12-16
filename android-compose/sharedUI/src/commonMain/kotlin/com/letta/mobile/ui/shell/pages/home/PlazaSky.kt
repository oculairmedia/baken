package com.letta.mobile.ui.shell.pages.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import com.letta.mobile.ui.theme.LettaDimens

/** Keep the selected theme's brightness without tinting the whole plaza. */
internal fun plazaBackground(base: Color): Color = base.copy(red = base.green, blue = base.green)

/** A little one-eyed sun by day, a crescent and a glint after dark. */
@Composable
internal fun PlazaSky(hour: Int) {
    val ink = MaterialTheme.colorScheme.primary
    val paper = plazaBackground(MaterialTheme.colorScheme.background)
    Canvas(Modifier.size(LettaDimens.Orb.lg)) {
        val unit = size.minDimension / 24f
        if (hour in 6 until 18) {
            repeat(8) { ray ->
                rotate(ray * 45f) {
                    drawLine(ink, center - Offset(0f, unit * 8), center - Offset(0f, unit * 10), unit * 2, StrokeCap.Round)
                }
            }
            drawCircle(ink, unit * 6)
            drawLine(paper, center - Offset(0f, unit), center + Offset(0f, unit), unit * 3, StrokeCap.Round)
        } else {
            drawCircle(ink, unit * 9)
            drawCircle(paper, unit * 8, center + Offset(unit * 4, -unit * 4))
            val star = center + Offset(unit * 5, -unit * 4)
            repeat(4) { arm ->
                rotate(arm * 90f, star) {
                    drawLine(ink, star, star + Offset(unit * 2, 0f), unit * 1.5f, StrokeCap.Round)
                }
            }
        }
    }
}
