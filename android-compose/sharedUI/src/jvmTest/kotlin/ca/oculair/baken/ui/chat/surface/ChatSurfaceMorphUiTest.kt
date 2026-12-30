@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface

import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onAllNodesWithTag
import ca.oculair.baken.ui.chat.surface.composer.chatbar.ComposerAnchors
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.geometry.Rect
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import ca.oculair.baken.data.context.ContextWindowUsage
import ca.oculair.baken.data.context.ContextWindowUsageState
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatDockGeometry
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.session.ChatSurfaceModeReducer
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.surface.composer.ComposerTestTags
import ca.oculair.baken.ui.theme.ChatMotionTokens
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.collections.immutable.persistentListOf

/** Frames of 16 ms that cover the card opening. */
private const val OPENING_FRAMES = 45

/** letta-mobile-bglj6.1: the docked panel grows into the full page and back, without a jump. */
class ChatSurfaceMorphUiTest {
    private val ready = ChatUiState(
        conversationState = ConversationState.Ready("conv-1"),
        isLoadingMessages = false,
        agentName = "Meridian",
        messages = persistentListOf(
            UiMessage(id = "u1", role = "user", content = "Sketch a kitchen layout.", timestamp = "2026-09-30T18:02:00Z"),
        ),
    )

    private var direction = LayoutDirection.Ltr
    private var staged = false
    private var warning: ContextWindowUsageState? = null
    private val image = MessageContentPart.Image(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=", "image/png",
    )
    private val draft = "one\ntwo\nthree"

    private class Harness(initial: ChatSurfacePresentation) {
        var presentation by mutableStateOf(initial)
        var geometry by mutableStateOf(ChatDockGeometry(anchorX = 0.2f, anchorY = 0.6f, widthDp = 420f, heightDp = 300f))
        lateinit var port: ChatSurfaceUiTest.TestPort
        val intents = mutableListOf<ChatSurfaceIntent>()

        fun raise(intent: ChatSurfaceIntent) {
            intents += intent
            presentation = ChatSurfaceModeReducer.reduce(presentation, intent)
        }
    }

