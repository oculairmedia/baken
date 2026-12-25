@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.timeline

import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.media.UiMediaAttachment
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.surface.ChatSurfaceAppearance
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.timeline.rows.ChatRowTestTags
import ca.oculair.baken.ui.theme.ChatRowDimens
import ca.oculair.baken.ui.theme.ChatTimelineDimens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.collections.immutable.toPersistentList
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LocalLettaHost

/**
 * letta-mobile-bglj6.1: a prompt docked at the top of the phone's timeline shrinks its attached
 * image to a thumbnail, so it never eats the reply's room. The shrink follows the scroll one to one
 * (no jump, no animation to wait for), the prompt's row in the list keeps its full-size image, the
 * image grows back as the prompt scrolls home, and under reduced motion it snaps straight to the
 * thumbnail. The thumbnail still opens the viewer.
 */
class TimelineDockedPromptImageUiTest {
    private val longAnswer = (1..120).joinToString("\n\n") { "Paragraph $it of a long answer." }
    private val secondAnswer = (1..40).joinToString("\n\n") { "Line $it of the second answer." }
    private val image =UiMediaAttachment(base64 = "", mediaType = "image/png")
    private val messages = listOf(
        UiMessage(
            id = "q1",
            role = "user",
            content = "awesome but I am now seeing this on my elements client",
            timestamp = "2026-09-12T12:00:00Z",
            attachments = listOf(image),
        ),
        UiMessage(id = "a1", role = "assistant", content = longAnswer, timestamp = "2026-09-12T12:00:10Z"),
        UiMessage(id = "q2", role = "user", content = "Second question", timestamp = "2026-09-12T12:01:00Z"),
        // Long enough that the second prompt can scroll up and push the first one out.
        UiMessage(id = "a2", role = "assistant", content = secondAnswer, timestamp = "2026-09-12T12:01:10Z"),
    )
    private val state = ChatUiState(
        conversationState = ConversationState.Ready("c1"),
        isLoadingMessages = false,
        messages = messages.toPersistentList(),
    )

