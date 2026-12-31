package ca.oculair.baken.ui.chat.surface.composer

import ca.oculair.baken.ui.host.LocalPaneWindowClass
import ca.oculair.baken.ui.host.PaneWindowClass
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.context.ContextWindowUsage
import ca.oculair.baken.data.context.ContextWindowUsageState
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.voice.session.VoiceModeState
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatPermissionModeUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.voice.LocalVoiceMode
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LocalLettaHost
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import ca.oculair.baken.ui.theme.TouchComposerDimens
import ca.oculair.baken.ui.theme.shape.nestedCorner
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The bar, its filled controls and its attached strip are one family of corners: a control is as far from the bar's
 * side as from its foot, its corner is the bar's less that distance, and the text and the strip start on one line.
 * Measured on pixels: a control's touch target says nothing about where it is seen.
 */
@OptIn(ExperimentalTestApi::class)
class ChatBarCornerUiTest {
    private class Look(val name: String, val draft: String = "", val streams: Boolean = false, val focused: Boolean = true)

    private val looks = listOf(
        Look("open"),
        Look("draft", draft = "A draft"),
        Look("rest", focused = false),
        Look("stop", streams = true, focused = false),
    )

    @Test
    fun controlsSitEvenlyInTheCornerOnEveryHost() = everyLook { name, look ->
        val bar = bounds(barTag())
        val inset = TouchComposerDimens.controlInset.value
        if (look.streams || look.draft.isNotEmpty()) {
            val action = bounds(if (look.streams) ComposerTestTags.STOP else ComposerTestTags.SEND)
            assertEquals(inset, (bar.right - action.right) / SCALE, TOLERANCE, "$name: beside the last control")
            assertEquals(inset, (bar.bottom - action.bottom) / SCALE, TOLERANCE, "$name: below the last control")
            if (!look.focused) assertEquals(inset, (action.top - bar.top) / SCALE, TOLERANCE, "$name: above the last control")
        }
    }

    @Test
    fun theOpenTextStartsClearOfTheCornerOnEveryHost() {
        val starts = mutableListOf<Float>()
        everyLook { name, look ->
            if (!look.focused) return@everyLook
            val bar = bounds(barTag())
            val text = bounds(ComposerTestTags.INPUT)
            val left = (text.left - bar.left) / SCALE
            // What is seen of a line starts a quarter of its height below its box: the letters count, not the box.
            val letters = text.top + (text.bottom - text.top) / 4
            val gap = gapToCurve(left, (letters - bar.top) / SCALE)
            assertTrue(gap >= LettaDimens.Space.md.value - TOLERANCE, "$name: the text is $gap dp from the curve")
            assertEquals(TouchComposerDimens.contentLine.value, left, TOLERANCE, "$name: the text is on the content line")
            starts += left
        }
        assertEquals(starts.min(), starts.max(), TOLERANCE, "the text starts in the same place on every host")
    }

    /** With room the desktop's bar is its own rounded island; a small window's bar is the phone's, pixel for pixel. */
    @Test
    fun aSmallDesktopWindowHasThePhonesBar() {
        val images = mutableMapOf<String, IntArray>()
        everyLook { name, _ ->
            val image = onRoot().captureToImage().toAwtImage()
            images[name] = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        }
        for (look in looks) {
            val phone = images.getValue("phone ${look.name}")
            val small = images.getValue("desktop-small ${look.name}")
            val wide = images.getValue("desktop ${look.name}")
            assertTrue(phone.contentEquals(small), "${look.name}: a small window differs from the phone")
            assertTrue(!phone.contentEquals(wide), "${look.name}: the wide bar should float")
        }
    }

    /** One line down each side: a filled control's edge, a bare glyph and the text. */
    @Test
    fun filledControlsStandOnTheContentLine() {
        assertEquals(TouchComposerDimens.contentLine, TouchComposerDimens.controlInset)
        assertEquals(12.dp, nestedCorner(TouchComposerDimens.corner, TouchComposerDimens.controlInset))
    }

    @Test
    fun buttonClipOutlinesUseRoundedRectangles() {
        val size = Size(40f, 40f)
        val density = Density(1f)
        for (shape in listOf(TouchComposerDimens.controlShape, TouchComposerDimens.targetShape)) {
            val outline = shape.createOutline(size, LayoutDirection.Ltr, density)
            assertTrue(outline is Outline.Rounded, "Composer button clip must be rounded: $outline")
        }
    }

    private fun gapToCurve(left: Float, top: Float): Float {
        val radius = TouchComposerDimens.corner.value
        if (left >= radius || top >= radius) return minOf(left, top)
        return radius - sqrt((radius - left) * (radius - left) + (radius - top) * (radius - top))
    }

    private class Place(val name: String, val host: LettaHost, val window: PaneWindowClass)

    private val places = listOf(
        Place("desktop", LettaHost.Pointer, PaneWindowClass.Wide),
        Place("desktop-small", LettaHost.Pointer, PaneWindowClass.Compact),
        Place("phone", LettaHost.Touch, PaneWindowClass.Compact),
    )
    private var place = places.first()

    private fun barTag() = if (place.host == LettaHost.Touch) ComposerTestTags.TOUCH_BAR else ComposerTestTags.CARD

    private fun everyLook(check: ComposeUiTest.(String, Look) -> Unit) {
        for (at in places) for (look in looks) {
            place = at
            runDesktopComposeUiTest(width = 1120, height = 520) {
                show(look)
                if (look.focused) onNodeWithTag(ComposerTestTags.INPUT).requestFocus()
                waitForIdle()
                val file = File("build/reports/chat-bar/${at.name}-${look.name}.png")
                file.parentFile.mkdirs()
                ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
                check("${at.name} ${look.name}", look)
            }
        }
    }

    private fun ComposeUiTest.show(look: Look) = setContent {
        val voice = pinnedVoice(MutableStateFlow(VoiceModeState.Off))
        val composer = ChatComposerUiState(
            text = look.draft,
            canSend = look.draft.isNotEmpty(),
            permissionMode = ChatPermissionModeUiState(selected = AppServerPermissionMode.Unrestricted),
            contextUsage = NearlyFull.takeIf { look.streams },
        )
        CompositionLocalProvider(LocalDensity provides Density(SCALE)) {
            SharedMaterialTheme {
                CompositionLocalProvider(
                    LocalLettaHost provides place.host,
                    LocalPaneWindowClass provides place.window,
                    LocalVoiceMode provides voice,
                    LocalReducedMotion provides true,
                ) {
                    Box(Modifier.background(MaterialTheme.colorScheme.background).padding(16.dp).width(480.dp)) {
                        ChatComposerPanel(
                            ComposerInputs(
                                composer = composer,
                                actions = RecordingChatActions(),
                                uiState = ChatUiState(isStreaming = look.streams),
                                host = ChatSurfaceHost(openCanvas = {}),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun ComposeUiTest.bounds(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private companion object {
        const val SCALE = 2f
        const val TOLERANCE = 0.6f
        val NearlyFull = ContextWindowUsageState(usage = ContextWindowUsage.total(usedTokens = 98_000, windowTokens = 100_000))
    }
}