    private fun ComposeUiTest.show(
        initial: ChatSurfacePresentation = ChatSurfacePresentation.CanvasFirst,
        reducedMotion: Boolean = false,
        withCanvas: Boolean = true,
        phone: Boolean = false,
    ): Harness {
        val harness = Harness(initial)
        val composer = ChatComposerUiState(text = draft, canSend = true, contextUsage = warning)
        val port = ChatSurfaceUiTest.TestPort(ready, if (staged) composer.copy(attachments = persistentListOf(image)) else composer)
        harness.port = port
        setContent {
            ProvideLettaHost(if (phone) LettaHost.Touch else LettaHost.Pointer) {
            CompositionLocalProvider(LocalReducedMotion provides reducedMotion, LocalLayoutDirection provides direction) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().testTag(ROOT_TAG)) {
                        ChatSurface(
                            port = port,
                            presentation = harness.presentation,
                            onIntent = harness::raise,
                            host = ChatSurfaceHost(),
                            canvas = if (withCanvas) ({ _ -> Box(Modifier.fillMaxSize()) }) else null,
                            dockGeometry = harness.geometry,
                            onDockGeometryChange = { harness.geometry = it },
                        )
                    }
                }
            }
        }
        }
        waitForIdle()
        mainClock.autoAdvance = false
        return harness
    }

    @Test
    fun overlaySwipesReachBothDestinations() = runDesktopComposeUiTest(width = 390, height = 844) {
        val harness = show(phone = true)
        onNodeWithTag(TOUCH_HEAD_TAG).performClick()
        settle()
        val bar = onNodeWithTag(ComposerTestTags.TOUCH_BAR)
        bar.performTouchInput { swipeUp() }
        settle()
        assertEquals(ChatSurfaceIntent.Expand, harness.intents.last())
        bar.performTouchInput { swipeUp() }
        settle()
        assertEquals(ChatSurfaceIntent.OpenCanvas, harness.intents.last())
    }

    @Test
    fun foldingTheCardHidesTheLiveField() = runDesktopComposeUiTest(width = 390, height = 844) {
        show(phone = true)
        onNodeWithTag(TOUCH_HEAD_TAG).performClick()
        settle()
        onNodeWithTag(ComposerTestTags.DOCKED_INPUT).assertExists()
        onNodeWithTag(BUBBLE_COLLAPSE_TAG).performClick()
        settle()
        onNodeWithTag(ComposerTestTags.DOCKED_INPUT).assertDoesNotExist()
    }

    /** The card grows out of the head by a scale; the bar must grow with it and end inside it, not where it started. */
    @Test
    fun theBarStaysInsideTheCardWhileItOpens() = runDesktopComposeUiTest(width = 390, height = 844) {
        show(phone = true)
        mainClock.autoAdvance = false
        onNodeWithTag(TOUCH_HEAD_TAG).performClick()
        checkPopFrames(OPENING_FRAMES)
        checkOpenInsets()
        onNodeWithTag(BUBBLE_COLLAPSE_TAG).performClick()
        checkPopFrames(OPENING_FRAMES)
        onNodeWithTag(BUBBLE_CARD_TAG).assertDoesNotExist()
        onNodeWithTag(TOUCH_HEAD_TAG).performClick()
        checkPopFrames(5)
        // The control is still travelling with the card here, so a pointer press would land where it no longer is.
        onNodeWithTag(BUBBLE_COLLAPSE_TAG).performSemanticsAction(SemanticsActions.OnClick)
        checkPopFrames(3)
        onNodeWithTag(TOUCH_HEAD_TAG).performClick()
        checkPopFrames(OPENING_FRAMES)
        checkOpenInsets()
    }

    private fun ComposeUiTest.checkPopFrames(frames: Int) {
        var seen = false
        repeat(frames) {
            mainClock.advanceTimeBy(16)
            val card = onAllNodesWithTag(BUBBLE_CARD_TAG).fetchSemanticsNodes().firstOrNull() ?: return@repeat
            seen = true
            val rect = card.boundsInRoot
            val scale = rect.width / card.size.width
            checkInsets(rect, scale)
        }
        assertTrue(seen, "no pop frames sampled")
    }

    private fun ComposeUiTest.checkOpenInsets() {
        settle()
        val card = onNodeWithTag(BUBBLE_CARD_TAG).fetchSemanticsNode()
        assertEquals(card.size.width.toFloat(), card.boundsInRoot.width, 1f)
        checkInsets(card.boundsInRoot, 1f)
        val head = onNodeWithTag(TOUCH_HEAD_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(card.boundsInRoot.bottom <= head.top, "the card ${card.boundsInRoot} covers the head $head")
    }

    private fun ComposeUiTest.checkInsets(card: androidx.compose.ui.geometry.Rect, scale: Float) {
        val bar = onNodeWithTag(ComposerTestTags.TOUCH_BAR, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val inset = with(density) { LettaDimens.Space.md.roundToPx() } * scale
        assertEquals(card.left + inset, bar.left, 1f, "left at $scale")
        assertEquals(card.right - inset, bar.right, 1f, "right at $scale")
        assertEquals(card.bottom - inset, bar.bottom, 1f, "bottom at $scale")
    }

    @Test
    fun openingChatNeedsNoClockTickToPlaceItsField() {
        for (phone in listOf(true, false)) for (canvas in listOf(true, false)) {
            checkOpening(phone, canvas, ChatSurfacePresentation.ChatFirst)
            if (!phone || !canvas) checkOpening(phone, canvas, ChatSurfacePresentation.CanvasFirst)
        }
    }

    private fun checkOpening(phone: Boolean, canvas: Boolean, initial: ChatSurfacePresentation) = runComposeUiTest {
        mainClock.autoAdvance = false
        show(initial = initial, phone = phone, withCanvas = canvas)
        val field = onNode(hasTestTag(ComposerTestTags.INPUT) or hasTestTag(ComposerTestTags.DOCKED_INPUT))
        val surface = hasTestTag(ComposerTestTags.CARD) or hasTestTag(ComposerTestTags.DOCKED_BAR)
        val bar = onNode(surface or hasTestTag(ComposerTestTags.TOUCH_BAR))
        field.assertIsDisplayed()
        val first = bar.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        if (phone || canvas) {
            val anchor = onNode(hasTestTag("composer-page-anchor") or hasTestTag("composer-dock-anchor"))
            val stack = onNodeWithTag("composer-live-stack").fetchSemanticsNode().boundsInRoot
            assertEquals(anchor.fetchSemanticsNode().boundsInRoot.bottom, stack.bottom, 1f)
        }
        settle()
        field.assertIsDisplayed()
        assertEquals(first, bar.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun theFullChatPlacesItsBarWithoutAnyAnchor() {
        val foot = Rect(0f, 0f, 390f, 844f)
        val anchors = ComposerAnchors<Unit>()
        assertEquals(foot, anchors.target(root = null, progress = 1f, foot = foot))
        assertEquals(null, anchors.target(root = null, progress = 0f, foot = null), "a folded bubble keeps the bar away")
    }

    @Test
    fun pageReservesTheCurrentDraftHeight() = runComposeUiTest {
        val harness = show(initial = ChatSurfacePresentation.ChatFirst)
        val draftState = harness.port.composer as kotlinx.coroutines.flow.MutableStateFlow<ChatComposerUiState>
        for (next in listOf(draftState.value.copy(text = "one"), draftState.value.copy(text = "one\ntwo\nthree\nfour"),
            draftState.value.copy(attachments = persistentListOf(image)))) {
            draftState.value = next
            repeat(20) {
                mainClock.advanceTimeBy(16)
                val reserved = onNodeWithTag("composer-page-anchor").fetchSemanticsNode().boundsInRoot
                val bar = onNodeWithTag("composer-live-stack").fetchSemanticsNode().boundsInRoot
                assertEquals(reserved.top, bar.top, 1f)
            }
        }
    }

    @Test
    fun warningArrivalKeepsTheSameField() = runComposeUiTest {
        warning = ContextWindowUsageState(usage = ContextWindowUsage.total(usedTokens = 95_000, windowTokens = 100_000))
        val harness = show()
        val field = onNode(hasTestTag(ComposerTestTags.INPUT) or hasTestTag(ComposerTestTags.DOCKED_INPUT))
        val id = field.fetchSemanticsNode().id
        harness.raise(ChatSurfaceIntent.Expand)
        halfway()
        val mid = onNodeWithTag(ComposerTestTags.CONTEXT_WARNING).fetchSemanticsNode().boundsInRoot.height
        settle()
        val end = onNodeWithTag(ComposerTestTags.CONTEXT_WARNING).fetchSemanticsNode().boundsInRoot.height
        assertTrue(mid > 0f && mid < end)
        assertEquals(id, field.fetchSemanticsNode().id)
    }

    @Test
    fun lateAnchorResumesWhereTheFieldWaited() {
        val track = ca.oculair.baken.ui.chat.surface.composer.chatbar.ComposerTrack()
        val dock = Rect(20f, 20f, 80f, 80f)
        val page = Rect(0f, 0f, 100f, 100f)
        assertEquals(dock, track.place(dock, null, 0f))
        assertEquals(dock, track.place(dock, null, 0.6f))
        assertEquals(dock, track.place(dock, page, 0.6f))
        assertEquals(10f, track.place(dock, page, 0.8f)?.left ?: -1f, 0.001f)
        assertEquals(page, track.place(null, page, 1f))
        assertEquals(page, track.place(null, page, 0.3f))
        assertEquals(page, track.place(dock, page, 0.3f))
        assertEquals(dock, track.place(dock, null, 0f))
    }

    @Test
    fun stagedImageTravelsInRtl() = runDesktopComposeUiTest(width = 1200, height = 800) {
        staged = true
        direction = LayoutDirection.Rtl
        measureTravel(phone = false)
    }

    @Test
    fun fieldCanTakeFocusHalfway() = runDesktopComposeUiTest(width = 1200, height = 800) {
        val harness = show()
        harness.raise(ChatSurfaceIntent.Expand)
        halfway()
        val field = onNode(hasTestTag(ComposerTestTags.INPUT) or hasTestTag(ComposerTestTags.DOCKED_INPUT))
        val id = field.performClick().fetchSemanticsNode().id
        settle()
        assertEquals(id, field.assertIsFocused().fetchSemanticsNode().id)
    }

    @Test
    fun oneFieldAcrossTravelAndReversal() = runDesktopComposeUiTest(width = 1200, height = 800) {
        measureTravel(phone = false)
    }

    @Test
    fun phoneCardKeepsOneField() = runDesktopComposeUiTest(width = 390, height = 844) {
        measureTravel(phone = true)
    }

    /** Held sideways the screen is wider than the chat column, and the bar still runs from edge to edge. */
    @Test
    fun sidewaysPhoneKeepsOneFieldAndTheFullWidth() = runDesktopComposeUiTest(width = 844, height = 390) {
        measureTravel(phone = true)
    }

    /** A short window also crosses the draft-height threshold below the desktop column cap. */
    @Test
    fun shortTouchWindowKeepsOneFieldBelowTheColumnCap() = runDesktopComposeUiTest(width = 700, height = 390) {
        measureTravel(phone = true)
    }

    @Test
    fun sidewaysPhoneBarSpansTheFullChat() = runDesktopComposeUiTest(width = 844, height = 390) {
        show(initial = ChatSurfacePresentation.ChatFirst, phone = true)
        settle()
        val bar = onNodeWithTag(ComposerTestTags.TOUCH_BAR).fetchSemanticsNode().boundsInRoot
        assertEquals(0f, bar.left, 1f)
        assertEquals(844f, bar.right, 1f)
    }

    private fun ComposeUiTest.measureTravel(phone: Boolean) {
        val harness = show(phone = phone)
        if (phone) {
            onNodeWithTag(TOUCH_HEAD_TAG).performClick()
            settle()
        }
        val field = onNode(hasTestTag(ComposerTestTags.INPUT) or hasTestTag(ComposerTestTags.DOCKED_INPUT))
        field.requestFocus().performTextInputSelection(TextRange(5))
        settle()
        val id = field.fetchSemanticsNode().id
        val frames = ChatMotionTokens.SurfaceMorph.MILLIS / 16 + 4
        var fullDistances: List<Float>? = null
        fun sample(intent: ChatSurfaceIntent, count: Int) {
            val samples = mutableListOf(barParts())
            harness.raise(intent)
            repeat(count) {
                mainClock.advanceTimeBy(16)
                val node = field.assertIsFocused().fetchSemanticsNode()
                assertEquals(id, node.id)
                assertEquals(TextRange(5), node.config[SemanticsProperties.TextSelectionRange])
                assertEquals(draft, node.config[SemanticsProperties.EditableText].text)
                if (staged) onNodeWithTag(ComposerTestTags.ATTACHMENTS).assertExists()
                samples.add(barParts())
            }
            fullDistances = checkTravel("phone=$phone $intent frames=$count", samples, fullDistances)
        }
        sample(ChatSurfaceIntent.Expand, frames)
        sample(ChatSurfaceIntent.Collapse, frames)
        for (turn in listOf(0.3f, 0.7f)) {
            sample(ChatSurfaceIntent.Expand, (frames * turn).toInt())
            sample(ChatSurfaceIntent.Collapse, frames)
        }
    }

    private fun ComposeUiTest.barParts(): List<Rect> {
        val bar = hasTestTag(ComposerTestTags.CARD) or hasTestTag(ComposerTestTags.DOCKED_BAR) or hasTestTag(ComposerTestTags.TOUCH_BAR)
        val field = hasTestTag(ComposerTestTags.INPUT) or hasTestTag(ComposerTestTags.DOCKED_INPUT)
        return listOf(bar, field, hasTestTag("composer-leading"), hasTestTag(ComposerTestTags.TOUCH_PLUS),
            hasTestTag(ComposerTestTags.SEND_SLOT)).map { onNode(it).fetchSemanticsNode().boundsInRoot }
    }

    private fun checkTravel(label: String, samples: List<List<Rect>>, reference: List<Float>?): List<Float> {
        val edges = samples.map { parts -> parts.flatMap { listOf(it.left, it.top, it.right, it.bottom) } }
        val steps = edges.zipWithNext { before, after -> before.zip(after) { a, b -> b - a } }
        val distances = edges.first().zip(edges.last()) { a, b -> b - a }
        val largest = steps.map { row -> row.maxOf { abs(it) } }
        println("$label distance=${distances.maxOf { abs(it) }} largest=${largest.max()} frame=${largest.indexOf(largest.max()) + 1}")
        val range = reference ?: distances
        for ((i, distance) in distances.withIndex()) {
            val limit = 2f + abs(range[i]) * steepestStep() * 1.5f
            assertTrue(steps.all { abs(it[i]) <= limit }, "$label edge=$i limit=$limit: ${steps.map { it[i] }}")
            val direction = if (distance < 0) -1 else 1
            assertTrue(steps.all { it[i] * direction >= -2f }, "$label edge=$i reversed: ${steps.map { it[i] }}")
        }
        return range
    }

    private fun steepestStep(): Float {
        val easing = ChatMotionTokens.SurfaceMorph.easing
        val duration = ChatMotionTokens.SurfaceMorph.MILLIS.toFloat()
        return (0..duration.toInt() - 16).maxOf { easing.transform((it + 16) / duration) - easing.transform(it / duration) }
    }

    private fun ComposeUiTest.settle() {
        mainClock.advanceTimeBy(ChatMotionTokens.SurfaceMorph.MILLIS.toLong() + SETTLE_SLACK_MILLIS)
    }

    private fun ComposeUiTest.halfway() {
        mainClock.advanceTimeBy(ChatMotionTokens.SurfaceMorph.MILLIS.toLong() / 2)
    }

    private fun ComposeUiTest.morphBounds(): DpRect = onNodeWithTag(SURFACE_MORPH_TAG).getBoundsInRoot()

    private fun assertStrictlyBetween(mid: DpRect, from: DpRect, to: DpRect) {
        assertTrue(mid.width > from.width && mid.width < to.width, "width: $from -> $mid -> $to")
        assertTrue(mid.height > from.height && mid.height < to.height, "height: $from -> $mid -> $to")
        assertTrue(mid.left < from.left && mid.left > to.left, "left: $from -> $mid -> $to")
        assertTrue(mid.top < from.top && mid.top > to.top, "top: $from -> $mid -> $to")
    }

    @Test
    fun expandingMorphsThePanelIntoTheFullPage() = runComposeUiTest {
        show()
        val panel = onNodeWithTag(DOCK_PANEL_TAG).getBoundsInRoot()
        val full = onNodeWithTag(ROOT_TAG).getBoundsInRoot()
        onNodeWithTag(ComposerTestTags.EXPAND).performClick()
        halfway()
        assertStrictlyBetween(morphBounds(), panel, full)
        settle()
        onNodeWithTag(SURFACE_MORPH_TAG).assertDoesNotExist()
        onNodeWithTag(DOCK_PANEL_TAG).assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.CARD).assertExists()
    }

    @Test
    fun collapsingLandsBackAtTheSavedGeometry() = runComposeUiTest {
        val harness = show()
        val panel = onNodeWithTag(DOCK_PANEL_TAG).getBoundsInRoot()
        val full = onNodeWithTag(ROOT_TAG).getBoundsInRoot()
        harness.raise(ChatSurfaceIntent.Expand)
        settle()
        onNodeWithTag(ComposerTestTags.SHOW_CANVAS).performClick()
        halfway()
        assertStrictlyBetween(morphBounds(), panel, full)
        settle()
        onNodeWithTag(SURFACE_MORPH_TAG).assertDoesNotExist()
        assertEquals(panel, onNodeWithTag(DOCK_PANEL_TAG).getBoundsInRoot())
        assertEquals(listOf(ChatSurfaceIntent.Expand, ChatSurfaceIntent.OpenCanvas), harness.intents)
    }

    @Test
    fun togglingMidWayReversesFromWhereItIs() = runComposeUiTest {
        val harness = show()
        val panel = onNodeWithTag(DOCK_PANEL_TAG).getBoundsInRoot()
        val full = onNodeWithTag(ROOT_TAG).getBoundsInRoot()
        harness.raise(ChatSurfaceIntent.Expand)
        halfway()
        val turn = morphBounds()
        harness.raise(ChatSurfaceIntent.Collapse)
        mainClock.advanceTimeBy(FEW_FRAMES_MILLIS)
        val turning = morphBounds()
        mainClock.advanceTimeBy(FEW_FRAMES_MILLIS)
        val back = morphBounds()
        // No jump at the turn: it carries on from where it was, then heads back.
        val travel = full.width - panel.width
        assertTrue(abs((turning.width - turn.width).value) < travel.value / 4, "continuous: $turn -> $turning")
        assertTrue(back.width < turning.width && back.width > panel.width, "reverses: $turning -> $back")
        settle()
        assertEquals(panel, onNodeWithTag(DOCK_PANEL_TAG).getBoundsInRoot())
    }

    @Test
    fun reducedMotionSwapsInstantly() = runComposeUiTest {
        val harness = show(reducedMotion = true)
        harness.raise(ChatSurfaceIntent.Expand)
        mainClock.advanceTimeByFrame()
        onNodeWithTag(SURFACE_MORPH_TAG).assertDoesNotExist()
        onNodeWithTag(ComposerTestTags.CARD).assertExists()
        harness.raise(ChatSurfaceIntent.Collapse)
        mainClock.advanceTimeByFrame()
        onNodeWithTag(SURFACE_MORPH_TAG).assertDoesNotExist()
        onNodeWithTag(DOCK_PANEL_TAG).assertExists()
    }

    @Test
    fun showCanvasRaisesOpenCanvasFromTheFullPage() = runComposeUiTest {
        val harness = show(initial = ChatSurfacePresentation.ChatFirst)
        onNodeWithTag(ComposerTestTags.SHOW_CANVAS).performClick()
        assertEquals(listOf<ChatSurfaceIntent>(ChatSurfaceIntent.OpenCanvas), harness.intents)
    }

    @Test
    fun showCanvasIsAbsentWithoutACanvas() = runComposeUiTest {
        show(initial = ChatSurfacePresentation.ChatFirst, withCanvas = false)
        onNodeWithTag(ComposerTestTags.CARD).assertExists()
        onNodeWithTag(ComposerTestTags.SHOW_CANVAS).assertDoesNotExist()
    }

    private companion object {
        const val ROOT_TAG = "morph-root"
        const val SETTLE_SLACK_MILLIS = 100L
        const val FEW_FRAMES_MILLIS = 48L
    }
}
