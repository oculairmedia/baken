package com.letta.mobile.ui.providers.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** One filled path of a brand logo, at [alpha] opacity. */
internal class BrandPath(val pathData: String, val alpha: Float = 1f)

/** The viewport every brand logo is drawn in. */
internal const val BRAND_VIEWPORT = 24f

/**
 * A provider logo ported from lobe-icons (MIT) or Simple Icons (CC0), see sharedUI/THIRD_PARTY_LICENSES;
 * scripts/brand/provider_icons.py generates every *Logo.kt here. Each is a monochrome 24×24 viewport
 * of filled paths, some at a lower opacity. The fill is black so an `Icon` tint recolours it while each
 * path keeps its alpha; [vector] is built on first use.
 */
internal class BrandLogo(
    val name: String,
    val paths: List<BrandPath>,
    val fillType: PathFillType = PathFillType.EvenOdd,
) {
    val vector: ImageVector by lazy {
        ImageVector.Builder(
            name = name,
            defaultWidth = BRAND_VIEWPORT.dp,
            defaultHeight = BRAND_VIEWPORT.dp,
            viewportWidth = BRAND_VIEWPORT,
            viewportHeight = BRAND_VIEWPORT,
        ).apply {
            paths.forEach { path ->
                addPath(
                    pathData = addPathNodes(path.pathData),
                    pathFillType = fillType,
                    fill = SolidColor(Color.Black),
                    fillAlpha = path.alpha,
                )
            }
        }.build()
    }
}
