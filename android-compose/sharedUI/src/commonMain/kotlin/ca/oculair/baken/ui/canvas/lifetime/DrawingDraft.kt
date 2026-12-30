package ca.oculair.baken.ui.canvas.lifetime

import androidx.compose.ui.graphics.Color
import io.ak1.drawbox.domain.model.Element

/** The drawing exactly as it is stored: the elements list itself, and the background. */
internal data class DrawingKey(val elements: List<Element>, val bgColor: Color, val followsTheme: Boolean)

internal data class DrawingBaseline(val json: String, val followsTheme: Boolean)
