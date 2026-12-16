@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.canvas.library

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.canvas.CanvasAcl
import com.letta.mobile.data.canvas.CanvasDocument
import com.letta.mobile.data.canvas.CanvasDocumentStore
import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.canvas.InMemoryCanvasDocumentStore
import com.letta.mobile.data.canvas.library.CanvasLibraryController
import com.letta.mobile.data.canvas.library.CanvasMountAuthority
import com.letta.mobile.data.canvas.library.CanvasMountController
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.ui.canvas.CanvasWorkspace
import com.letta.mobile.ui.canvas.canvasViewerOptionTag
import com.letta.mobile.ui.canvas.plugin.CanvasDocumentViewerId
import com.letta.mobile.ui.components.picker.LettaPickerTags
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import com.letta.mobile.ui.chat.session.ChatSurfacePresentation
import com.letta.mobile.ui.devfixtures.FixtureChatSessionPort
import com.letta.mobile.ui.host.LettaHost
import com.letta.mobile.ui.host.ProvideLettaHost
import com.letta.mobile.ui.shell.workspace.ShellCanvasOwner
import com.letta.mobile.ui.shell.workspace.ShellChatBoard
import com.letta.mobile.ui.shell.workspace.ShellChatDestination
import com.letta.mobile.ui.shell.workspace.ShellChatLook
import com.letta.mobile.ui.shell.workspace.ShellChatPage
import com.letta.mobile.ui.shell.workspace.ShellChatPresentation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertFalse

class CanvasDocumentPickerTest {
    @Test
    fun workspaceWithdrawsSwitchBarrierWhenDrawingViewerUnmounts() = runComposeUiTest {
        val library = Library()
        try {
            library.save(library.board.copy(sceneJson = """{"elements":[]}"""))
            val session = assertNotNull(runBlocking { CanvasSession.open(library.backing, library.board.id) })
            val prepare = mutableStateOf<suspend () -> Boolean>({ false })
            setContent {
                ProvideLettaHost(LettaHost.Pointer) {
                    MaterialTheme { CanvasWorkspace(session = session, prepareSessionChange = prepare) }
                }
            }
            onNodeWithTag(canvasViewerOptionTag(CanvasDocumentViewerId.TEXT)).assertExists()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithContentDescription("Canvas board").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithContentDescription("Canvas board").assertExists()
            runOnIdle { assertTrue(runBlocking { prepare.value() }) }
            onNodeWithTag(canvasViewerOptionTag(CanvasDocumentViewerId.TEXT)).performClick()
            runOnIdle { assertFalse(runBlocking { prepare.value() }) }
        } finally {
            library.close()
        }
    }

