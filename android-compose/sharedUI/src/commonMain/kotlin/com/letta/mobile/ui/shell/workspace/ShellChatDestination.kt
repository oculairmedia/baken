package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import com.letta.mobile.data.canvas.CanvasDocumentStore
import com.letta.mobile.data.canvas.CanvasOpLog
import com.letta.mobile.data.canvas.CanvasPresenceTransport
import com.letta.mobile.data.canvas.CanvasSession
import com.letta.mobile.data.canvas.CanvasSyncTransport
import com.letta.mobile.data.canvas.InMemoryCanvasOpLog
import com.letta.mobile.data.canvas.library.CanvasLibraryController
import com.letta.mobile.data.canvas.library.CanvasMountController
import com.letta.mobile.data.model.CanvasId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.storage.AssetStore
import com.letta.mobile.data.timeline.CanonicalTimelinePresentation
import com.letta.mobile.ui.canvas.CanvasWorkspace
import com.letta.mobile.ui.canvas.library.CanvasSessionPicker
import com.letta.mobile.ui.chat.session.ChatDockGeometry
import com.letta.mobile.ui.chat.session.ChatSessionPort
import com.letta.mobile.ui.chat.session.ChatSurfaceHost
import com.letta.mobile.ui.chat.session.ChatSurfaceIntent
import com.letta.mobile.ui.chat.session.ChatSurfaceMode
import com.letta.mobile.ui.chat.session.ChatSurfaceModeReducer
import com.letta.mobile.ui.chat.session.ChatSurfacePresentation
import com.letta.mobile.ui.chat.subagents.SubagentDualViewBinding
import com.letta.mobile.ui.chat.subagents.SubagentDualViewFrame
import com.letta.mobile.ui.chat.subagents.SubagentDualViewOptions
import com.letta.mobile.ui.chat.surface.ChatCanvasActions
import com.letta.mobile.ui.chat.surface.ChatCanvasPlaceholder
import com.letta.mobile.ui.chat.surface.ChatSurface
import com.letta.mobile.ui.chat.surface.ChatSurfaceAppearance
import com.letta.mobile.ui.chat.surface.ChatSurfacePlatform
import com.letta.mobile.ui.chat.surface.recents.ChatRecentInteractions
import com.letta.mobile.ui.shell.LocalShellFloatingChromeInset

/** Where a conversation's board is kept, and how its edits and presence reach other devices. */
data class ShellChatBoard(
    val store: CanvasDocumentStore,
    val opLog: CanvasOpLog = InMemoryCanvasOpLog(),
    val syncTransport: CanvasSyncTransport? = null,
    val presence: CanvasPresenceTransport? = null,
    /** Where the board keeps its images; null keeps them inline. */
    val assets: AssetStore? = null,
    /** Library authorized by the host's current human principal; absent means unavailable. */
    val library: CanvasLibraryController? = null,
    /** Legacy host callback; initial host resolution and the conversation picker require [mount]. */
    val onSelectCanvas: (suspend (CanvasId) -> Unit)? = null,
    /**
     * Host authority and note-owner close barrier for this conversation. Required for resolution
     * and selection; absence shows unavailability and never creates a client-local binding.
     */
    val mount: CanvasMountController? = null,
)

/** Whose board it is: the open conversation (none yet for a new chat) and its agent. */
data class ShellCanvasOwner(
    val conversationId: String?,
    val agentId: String?,
    val agentName: String,
)

/** Where the chat page is drawn (docked under its board, or full screen), as the person moves it. */
@Stable
class ShellChatPresentation(initial: ChatSurfacePresentation) {
    var value: ChatSurfacePresentation by mutableStateOf(initial)
        private set

    fun onIntent(intent: ChatSurfaceIntent) {
        value = ChatSurfaceModeReducer.reduce(value, intent)
    }
}

/** The page's presentation, starting on the board when [openOnCanvas]; a new [session] starts it over. */
@Composable
fun rememberShellChatPresentation(openOnCanvas: Boolean, session: ChatSessionPort? = null): ShellChatPresentation =
    remember(session) { ShellChatPresentation(ChatSurfacePresentation.initial(openOnCanvas = openOnCanvas, hasCanvas = true)) }

/** One conversation's page: its session port, the host's navigation, its board and the dock's placement. */
class ShellChatPage(
    val port: ChatSessionPort,
    val host: ChatSurfaceHost,
    val board: ShellChatBoard,
    val owner: ShellCanvasOwner,
    /** Where the person put the docked panel; null until the saved placement is read (no dock until then). */
    val dockGeometry: MutableState<ChatDockGeometry?>,
)

/** The host's look for the page: its appearance and platform pieces, and what the board's header ends with. */
class ShellChatLook(
    val appearance: ChatSurfaceAppearance = ChatSurfaceAppearance(),
    val platform: ChatSurfacePlatform = ChatSurfacePlatform.Default,
    val pagedTimeline: CanonicalTimelinePresentation? = null,
    val recents: ChatRecentInteractions? = null,
    val canvasHeaderTrailing: (@Composable () -> Unit)? = null,
    /** The board on show, so the host can route its own opens of it to this page (desktop's dock); null when it leaves. */
    val onBoardShown: ((CanvasId?) -> Unit)? = null,
    /** The conversation's subagent dual view; null draws the page alone. */
    val subagentViews: SubagentDualViewBinding? = null,
)

