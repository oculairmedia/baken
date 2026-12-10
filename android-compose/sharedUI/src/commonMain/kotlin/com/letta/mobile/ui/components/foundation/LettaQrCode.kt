package com.letta.mobile.ui.components.foundation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color

/**
 * A QR code: the [size] by [size] grid whose dark modules [isDark] names, drawn black on white with
 * a quiet zone, as a square across the width it is given. Scanners need the fixed contrast, so it
 * deliberately ignores the theme. [dimmed] greys it out (an expired code) so it can no longer be
 * scanned by accident.
 */
@Composable
fun LettaQrCode(size: Int, isDark: (row: Int, col: Int) -> Boolean, modifier: Modifier = Modifier, dimmed: Boolean = false) {
    val ink = if (dimmed) Color.LightGray else Color.Black
    Canvas(modifier = modifier.fillMaxWidth().aspectRatio(1f)) {
        val total = size + QUIET_ZONE_MODULES * 2
        val side = this.size.minDimension
        val cell = side / total
        drawRect(color = Color.White, size = Size(side, side))
        for (row in 0 until size) {
            for (col in 0 until size) {
                if (!isDark(row, col)) continue
                drawRect(
                    color = ink,
                    topLeft = Offset((col + QUIET_ZONE_MODULES) * cell, (row + QUIET_ZONE_MODULES) * cell),
                    size = Size(cell, cell),
                )
            }
        }
    }
}

private const val QUIET_ZONE_MODULES = 4
