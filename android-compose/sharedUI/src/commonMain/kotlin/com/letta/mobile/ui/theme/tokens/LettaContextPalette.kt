package com.letta.mobile.ui.theme.tokens

import androidx.compose.runtime.Immutable
import com.letta.mobile.data.context.ContextWindowSegmentKind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/**
 * One colour per section of the context-window breakdown (its bar and legend), distinguishable side by
 * side. The M3 scheme has too few accents for ten sections, so these are fixed hues, one set per
 * theme: each reads at 3:1 or more against every surface of its theme (down to the popover's
 * surfaceContainer), as a graphic must. [Dark] is the
 * original desktop set (DesktopComposerContextUsage); [Light] deepens the same hues until they clear
 * a light surface.
 */
@Immutable
internal class LettaContextPalette(private val colours: Map<ContextWindowSegmentKind, Color>) {
    /** This set's colour for [kind]; null for a kind that has no section colour (free space). */
    fun colourOf(kind: ContextWindowSegmentKind): Color? = colours[kind]

    /** Every section colour in this set, in segment order. */
    val all: List<Color> get() = colours.values.toList()

    companion object {
        val Light: LettaContextPalette = LettaContextPalette(
            mapOf(
                ContextWindowSegmentKind.System to Color(0xFFC0760E),
                ContextWindowSegmentKind.ToolDefinitions to Color(0xFF3D83FF),
                ContextWindowSegmentKind.ToolRules to Color(0xFF7C6CF0),
                ContextWindowSegmentKind.CoreMemory to Color(0xFF29986D),
                ContextWindowSegmentKind.MemoryFiles to Color(0xFF2793A6),
                ContextWindowSegmentKind.Directories to Color(0xFFA56AEE),
                ContextWindowSegmentKind.SummaryMemory to Color(0xFFDB55A4),
                ContextWindowSegmentKind.ExternalMemorySummary to Color(0xFFD9534F),
                ContextWindowSegmentKind.Messages to Color(0xFFE75924),
                ContextWindowSegmentKind.Unitemised to Color(0xFF7E889D),
            ),
        )

        val Dark: LettaContextPalette = LettaContextPalette(
            mapOf(
                ContextWindowSegmentKind.System to Color(0xFFF0A030),
                ContextWindowSegmentKind.ToolDefinitions to Color(0xFF4C8DFF),
                ContextWindowSegmentKind.ToolRules to Color(0xFF7C6CF0),
                ContextWindowSegmentKind.CoreMemory to Color(0xFF34C08A),
                ContextWindowSegmentKind.MemoryFiles to Color(0xFF2FB0C7),
                ContextWindowSegmentKind.Directories to Color(0xFFB07CF0),
                ContextWindowSegmentKind.SummaryMemory to Color(0xFFE06CB0),
                ContextWindowSegmentKind.ExternalMemorySummary to Color(0xFFD9534F),
                ContextWindowSegmentKind.Messages to Color(0xFFE8622F),
                ContextWindowSegmentKind.Unitemised to Color(0xFF8A93A6),
            ),
        )

        /** The set that reads on [surface]: [Light] on a light surface, [Dark] on a dark one. */
        fun forSurface(surface: Color): LettaContextPalette = if (surface.luminance() > LIGHT_SURFACE_LUMINANCE) Light else Dark

        private const val LIGHT_SURFACE_LUMINANCE = 0.5f
    }
}
