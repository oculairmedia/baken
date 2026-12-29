package ca.oculair.baken.ui.components.tabs

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/** The open tab runs into the page below it on both sides, also at the strip's ends, where a list cuts its items off. */
@OptIn(ExperimentalTestApi::class)
class LettaTabFilletRenderTest {
    private val tabs = listOf("a", "b", "c").map { LettaTab(it, "Tab $it", "Agent") }

    @Test
    fun theOpenTabCurvesIntoThePageOnBothSides() {
        for (open in tabs) runDesktopComposeUiTest(width = 900, height = 90) {
            setContent {
                SharedMaterialTheme {
                    Column(Modifier.fillMaxSize().background(PAGE)) {
                        Box(Modifier.fillMaxWidth().height(40.dp).background(CHROME)) {
                            LettaTabStrip(tabs = tabs, activeKey = open.key, actions = LettaTabStripActions(onNew = {}))
                        }
                    }
                }
            }
            waitForIdle()
            val image = onRoot().captureToImage()
            val file = File("build/reports/tab-fillet/${open.key}.png")
            file.parentFile.mkdirs()
            ImageIO.write(image.toAwtImage(), "png", file)
            val pixels = image.toPixelMap()
            val tab = onNodeWithTag(LettaTabStripTags.tab(open.key), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val foot = tab.bottom.toInt() - 1
            val radius = LettaDimens.Radius.sm.value.toInt()
            for ((side, x) in listOf("left" to tab.left.toInt() - 2, "right" to tab.right.toInt() + 1)) {
                assertTrue(!pixels[x, foot].near(CHROME), "${open.key}: no fillet at the tab's $side foot")
                assertTrue(pixels[x, foot - radius - 2].near(CHROME), "${open.key}: the $side fillet reaches too far up")
            }
        }
    }

    private fun Color.near(other: Color): Boolean = abs(red - other.red) + abs(green - other.green) + abs(blue - other.blue) < 0.05f

    private companion object {
        val CHROME = Color.Magenta
        val PAGE = Color.Cyan
    }
}
