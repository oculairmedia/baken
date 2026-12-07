@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.mascot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.letta.mobile.avatar.core.model.MascotIdentity
import com.letta.mobile.avatar.core.model.MascotPalette
import com.letta.mobile.avatar.core.model.MascotShape
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The picker's rotation slider: a step is 15 degrees, a value between steps snaps to the nearest one,
 * the label and the slider report the same turn, and a release writes the identity once. The picker is
 * also rendered, dark and light, into build/mascot-picker-snapshots for review.
 */
class MascotPickerRotationUiTest {
    private fun picker(
        start: Int,
        written: MutableList<MascotIdentity>,
        dark: Boolean = true,
        width: Int = 360,
        fontScale: Float = 1f,
        body: ComposeUiTest.() -> Unit,
    ) =
        runDesktopComposeUiTest(width = width, height = 640) {
            setContent {
                SharedMaterialTheme(darkTheme = dark) {
                    var identity by remember {
                        mutableStateOf(MascotIdentity(MascotShape.CLOUD, MascotPalette.TEAL, rotationDegrees = start))
                    }
                    val frame = Modifier.background(MaterialTheme.colorScheme.surface).width(width.dp)
                    Box(frame.padding(LettaDimens.Space.lg)) {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                            MascotPicker(identity, onChange = { identity = it; written += it })
                        }
                    }
                }
            }
            waitForIdle()
            body()
        }

    private fun ComposeUiTest.rotationInfo() =
        onNodeWithContentDescription("rotation").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]

    private fun ComposeUiTest.setRotation(degrees: Float) {
        onNodeWithContentDescription("rotation").performSemanticsAction(SemanticsActions.SetProgress) { it(degrees) }
        waitForIdle()
    }

    @Test
    fun theSliderReportsTheCurrentTurnAndItsRange() {
        picker(start = 90, written = mutableListOf()) {
            val range = rotationInfo()
            assertEquals(90f, range.current)
            assertEquals(0f..345f, range.range)
            assertEquals(22, range.steps)
            onNodeWithText("Rotation 90°").assertExists()
        }
    }

    @Test
    fun aValueBetweenStepsSnapsToTheNearestFifteenDegrees() {
        val written = mutableListOf<MascotIdentity>()
        picker(start = 0, written = written) {
            setRotation(100f)
            assertEquals(105, written.single().rotationDegrees)
            assertEquals(105f, rotationInfo().current, absoluteTolerance = 0.01f)
            onNodeWithText("Rotation 105°").assertExists()
            assertTrue(written.all { it.rotationDegrees % MASCOT_ROTATION_STEP == 0 })
        }
    }

    @Test
    fun theTurnIsWrittenOncePerRelease() {
        val written = mutableListOf<MascotIdentity>()
        picker(start = 30, written = written) {
            setRotation(30f)
            assertTrue(written.isEmpty(), "releasing on the current turn must not write")
            setRotation(300f)
            assertEquals(listOf(300), written.map { it.rotationDegrees })
        }
    }

    @Test
    fun choicesStaySelectableAtNarrowWidthAndLargeText() {
        val written = mutableListOf<MascotIdentity>()
        picker(start = 90, written = written, width = 320, fontScale = 2f) {
            onNodeWithContentDescription("cloud").assertIsSelected()
            onNodeWithContentDescription("rounded square").performClick().assertIsSelected()
            onNodeWithContentDescription("Blue").performClick().assertIsSelected()
            assertEquals(MascotIdentity(MascotShape.ROUNDED_SQUARE, MascotPalette.BLUE, rotationDegrees = 90), written.last())
            assertEquals(2, written.size)
        }
    }

    @Test
    fun rendersDarkAndLight() {
        for (width in listOf(320, 412)) for (dark in listOf(true, false)) {
            val fontScale = if (width == 320) 2f else 1f
            picker(start = 240, written = mutableListOf(), dark = dark, width = width, fontScale = fontScale) {
                val image = onRoot().captureToImage().toAwtImage()
                val name = "mascot-picker-$width-${if (dark) "dark" else "light"}.png"
                val out = File("build/mascot-picker-snapshots").apply { mkdirs() }.resolve(name)
                ImageIO.write(image, "png", out)
                assertTrue(out.length() > 0)
            }
        }
    }
}