    @Test
    fun conversationDestinationMountsSelectedCanvasOnlyAfterHostAcknowledges() = runComposeUiTest {
        val library = Library()
        try {
            val scene = """{"elements":[]}"""
            val original = library.board.copy(sceneJson = scene)
            val second = document("second", "Second board").copy(sceneJson = scene, conversationId = "elsewhere")
            library.save(original, second)
            val acknowledged = CompletableDeferred<Unit>()
            var shown: CanvasId? = null
            val authority = object : CanvasMountAuthority {
                override suspend fun readBinding(conversationId: ConversationId) = original.id
                override suspend fun readDefault(agentId: AgentId): CanvasId? = error("Binding must win")
                override suspend fun bindIfAbsent(conversationId: ConversationId, proposed: CanvasId): CanvasId =
                    error("Existing binding must not be replaced on reopen")
                override suspend fun replaceBinding(conversationId: ConversationId, canvasId: CanvasId) {
                    acknowledged.await()
                }
                override suspend fun setDefault(agentId: AgentId, canvasId: CanvasId) = error("Selection changed default")
            }
            val mount = CanvasMountController(
                library.controller, authority, ConversationId("original-conversation"), AgentId("agent"), { true },
            )
            val board = ShellChatBoard(library.backing, library = library.controller, mount = mount)
            val page = ShellChatPage(
                FixtureChatSessionPort(),
                ChatSurfaceHost(openAgent = {}, openAgentPane = {}),
                board,
                ShellCanvasOwner("original-conversation", "agent", "Agent"),
                mutableStateOf(null),
            )
            val presentation = ShellChatPresentation(ChatSurfacePresentation.CanvasFirst)
            val look = ShellChatLook(onBoardShown = { shown = it })
            setContent {
                ProvideLettaHost(LettaHost.Pointer) {
                    MaterialTheme { ShellChatDestination(page, presentation, look = look) }
                }
            }
            onNodeWithText("Choose canvas").performClick()
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + second.id.value).performClick()
            runOnIdle { assertEquals(original.id, shown) }
            runOnIdle { acknowledged.complete(Unit) }
            waitUntil { shown == second.id }
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + second.id.value).assertDoesNotExist()
            assertEquals("elsewhere", runBlocking { library.backing.get(second.id) }?.conversationId)
        } finally {
            library.close()
        }
    }

    @Test
    fun authorityPickerDefaultAcknowledgesOnlyDefaultAndSelectionAcknowledgesOnlyBinding() = runComposeUiTest {
        val library = Library()
        try {
            val next = document("next", "Next board")
            library.save(library.board, next)
            val original = assertNotNull(runBlocking { CanvasSession.open(library.backing, library.board.id) })
            var mounted by mutableStateOf(original)
            var defaultId: CanvasId? = null
            var binding: CanvasId? = null
            var closes = 0
            var mountCallbacks = 0
            val ack = CompletableDeferred<Unit>()
            val authority = object : CanvasMountAuthority {
                override suspend fun readBinding(conversationId: ConversationId) = binding
                override suspend fun readDefault(agentId: AgentId) = defaultId
                override suspend fun bindIfAbsent(conversationId: ConversationId, proposed: CanvasId) =
                    binding ?: proposed.also { binding = it }
                override suspend fun replaceBinding(conversationId: ConversationId, canvasId: CanvasId) {
                    binding = canvasId
                }
                override suspend fun setDefault(agentId: AgentId, canvasId: CanvasId) {
                    ack.await()
                    defaultId = canvasId
                }
            }
            val mount = CanvasMountController(
                library.controller, authority, ConversationId("conversation"), AgentId("agent"), { closes++; true },
            )
            setContent {
                ProvideLettaHost(LettaHost.Pointer) {
                    MaterialTheme {
                        CanvasSessionPicker(mounted, mount, { true }) { mounted = it; mountCallbacks++ }
                    }
                }
            }
            onNodeWithText("Choose canvas").performClick()
            onNodeWithText("Set as agent default").performClick()
            runOnIdle {
                assertEquals(null, defaultId)
                assertEquals(0, mountCallbacks)
                assertEquals(0, closes)
                ack.complete(Unit)
            }
            waitUntil { defaultId == original.canvasId }
            onNodeWithText("Choose canvas").performClick()
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + next.id.value).performClick()
            waitUntil { mounted.canvasId == next.id }
            runOnIdle {
                assertEquals(1, closes)
                assertEquals(1, mountCallbacks)
                assertEquals(next.id, binding)
                assertEquals(original.canvasId, defaultId)
            }
        } finally {
            library.close()
        }
    }

    @Test
    fun productionSelectorWithoutBindingAuthorityExplainsUnavailable() = runComposeUiTest {
        val library = Library()
        try {
            library.save(library.board)
            val session = assertNotNull(runBlocking { CanvasSession.open(library.backing, library.board.id) })
            setContent {
                ProvideLettaHost(LettaHost.Pointer) {
                    MaterialTheme { CanvasSessionPicker(session) }
                }
            }
            onNodeWithText("Choose canvas").performClick()
            onNodeWithText("Canvas selection is unavailable. Your current canvas stays open.").assertExists()
            onNodeWithText("Readable board").assertDoesNotExist()
        } finally {
            library.close()
        }
    }

    @Test
    fun conversationWithoutHostAuthorityNeverCreatesAClientLocalFallback() = runComposeUiTest {
        val library = Library()
        try {
            val page = ShellChatPage(
                FixtureChatSessionPort(),
                ChatSurfaceHost(openAgent = {}, openAgentPane = {}),
                ShellChatBoard(library.backing, library = library.controller, onSelectCanvas = {}),
                ShellCanvasOwner("unbound", "agent", "Agent"),
                mutableStateOf(null),
            )
            setContent {
                ProvideLettaHost(LettaHost.Pointer) {
                    MaterialTheme { ShellChatDestination(page, ShellChatPresentation(ChatSurfacePresentation.CanvasFirst)) }
                }
            }
            onNodeWithText("Canvas authority is unavailable.").assertExists()
            runOnIdle { assertTrue(runBlocking { library.backing.listAll() }.isEmpty()) }
        } finally {
            library.close()
        }
    }

    @Test
    fun productionSelectorRetainsMountAndPaneOnFailureThenWaitsForDurableCommit() = runComposeUiTest {
        val library = Library()
        val second = document("second", "Second board")
        try {
            library.save(library.board, second)
            val original = assertNotNull(runBlocking { CanvasSession.open(library.backing, library.board.id) })
            var mounted by mutableStateOf(original)
            var failClose = true
            var failBinding = true
            val acknowledged = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            setContent {
                ProvideLettaHost(LettaHost.Pointer) {
                    MaterialTheme {
                        Text("Mounted: ${mounted.canvasId.value}")
                        CanvasSessionPicker(mounted, library.controller, { !failClose }, {
                            check(!failBinding) { "Binding rejected" }
                            events += "persisting"
                            acknowledged.await()
                        }) { target ->
                            mounted = target
                            events += "mounted"
                        }
                    }
                }
            }
            onNodeWithText("Choose canvas").performClick()
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + second.id.value).performClick()
            onNodeWithText("Retry").assertExists()
            assertEquals(original, mounted)
            assertTrue(events.isEmpty())
            runOnIdle { failClose = false }
            onNodeWithText("Retry").performClick()
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + second.id.value).performClick()
            onNodeWithText("Retry").assertExists()
            assertEquals(original, mounted)
            runOnIdle { failBinding = false }
            onNodeWithText("Retry").performClick()
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + second.id.value).performClick()
            runOnIdle { assertEquals(original, mounted); assertEquals(listOf("persisting"), events) }
            runOnIdle { acknowledged.complete(Unit) }
            onNodeWithText("Mounted: second").assertExists()
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + second.id.value).assertDoesNotExist()
            assertEquals(listOf("persisting", "mounted"), events)
        } finally {
            library.close()
        }
    }

    @Test
    fun searchNeverExposesUnreadableTitlesOrSnippets() = runComposeUiTest {
        val library = Library()
        try {
            library.save(library.board, document("secret", "Secret title", "other"))
            show(library)
            onNodeWithText("Readable board").assertExists()
            onNodeWithText("Secret title").assertDoesNotExist()
            onNodeWithText("secret snippet").assertDoesNotExist()
            onNodeWithTag(LettaPickerTags.SEARCH).performTextInput("Secret")
            onNodeWithText("Secret title").assertDoesNotExist()
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + "secret").assertDoesNotExist()
            onNodeWithTag(LettaPickerTags.EMPTY).assertExists()
            assertEquals(listOf(library.board.id), library.controller.state.value.documents.map { it.id })
        } finally {
            library.close()
        }
    }

    @Test
    fun currentSelectionIsMarkedAndSelectingAnotherBoardDoesNotSetDefault() = runComposeUiTest {
        val library = Library()
        val second = document("second", "Second board")
        var current by mutableStateOf<CanvasId?>(library.board.id)
        var agentDefault = library.board.id
        val selected = mutableListOf<CanvasId>()
        val defaults = mutableListOf<CanvasId>()
        try {
            library.save(library.board, second)
            setContent {
                ProvideLettaHost(LettaHost.Pointer) {
                    MaterialTheme {
                        CanvasDocumentPicker(
                            library.controller,
                            current,
                            onSelect = { current = it; selected += it },
                            onNewCanvas = {},
                            onDismiss = {},
                            onSetAgentDefault = { agentDefault = it; defaults += it },
                        )
                    }
                }
            }
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + library.board.id.value).assertIsSelected()
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + second.id.value).performClick()
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + second.id.value).assertIsSelected()
            assertEquals(listOf(second.id), selected)
            assertEquals(library.board.id, agentDefault)
            assertTrue(defaults.isEmpty())
            assertEquals(0, library.writes)
            onNodeWithText("Set as agent default").performClick()
            assertEquals(second.id, agentDefault)
            assertEquals(listOf(second.id), defaults)
            assertEquals(listOf(second.id), selected)
            assertEquals(0, library.writes)
            assertEquals("original-conversation", runBlocking { library.backing.get(second.id) }?.conversationId)
        } finally {
            library.close()
        }
    }

    @Test
    fun defaultActionIsAbsentWithoutCallbackAndNewCanvasIsExplicit() = runComposeUiTest {
        val library = Library()
        var created = 0
        val selected = mutableListOf<CanvasId>()
        try {
            library.save(library.board)
            show(library, current = library.board.id, onSelect = { selected += it }, onNew = { created++ })
            onNodeWithText("Set as agent default").assertDoesNotExist()
            assertEquals(0, created)
            onNodeWithText("New canvas").performClick()
            assertEquals(1, created)
            assertTrue(selected.isEmpty())
            assertEquals(0, library.writes)
        } finally {
            library.close()
        }
    }

    @Test
    fun revokedReadBetweenListingAndClickCannotSelectAndRetryRemovesIt() = runComposeUiTest {
        val library = Library()
        val selected = mutableListOf<CanvasId>()
        try {
            library.save(library.board)
            show(library, onSelect = { selected += it })
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + library.board.id.value).assertExists()
            runOnIdle { library.save(library.board.copy(acl = CanvasAcl("creator", readerUserIds = setOf("other")))) }
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + library.board.id.value).performClick()
            onNodeWithText("Retry").assertExists()
            onNodeWithText("Readable board").assertDoesNotExist()
            assertTrue(selected.isEmpty())
            onNodeWithText("Retry").performClick()
            onNodeWithText("No accessible canvases").assertExists()
            assertEquals(0, library.writes)
        } finally {
            library.close()
        }
    }

    @Test
    fun missingTargetBetweenListingAndClickCannotSelectOrCreateReplacement() = runComposeUiTest {
        val library = Library()
        var callbacks = 0
        try {
            library.save(library.board)
            show(library, current = CanvasId("missing-current"), onSelect = { callbacks++ }, onNew = { callbacks++ })
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + library.board.id.value).assertIsNotSelected()
            runOnIdle { library.missing += library.board.id }
            onNodeWithTag(LettaPickerTags.ROW_PREFIX + library.board.id.value).performClick()
            onNodeWithText("Retry").assertExists()
            assertEquals(0, callbacks)
            assertEquals(0, library.writes)
        } finally {
            library.close()
        }
    }

    @Test
    fun defaultGestureAlsoRechecksReadAuthority() = runComposeUiTest {
        val library = Library()
        var defaults = 0
        try {
            library.save(library.board)
            show(library, current = library.board.id, onDefault = { defaults++ })
            onNodeWithText("Set as agent default").assertExists()
            runOnIdle { library.save(library.board.copy(acl = CanvasAcl("creator", readerUserIds = setOf("other")))) }
            onNodeWithText("Set as agent default").performClick()
            onNodeWithText("Retry").assertExists()
            onNodeWithText("Set as agent default").assertDoesNotExist()
            assertEquals(0, defaults)
        } finally {
            library.close()
        }
    }

    @Test
    fun loadingEmptyAndStorageFailureHaveRetryWithoutAutomaticCreation() = runComposeUiTest {
        val library = Library()
        var created = 0
        try {
            library.gate = CompletableDeferred()
            show(library, onNew = { created++ })
            onNodeWithText("Loading canvases…").assertExists()
            onNodeWithTag(LettaPickerTags.LOADING).assertExists()
            runOnIdle { library.gate?.complete(Unit) }
            onNodeWithText("No accessible canvases").assertExists()
            runOnIdle { library.fail = true; library.controller.refresh() }
            onNodeWithText("Canvases unavailable").assertExists()
            onNodeWithText("Retry").assertExists()
            runOnIdle { library.fail = false; library.save(library.board) }
            onNodeWithText("Retry").performClick()
            onNodeWithText("Readable board").assertExists()
            onNodeWithText("Retry").assertDoesNotExist()
            assertEquals(0, created)
        } finally {
            library.close()
        }
    }

    @Test
    fun absentPrincipalHidesEvenPublicMetadataAndDoesNotSelect() = runComposeUiTest {
        val library = Library(actor = null)
        try {
            library.save(document("public", "Public title").copy(acl = null))
            show(library)
            onNodeWithText("Canvases unavailable").assertExists()
            onNodeWithText("Public title").assertDoesNotExist()
            onNodeWithText("Set as agent default").assertDoesNotExist()
            assertTrue(library.controller.state.value.documents.isEmpty())
        } finally {
            library.close()
        }
    }

    private fun ComposeUiTest.show(
        library: Library,
        current: CanvasId? = null,
        onSelect: (CanvasId) -> Unit = {},
        onNew: () -> Unit = {},
        onDefault: ((CanvasId) -> Unit)? = null,
    ) {
        setContent {
            ProvideLettaHost(LettaHost.Pointer) {
                MaterialTheme {
                    CanvasDocumentPicker(library.controller, current, onSelect, onNew, onDismiss = {}, onSetAgentDefault = onDefault)
                }
            }
        }
    }

    private class Library(actor: String? = "user:reader") {
        val backing = InMemoryCanvasDocumentStore()
        val board = document("readable", "Readable board")
        val missing = mutableSetOf<CanvasId>()
        var gate: CompletableDeferred<Unit>? = null
        var fail = false
        var writes = 0
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        private val store = object : CanvasDocumentStore by backing {
            override suspend fun listAll(): List<CanvasDocument> {
                gate?.await()
                check(!fail) { "Storage unavailable" }
                return backing.listAll().filterNot { it.id in missing }
            }

            override suspend fun get(id: CanvasId): CanvasDocument? = if (id in missing) null else backing.get(id)

            override suspend fun upsert(doc: CanvasDocument) { writes++; backing.upsert(doc) }
        }
        val controller = CanvasLibraryController(store, scope, actorId = { actor })

        fun save(vararg documents: CanvasDocument) = runBlocking { documents.forEach { backing.upsert(it) } }
        fun close() = scope.cancel()
    }

    private companion object {
        fun document(id: String, title: String, reader: String = "reader") = CanvasDocument(
            id = CanvasId(id),
            title = title,
            conversationId = "original-conversation",
            sceneJson = "$id snippet",
            acl = CanvasAcl("creator", readerUserIds = setOf(reader)),
        )
    }
}