    private fun ComposeUiTest.show(listState: LazyListState, reducedMotion: Boolean = false) {
        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalLettaHost provides LettaHost(input = LettaInput.Touch),
                    LocalReducedMotion provides reducedMotion,
                ) {
                    Box(Modifier.size(width = 420.dp, height = 720.dp).background(MaterialTheme.colorScheme.background)) {
                        ChatTimeline(
                            state = state,
                            pagedTimeline = null,
                            actions = RecordingChatActions(),
                            capabilities = ChatSurfaceCapabilities.Default,
                            host = ChatSurfaceHost(),
                            appearance = ChatSurfaceAppearance(),
                            listState = listState,
                            topInset = TOP_INSET,
                        )
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000L) {
            onAllNodesWithText("Line 40", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        // Start at the oldest end: the first prompt rests in view, below the chrome, undocked. The
        // markdown lays out off the main thread, so settle there again once the first answer has.
        runOnIdle { listState.dispatchRawDelta(listState.layoutInfo.totalItemsCount * FAR_PX) }
        waitUntil(timeoutMillis = 5_000L) {
            onAllNodesWithText("Paragraph 120", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        runOnIdle { listState.dispatchRawDelta(listState.layoutInfo.totalItemsCount * FAR_PX) }
        waitForIdle()
    }

    private val inPinnedCopy = hasAnyAncestor(hasTestTag(ChatTimelineTags.PINNED_PROMPT))

    /** The pinned copy's image grid, in root px; null while nothing is pinned. */
    private fun ComposeUiTest.pinnedImage(): Rect? = onAllNodes(
        hasTestTag(ChatRowTestTags.IMAGE_GRID) and inPinnedCopy,
        useUnmergedTree = true,
    ).fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    /** The prompt row's own image grid in the list (hidden while the copy stands in for it). */
    private fun ComposeUiTest.rowImage(): Rect? = onAllNodes(
        hasTestTag(ChatRowTestTags.IMAGE_GRID) and !inPinnedCopy,
        useUnmergedTree = true,
    ).fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    /** The image height the reader sees: the docked copy's while pinned, else the row's. */
    private fun ComposeUiTest.shownImageHeight(): Float? = (pinnedImage() ?: rowImage())?.height

    private fun ComposeUiTest.px(dp: Dp): Float = with(density) { dp.toPx() }

    private fun ComposeUiTest.step(deltaPx: Float, trace: ((String) -> Unit)? = null) {
        runOnIdle {
            val consumed = listState.dispatchRawDelta(deltaPx)
            trace?.invoke("scroll requested=$deltaPx consumed=$consumed " +
                "first=${listState.firstVisibleItemIndex} offset=${listState.firstVisibleItemScrollOffset}")
        }
        waitForIdle()
    }

    private lateinit var listState: LazyListState

    /** Scrolls toward the newest, recording the shown image height per frame, until it holds at the cap. */
    private fun ComposeUiTest.dockFully(): List<Float> {
        val cap = px(ChatRowDimens.dockedPromptImageMaxHeight)
        val heights = mutableListOf<Float>()
        var held = 0
        var steps = 0
        while (held < HELD_STEPS && steps < MAX_STEPS) {
            steps++
            step(-STEP_PX)
            val height = shownImageHeight() ?: break
            heights += height
            if (pinnedImage() != null && height <= cap + TOLERANCE_PX) held++
        }
        assertTrue(held >= HELD_STEPS, "the docked image never held at the cap ($steps steps): ${heights.takeLast(5)}")
        return heights
    }

    @Test
    fun replyRemainsVisibleBesideThePinnedImagePrompt() = runComposeUiTest {
        listState = LazyListState()
        show(listState)
        dockFully()
        // Move several lines of the answer into the space alongside the docked bubble.
        step(-px(240.dp))
        val bubble = checkNotNull(pinnedBubble())
        val frame = onRoot().captureToImage().toAwtImage()
        val out = File("build/chat-surface-snapshots").apply { mkdirs() }
        ImageIO.write(frame, "png", out.resolve("reply-beside-pinned-prompt.png"))
        val left = px(16.dp).toInt()
        val xs = left until bubble.left.toInt() - BUBBLE_EDGE_PX.toInt()
        val ys = (bubble.top + px(ChatTimelineDimens.coveredEdgeGradeLength)).toInt() until bubble.bottom.toInt()
        val background = frame.getRGB(0, bubble.center.y.toInt())
        val ink = ys.sumOf { y -> xs.count { x -> !near(frame.getRGB(x, y), background) } }
        assertTrue(ink > 0, "The entire reply disappeared to the left of the pinned bubble $bubble")
        // Repeated paragraph starts give us the same glyphs beside and below the prompt.
        val middle = bubble.center.y.toInt()
        val sample = px(24.dp).toInt()
        fun contrast(rows: IntRange) = rows.maxOf { y ->
            xs.maxOf { x -> abs((frame.getRGB(x, y) and 255) - (background and 255)) }
        }
        val beside = contrast(middle - sample until middle + sample)
        val below = contrast(bubble.bottom.toInt() until bubble.bottom.toInt() + 2 * sample)
        val ratio = beside.toFloat() / below
        assertTrue(ratio in 0.50f..0.60f, "Expected softly tinted reply beside the prompt, contrast ratio=$ratio")
    }

    @Test
    fun theUndockedPromptKeepsItsFullSizeImage() = runComposeUiTest {
        listState = LazyListState()
        show(listState)
        val full = px(ChatRowDimens.imageSingleHeight)
        assertTrue(pinnedImage() == null, "nothing is docked at rest")
        val height = rowImage()?.height ?: error("the prompt's image is not on screen")
        assertTrue(abs(height - full) <= TOLERANCE_PX, "the undocked image is full size: $height vs $full")
    }

    @Test
    fun theDockedImageShrinksToTheCapWithoutAJump() = runComposeUiTest {
        listState = LazyListState()
        show(listState)
        val full = px(ChatRowDimens.imageSingleHeight)
        val cap = px(ChatRowDimens.dockedPromptImageMaxHeight)
        val heights = listOf(full) + dockFully()
        heights.zipWithNext().forEachIndexed { index, (last, next) ->
            assertTrue(next <= last + TOLERANCE_PX, "the image grew while docking: $last -> $next at frame $index")
            assertTrue(last - next <= STEP_PX + TOLERANCE_PX, "the image jumped: $last -> $next at frame $index")
        }
        // It really travelled through the in-between sizes rather than switching.
        assertTrue(heights.count { it < full - TOLERANCE_PX && it > cap + TOLERANCE_PX } > 2, "no in-between sizes: $heights")
        val docked = pinnedImage() ?: error("nothing docked")
        assertTrue(docked.height <= cap + TOLERANCE_PX, "the docked image is within the cap: ${docked.height} vs $cap")
        // Uniformly scaled: the thumbnail keeps the cell's aspect ratio, so it is narrow too.
        val row = rowImage() ?: error("the prompt's row left the screen")
        // (The row's bounds are clipped to the viewport at its top; its width is whole.)
        assertTrue(abs(docked.width / docked.height - row.width / full) < ASPECT_TOLERANCE, "aspect kept: $docked vs $row x $full")
    }

    @Test
    fun theImageGrowsBackAsThePromptScrollsHome() = runComposeUiTest {
        listState = LazyListState()
        show(listState)
        val full = px(ChatRowDimens.imageSingleHeight)
        dockFully()
        var previous = shownImageHeight() ?: error("nothing shown")
        var steps = 0
        while (steps < MAX_STEPS) {
            steps++
            step(STEP_PX)
            val height = shownImageHeight() ?: error("the prompt vanished")
            assertTrue(height >= previous - TOLERANCE_PX, "the image shrank while undocking: $previous -> $height")
            assertTrue(height - previous <= STEP_PX + TOLERANCE_PX, "the image jumped while undocking: $previous -> $height")
            previous = height
            if (abs(height - full) <= TOLERANCE_PX && pinnedImage() == null) break
        }
        assertTrue(abs(previous - full) <= TOLERANCE_PX, "the image is full size again at home: $previous vs $full")
    }

    @Test
    fun underReducedMotionTheDockedImageSnapsToTheCap() = runComposeUiTest {
        listState = LazyListState()
        show(listState, reducedMotion = true)
        val full = px(ChatRowDimens.imageSingleHeight)
        val cap = px(ChatRowDimens.dockedPromptImageMaxHeight)
        var docked = 0
        repeat(MAX_STEPS) {
            step(-STEP_PX)
            val height = shownImageHeight() ?: return@repeat
            val atAnEnd = abs(height - full) <= TOLERANCE_PX || height <= cap + TOLERANCE_PX
            assertTrue(atAnEnd, "an in-between size under reduced motion: $height (full $full, cap $cap)")
            if (pinnedImage() != null && height <= cap + TOLERANCE_PX) docked++
        }
        assertTrue(docked > 0, "the image never docked")
    }

    @Test
    fun tappingTheDockedThumbnailOpensTheViewer() = runComposeUiTest {
        listState = LazyListState()
        show(listState)
        dockFully()
        val thumbnail = hasClickAction() and hasAnyAncestor(hasTestTag(ChatRowTestTags.IMAGE_GRID) and inPinnedCopy)
        onAllNodes(thumbnail, useUnmergedTree = true)[0].performClick()
        waitUntil(timeoutMillis = 5_000L) {
            onAllNodes(hasContentDescription("Close image viewer"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** The docked copy lies over the list: a finger on it must move the conversation, as anywhere else in it. */
    @Test
    fun aSwipeOnTheDockedPromptScrollsTheConversation() = runComposeUiTest {
        listState = LazyListState()
        show(listState)
        dockFully()
        val drags = mutableListOf<Interaction>()
        val watching = CoroutineScope(Dispatchers.Unconfined).launch { listState.interactionSource.interactions.toList(drags) }
        val before = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        onNodeWithTag(ChatTimelineTags.PINNED_PROMPT).performTouchInput {
            swipe(start = center, end = center - Offset(0f, SWIPE_PX), durationMillis = 300)
        }
        waitForIdle()
        watching.cancel()
        val after = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        // The list is reversed: a finger going up reads on toward the newest, so the position falls.
        val towardNewest = compareValuesBy(after, before, { it.first }, { it.second }) < 0
        assertTrue(towardNewest, "a swipe up on the docked prompt reads on: $before -> $after")
        assertTrue(drags.any { it is DragInteraction.Start }, "the list reports the drag, so an empty chat bar can rest: $drags")
    }

    /** The pinned copy's bubble, in root px. */
    private fun ComposeUiTest.pinnedBubble(trace: ((String) -> Unit)? = null): Rect? {
        val node = onAllNodes(
            hasTestTag(ChatRowTestTags.USER_PROMPT) and inPinnedCopy,
            useUnmergedTree = true,
        ).fetchSemanticsNodes().firstOrNull()
        val bounds = node?.boundsInRoot
        trace?.invoke("pinned left=${bounds?.left} top=${bounds?.top} right=${bounds?.right} bottom=${bounds?.bottom} " +
            "position=${node?.positionInRoot} size=${node?.size} semanticsId=${node?.id} " +
            "text=${node?.config?.getOrNull(SemanticsProperties.Text)?.joinToString()?.take(100) ?: "unavailable (owner unknown)"}")
        return bounds
    }

    /** The second prompt's real row top in root px, excluding its sticky copy. */
    private fun ComposeUiTest.nextPromptTop(trace: ((String) -> Unit)? = null): Float {
        val nodes = onAllNodes(
            hasTestTag(ChatRowTestTags.USER_PROMPT) and !inPinnedCopy and
                hasAnyDescendant(hasText(messages[2].content)),
            useUnmergedTree = true,
        ).fetchSemanticsNodes()
        check(nodes.size == 1) { "expected one visible q2 row after semantic anchoring, found ${nodes.size}" }
        val top = nodes.single().boundsInRoot.top
        trace?.invoke("q2 row top=$top bounds=${nodes.single().boundsInRoot}")
        return top
    }

    /**
     * The coordinator's Pixel report: the docked prompt, pushed up by the next prompt, ran hard
     * under the status bar and the header's controls. It now dissolves past the visible top: none of
     * its bubble draws in the header band above the exit fade, while it still draws below the line.
     */
    @Test
    fun aPushedOutDockedPromptDissolvesIntoTheHeaderBand() = runComposeUiTest {
        assertPushedPromptDissolves()
    }

    @Test
    fun aPushedOutDockedPromptDissolvesAfterTheNextPromptOwnedTheDock() = runComposeUiTest {
        assertPushedPromptDissolves(forceHandoff = true)
    }

    private fun ComposeUiTest.assertPushedPromptDissolves(forceHandoff: Boolean = false) {
        listState = LazyListState()
        show(listState)
        // In root px, like the bubble bounds and the capture.
        val listTop = onNodeWithTag(ChatTimelineTags.LIST).fetchSemanticsNode().boundsInRoot.top
        val line = listTop + px(TOP_INSET)
        val gone = line - px(ChatTimelineDimens.stickyPromptExitFadeLength)
        dockFully()
        val held = pinnedBubble() ?: error("nothing docked")
        val bubbleColor = onRoot().captureToImage().toAwtImage()
            .getRGB((held.left + BUBBLE_EDGE_PX).toInt(), (held.top + held.height / 2).toInt())
        if (forceHandoff) {
            step(-FAR_PX)
            val owners = onAllNodes(hasText(messages[2].content) and inPinnedCopy, useUnmergedTree = true)
                .fetchSemanticsNodes()
            assertTrue(owners.size == 1, "the regression must first hand the dock to q2")
        }
        // Keep output bounded and attach it only to failures.
        val recent = ArrayDeque<String>()
        val trace: (String) -> Unit = { event ->
            if (recent.size == 24) recent.removeFirst()
            recent.addLast(event)
        }
        val summary = pushIntoHeaderBand(gone - PUSHED_PAST_PX, trace)
        val pushed = pinnedBubble(trace)
        val diagnostic = "$summary; held=$held line=$line gone=$gone target=${gone - PUSHED_PAST_PX}; " +
            "semanticsId is not prompt identity; recent events:\n${recent.joinToString("\n")}"
        if (pushed == null) error("the docked prompt left before it was pushed into the header band; $diagnostic")
        assertTrue(pushed.top < gone - PUSHED_PAST_PX && pushed.bottom > line, "pushed across the line: $pushed (line $line); $diagnostic")
        val image = onRoot().captureToImage().toAwtImage()
        val bubblePixels = { ys: IntRange ->
            val xs = (pushed.left.toInt() + 1) until (pushed.right.toInt() - 1)
            ys.sumOf { y -> xs.count { x -> near(image.getRGB(x, y), bubbleColor) } }
        }
        val inHeader = bubblePixels(maxOf(0, pushed.top.toInt()) until gone.toInt())
        assertTrue(inHeader == 0, "$inHeader px of the docked bubble drew in the header band above y=$gone")
        assertTrue(bubblePixels((line.toInt() + 1) until pushed.bottom.toInt()) > 0, "the docked bubble still draws below the line")
        val out = File("build/chat-surface-snapshots").apply { mkdirs() }.resolve("timeline-docked-prompt-pushed.png")
        ImageIO.write(image, "png", out)
    }

    /** Re-establishes q1 ownership from either dock owner, then pushes it above [targetTop]. */
    private fun ComposeUiTest.pushIntoHeaderBand(targetTop: Float, trace: (String) -> Unit): String {
        val list = onNodeWithTag(ChatTimelineTags.LIST)
        list.performScrollToNode(hasText(messages[2].content))
        waitForIdle()
        val viewport = list.fetchSemanticsNode().boundsInRoot
        // Use root-space semantics on both sides, not reverse-layout offsets with content padding.
        step(viewport.center.y - nextPromptTop(trace), trace)
        val owners = onAllNodes(hasText(messages[0].content) and inPinnedCopy, useUnmergedTree = true)
            .fetchSemanticsNodes()
        check(owners.size == 1) { "semantic q2 anchor did not restore q1 dock ownership" }
        val held = pinnedBubble(trace) ?: error("q1 bubble missing after semantic q2 anchor")
        step(held.bottom + NEAR_PX - nextPromptTop(trace), trace)
        var steps = 0
        while (true) {
            val bubble = pinnedBubble(trace) ?: error("q1 bubble vanished while positioning below $targetTop")
            if (bubble.top < targetTop) break
            check(steps++ < MAX_FAST_STEPS) { "q1 positioning exhausted $MAX_FAST_STEPS steps; bubble=$bubble target=$targetTop" }
            val before = nextPromptTop(trace)
            step(-STEP_PX, trace)
            val after = nextPromptTop(trace)
            check(after < before) { "q2 made no progress while pushing q1: $before -> $after; bubble=$bubble" }
        }
        check(onAllNodes(hasText(messages[0].content) and inPinnedCopy, useUnmergedTree = true)
            .fetchSemanticsNodes().size == 1) { "q1 lost dock ownership before the pixel oracle" }
        return "semantic q2 anchor; q1 owner verified; fineScrolls=$steps/$MAX_FAST_STEPS"
    }

    private fun near(argb: Int, other: Int): Boolean {
        fun channel(c: Int, shift: Int) = (c shr shift) and 0xFF
        return listOf(0, 8, 16).all { abs(channel(argb, it) - channel(other, it)) <= PIXEL_TOLERANCE }
    }

    /** build/chat-surface-snapshots/timeline-docked-prompt-image.png: the prompt docked with a thumbnail. */
    @Test
    fun snapshotTheDockedPrompt() = runComposeUiTest {
        listState = LazyListState()
        show(listState)
        dockFully()
        repeat(SNAPSHOT_EXTRA_STEPS) { step(-STEP_PX) }
        val out = File("build/chat-surface-snapshots").apply { mkdirs() }.resolve("timeline-docked-prompt-image.png")
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", out)
        assertTrue(out.length() > 0)
    }

    private companion object {
        const val SNAPSHOT_EXTRA_STEPS = 20
        const val BUBBLE_EDGE_PX = 4f
        const val NEAR_PX = 60f
        const val MAX_FAST_STEPS = 1_000
        const val PUSHED_PAST_PX = 16f
        const val PIXEL_TOLERANCE = 6
        val TOP_INSET = 96.dp
        const val STEP_PX = 6f
        const val FAR_PX = 10_000f
        const val TOLERANCE_PX = 1.5f
        const val ASPECT_TOLERANCE = 0.05f
        const val HELD_STEPS = 8
        const val SWIPE_PX = 240f
        const val MAX_STEPS = 200
    }
}
