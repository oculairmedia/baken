package com.letta.mobile.ui.providers.icons

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.PathParser
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every provider logo parses to the shape its source draws, checked on the parsed geometry (no render).
 * Upstream SVG path data packs arc flags and repeats commands implicitly; Compose's [PathParser] drops an
 * implicitly repeated arc whose flags are packed, which drew Cerebras, MiniMax, Qwen and Ant Ling garbled.
 * The generator writes one explicit command per segment, so each command letter must yield one node.
 */
class ProviderIconGeometryTest {
    @Test
    fun everyPathParsesToOneNodePerCommand() {
        ProviderBrand.entries.forEach { brand ->
            brand.source.paths.forEachIndexed { index, path ->
                val commands = path.pathData.count { it.isLetter() && it != 'e' && it != 'E' }
                val nodes = PathParser().parsePathString(path.pathData).toNodes()
                assertEquals(commands, nodes.size, "${brand.name} path $index lost segments in parsing")
            }
        }
    }

    @Test
    fun everyLogoSitsInsideItsViewportAndFillsMostOfIt() {
        ProviderBrand.entries.forEach { brand ->
            val points = brand.source.paths.flatMap { endpoints(PathParser().parsePathString(it.pathData).toNodes()) }
            val minX = points.minOf { it.x }
            val maxX = points.maxOf { it.x }
            val minY = points.minOf { it.y }
            val maxY = points.maxOf { it.y }
            val edge = -TOLERANCE..BRAND_VIEWPORT + TOLERANCE
            val inside = minX in edge && maxX in edge && minY in edge && maxY in edge
            assertTrue(inside, "${brand.name} leaves the viewport: x $minX..$maxX, y $minY..$maxY")
            assertTrue(max(maxX - minX, maxY - minY) >= BRAND_VIEWPORT / 2, "${brand.name} collapsed: x $minX..$maxX, y $minY..$maxY")
        }
    }

    @Test
    fun everyLogoBuildsAtTheBrandViewport() {
        ProviderBrand.entries.forEach { brand ->
            val logo = brand.logo
            assertEquals(brand.source.paths.size, logo.root.size, brand.name)
            assertEquals(BRAND_VIEWPORT, logo.viewportWidth, brand.name)
            assertEquals(BRAND_VIEWPORT, logo.viewportHeight, brand.name)
        }
    }

    /** The absolute end point of every node, a close returning to its subpath's start. */
    @Suppress("CyclomaticComplexMethod")
    private fun endpoints(nodes: List<PathNode>): List<Offset> {
        var current = Offset.Zero
        var start = Offset.Zero
        return nodes.map { node ->
            current = when (node) {
                is PathNode.MoveTo -> Offset(node.x, node.y).also { start = it }
                is PathNode.RelativeMoveTo -> (current + Offset(node.dx, node.dy)).also { start = it }
                is PathNode.LineTo -> Offset(node.x, node.y)
                is PathNode.RelativeLineTo -> current + Offset(node.dx, node.dy)
                is PathNode.HorizontalTo -> Offset(node.x, current.y)
                is PathNode.RelativeHorizontalTo -> Offset(current.x + node.dx, current.y)
                is PathNode.VerticalTo -> Offset(current.x, node.y)
                is PathNode.RelativeVerticalTo -> Offset(current.x, current.y + node.dy)
                is PathNode.CurveTo -> Offset(node.x3, node.y3)
                is PathNode.RelativeCurveTo -> current + Offset(node.dx3, node.dy3)
                is PathNode.ReflectiveCurveTo -> Offset(node.x2, node.y2)
                is PathNode.RelativeReflectiveCurveTo -> current + Offset(node.dx2, node.dy2)
                is PathNode.QuadTo -> Offset(node.x2, node.y2)
                is PathNode.RelativeQuadTo -> current + Offset(node.dx2, node.dy2)
                is PathNode.ReflectiveQuadTo -> Offset(node.x, node.y)
                is PathNode.RelativeReflectiveQuadTo -> current + Offset(node.dx, node.dy)
                is PathNode.ArcTo -> Offset(node.arcStartX, node.arcStartY)
                is PathNode.RelativeArcTo -> current + Offset(node.arcStartDx, node.arcStartDy)
                is PathNode.Close -> start
            }
            current
        }
    }

    private companion object {
        /** Rounding in the upstream data: a point may sit a hair past the edge. */
        const val TOLERANCE = 0.05f
    }
}
