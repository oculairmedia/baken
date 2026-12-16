package com.letta.mobile.feature.chat.screen.shared

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import com.letta.mobile.data.chat.projection.ChatRenderItem
import com.letta.mobile.data.model.SubagentEntry
import com.letta.mobile.data.model.SubagentStatus
import com.letta.mobile.data.model.UiMessage
import com.letta.mobile.data.timeline.CanonicalTimelineCoordinator
import com.letta.mobile.data.timeline.CanonicalTimelinePresentation
import com.letta.mobile.data.timeline.TimelineBoundedStore
import com.letta.mobile.data.timeline.TimelineDurableCheckpoint
import com.letta.mobile.data.timeline.TimelineMetadataPage
import com.letta.mobile.data.timeline.TimelineStoreReader
import com.letta.mobile.data.timeline.TimelineStoreTransaction
import com.letta.mobile.data.timeline.TimelineTransport
import com.letta.mobile.data.timeline.snapshot.TimelineScope
import com.letta.mobile.feature.chat.screen.ChatPagingHost
import com.letta.mobile.feature.chat.screen.ChatPagingPresentation
import com.letta.mobile.feature.chat.screen.openedChatViewModel
import com.letta.mobile.feature.chat.subagent.ActiveSubagentSource
import com.letta.mobile.feature.chat.subagent.FakeActiveSubagentSource
import com.letta.mobile.testutil.TestData
import com.letta.mobile.ui.chat.subagents.BackgroundTasksTags
import com.letta.mobile.ui.common.GroupPosition
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The running-task controls must stay clear of the top prompt that the old floating launcher obscured. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, qualifiers = "w412dp-h915dp-xhdpi")
@Tag("integration")
class SharedChatOrbPlacementTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theRunningTaskShelfNeverOverlapsTheTopPromptBubble() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val rows = MutableStateFlow<List<ChatRenderItem>?>(emptyList())
        val coordinator = CanonicalTimelineCoordinator(EmptyStore(), mockk<TimelineTransport>())
        val canonical = runBlocking {
            val owner = coordinator.acquire(TimelineScope("backend", "conversation-orb", "agent-orb"))
            CanonicalTimelinePresentation.open(
                coordinator,
                owner,
                scope,
                feed = {
                    com.letta.mobile.data.feed.client.FeedPresentation(
                        rows,
                        MutableStateFlow(emptyList()),
                    )
                },
            )
        }
        val source = object : ActiveSubagentSource by FakeActiveSubagentSource() {
            override val rosterEntriesWithHistory = MutableStateFlow(
                listOf(SubagentEntry("task", "Read the conversation", status = SubagentStatus.RUNNING)),
            )
        }
        val paging = ChatPagingPresentation(flowOf(PagingData.empty()), canonical.live, {}, canonical = canonical)
        val viewModel = openedChatViewModel(
            ChatPagingHost().apply { openCanonical = { _, _, _, _ -> paging } },
            TestData.agent("agent-orb", "Orb"), "conversation-orb", "orb",
        )
        try {
            rows.value = (1..REPLY_COUNT).map { index ->
                ChatRenderItem.Single(UiMessage("a$index", "assistant", "Assistant answer $index.", timestamp = STAMP), GroupPosition.None)
            } + ChatRenderItem.Single(UiMessage("u1", "user", PROMPT, timestamp = STAMP), GroupPosition.None)
            compose.setContent { CanonicalParityPage(viewModel, paging, source) }
            compose.waitForIdle()
            compose.onNode(hasTestTag(BackgroundTasksTags.TOGGLE)).assertDoesNotExist()
            assertShelfClearsPrompt()

            compose.onNode(hasTestTag(RUNNING_TASKS_TOGGLE)).performTouchInput { click() }
            compose.onNode(hasText("Read the conversation")).assertExists()
            assertShelfClearsPrompt()
        } finally {
            viewModel.viewModelScope.cancel()
            runBlocking { canonical.close() }
            scope.cancel()
        }
    }

    private fun assertShelfClearsPrompt() {
        val shelf = compose.onNode(hasTestTag(RUNNING_TASKS_SHELF)).getUnclippedBoundsInRoot()
        val listTag = hasTestTag("chat-timeline-list")
        val timeline = compose.onNode(listTag)
        // Scroll the reversed list to its oldest prompt after each shelf size change.
        timeline.performScrollToIndex(REPLY_COUNT)
        val prompt = hasText(PROMPT) and hasAnyAncestor(listTag)
        val bubble = compose.onNode(prompt, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val viewport = timeline.getUnclippedBoundsInRoot()
        assertTrue("prompt must be near viewport top: prompt=$bubble viewport=$viewport", bubble.top - viewport.top in 0.dp..96.dp)
        assertTrue("prompt must be right aligned: prompt=$bubble viewport=$viewport", viewport.right - bubble.right <= 48.dp)
        assertTrue("task shelf $shelf must sit below the prompt text $bubble", shelf.top >= bubble.bottom)
    }

    private companion object {
        const val REPLY_COUNT = 30
        const val PROMPT = "yes unify android onto the shared page"
        const val STAMP = "2026-01-01T00:00:00Z"
    }

    /** The coordinator's store, holding nothing: the rows under test are the presentation's live ones. */
    private class EmptyStore : TimelineBoundedStore {
        private val transaction = mockk<TimelineStoreTransaction>(relaxed = true).also {
            coEvery { it.checkpoint() } returns TimelineDurableCheckpoint(0, null, false)
            coEvery { it.metadata(any(), any()) } returns TimelineMetadataPage(emptyList(), null, null, 0)
            coEvery { it.locate(any()) } returns null
            coEvery { it.evidence(any(), any()) } returns null
        }
        override suspend fun <T> read(scope: TimelineScope, block: suspend TimelineStoreReader.() -> T): T = block(transaction)
        override suspend fun <T> transaction(scope: TimelineScope, block: suspend TimelineStoreTransaction.() -> T): T = block(transaction)
    }
}