/**
 * The one conversation destination desktop and web mount. The
 * conversation resolves its host binding/default with the chat docked under it (or full screen); expanding,
 * "Open canvas" and Escape move between the two. A new chat has no board yet, so it shows the
 * placeholder rather than a shared default board. Hosts keep only their port and look.
 */
@Composable
fun ShellChatDestination(
    page: ShellChatPage,
    presentation: ShellChatPresentation,
    modifier: Modifier = Modifier,
    look: ShellChatLook = ShellChatLook(),
) {
    val sessionState = rememberConversationBoard(page.board, page.owner)
    val session = sessionState.value
    val prepare = remember(session) { mutableStateOf<suspend () -> Boolean>({ false }) }
    val selector: @Composable () -> Unit = {
        session?.let { current ->
            val mount = page.board.mount
            if (mount != null) {
                CanvasSessionPicker(current, mount, { prepare.value() }) { sessionState.value = it }
            } else CanvasSessionPicker(current)
        }
        look.canvasHeaderTrailing?.invoke()
    }
    look.onBoardShown?.let { report ->
        DisposableEffect(report, session) {
            report(session?.canvasId)
            onDispose { report(null) }
        }
    }
    // The page draws under the workspace's floating chrome and rests its content below it.
    val platform = look.platform.underFloatingChrome(LocalShellFloatingChromeInset.current)
    // letta-mobile-zxk2n.8: a subagent's conversation opens beside this one (in its place on a narrow page), read-only.
    val dualViewOptions = SubagentDualViewOptions(look.appearance, page.host, platform.topChromeInset)
    val board = BoardInputs(session, page.board, selector, platform.topChromeInset, prepare)
    SubagentDualViewFrame(look.subagentViews, modifier, dualViewOptions) { parentModifier ->
        ParentChatPage(ParentChatInputs(page, presentation, look, board, platform), parentModifier)
    }
}

private class ParentChatInputs(
    val page: ShellChatPage,
    val presentation: ShellChatPresentation,
    val look: ShellChatLook,
    val board: BoardInputs,
    /** The look's platform with the floating chrome folded in. */
    val platform: ChatSurfacePlatform,
)

/** The conversation's own page: the shared chat surface over its board. */
@Composable
private fun ParentChatPage(inputs: ParentChatInputs, modifier: Modifier) {
    val page = inputs.page
    val presentation = inputs.presentation
    val look = inputs.look
    var dockGeometry by page.dockGeometry
    ChatSurface(
        port = page.port,
        presentation = presentation.value,
        onIntent = presentation::onIntent,
        host = page.host,
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            // Bubble phase, so an open image viewer or popup takes its own Escape first.
            .onKeyEvent { event ->
                val collapse = escapeCollapsesToCanvas(presentation.value.mode, event.key, event.type)
                if (collapse) presentation.onIntent(ChatSurfaceIntent.Collapse)
                collapse
            },
        appearance = look.appearance,
        platform = inputs.platform,
        pagedTimeline = look.pagedTimeline,
        canvas = { actions ->
            if (page.owner.conversationId != null) {
                ConversationBoard(inputs.board, actions)
            } else {
                ChatCanvasPlaceholder()
            }
        },
        dockGeometry = dockGeometry,
        onDockGeometryChange = { dockGeometry = it },
        recents = look.recents,
    )
}

/** Escape on the full-screen page goes back to the board (Android's Back does the same). */
fun escapeCollapsesToCanvas(mode: ChatSurfaceMode, key: Key, type: KeyEventType): Boolean =
    mode == ChatSurfaceMode.FullScreen && key == Key.Escape && type == KeyEventType.KeyDown

/** Resolves once per conversation authority; changing a default never remounts an existing board. */
@Composable
private fun rememberConversationBoard(board: ShellChatBoard, owner: ShellCanvasOwner): MutableState<CanvasSession?> {
    val session = remember(board.mount, owner.conversationId, owner.agentId) { mutableStateOf<CanvasSession?>(null) }
    LaunchedEffect(session) {
        val conversation = owner.conversationId ?: return@LaunchedEffect
        val mount = board.mount ?: return@LaunchedEffect
        if (mount.conversationId == ConversationId(conversation)) mount.resolve { session.value = it }
    }
    return session
}

private class BoardInputs(
    val session: CanvasSession?,
    val board: ShellChatBoard,
    val selector: @Composable () -> Unit,
    val chromeTopInset: Dp,
    val prepare: MutableState<suspend () -> Boolean>,
)

@Composable
private fun ConversationBoard(inputs: BoardInputs, actions: ChatCanvasActions) {
    val session = inputs.session
    if (session == null) {
        val mount = inputs.board.mount
        val state = mount?.library?.state?.collectAsState()?.value
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
                mount == null -> Text("Canvas authority is unavailable.")
                state?.error != null -> Text(checkNotNull(state.error))
                else -> CircularProgressIndicator()
            }
        }
        return
    }
    CanvasWorkspace(
        session = session,
        presenceTransport = inputs.board.presence,
        assets = inputs.board.assets,
        // The canvas is the page: no title bar or back arrow, just its actions pill.
        onNavigateBack = null,
        onShareToChat = actions::shareToChat,
        showTitle = false,
        headerTrailing = inputs.selector,
        prepareSessionChange = inputs.prepare,
        modifier = Modifier.fillMaxSize(),
        // A chat card's "Show on canvas" frames its artifact here (letta-mobile-bglj6.13).
        cameraRequest = actions.camera,
        // The host's chrome over the board's top edge (the phone's status bar and header).
        chromeTopInset = inputs.chromeTopInset,
    )
}
