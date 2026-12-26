package ca.oculair.baken.ui.chat.subagents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import ca.oculair.baken.data.subagents.SubagentRosterStatus
import ca.oculair.baken.data.subagents.SubagentView
import ca.oculair.baken.data.subagents.entryForExternalView
import ca.oculair.baken.data.subagents.projectSubagentRoster
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.subagent_view_external_status
import ca.oculair.baken.sharedui.resources.subagent_view_read_only
import ca.oculair.baken.sharedui.resources.subagent_view_unavailable
import ca.oculair.baken.ui.chat.AgentActivity
import ca.oculair.baken.ui.chat.AgentActivityOrb
import ca.oculair.baken.ui.chat.session.ChatSurfaceModeReducer
import ca.oculair.baken.ui.chat.session.ChatSurfacePresentation
import ca.oculair.baken.ui.chat.session.ReadOnlySubagentSessionPort
import ca.oculair.baken.ui.chat.session.SubagentViewSession
import ca.oculair.baken.ui.chat.session.SubagentViewSessions
import ca.oculair.baken.ui.chat.surface.ChatSurface
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaTextStyles
import kotlin.time.Clock
import org.jetbrains.compose.resources.stringResource

/**
 * A subagent's conversation in the dual view - the same shared [ChatSurface]
 * every chat page draws, as its full-screen page, over a [ReadOnlySubagentSessionPort]: the composer
 * takes no input and says to reply in the parent. The child's session lives as long as its view is
 * shown and stops when the reader moves to another view or closes it.
 *
 * An external coding agent (Claude Code, Codex) has no Letta conversation to read here, so its pane
 * is the status the host reports for its harness session ([ExternalAgentStatusPane]) - a Letta
 * conversation is never invented for it.
 */
@Composable
internal fun SubagentConversationPane(
    view: SubagentView,
    sessions: SubagentViewSessions,
    options: SubagentDualViewOptions,
    modifier: Modifier = Modifier,
    statuses: SubagentViewStatuses = SubagentViewStatuses { emptyList() },
) {
    key(view.key) {
        if (view.conversationId == null) {
            ExternalAgentStatusPane(view, statuses, modifier)
        } else {
            val session = rememberSubagentViewSession(view, sessions)
            if (session == null) {
                UnavailablePane(modifier)
            } else {
                ReadOnlyConversation(session, options, modifier)
            }
        }
    }
}

/**
 * The view's session in a scope that ends with it (the caller keys this on the view). Opened once
 * per view: a host that rebuilds its [sessions] binding on recomposition never reopens the child.
 */
@Composable
private fun rememberSubagentViewSession(view: SubagentView, sessions: SubagentViewSessions): SubagentViewSession? {
    val scope = rememberCoroutineScope()
    val session = remember(scope) { sessions.open(view, scope) }
    DisposableEffect(session) { onDispose { session?.close?.invoke() } }
    return session
}

@Composable
private fun ReadOnlyConversation(session: SubagentViewSession, options: SubagentDualViewOptions, modifier: Modifier) {
    val notice = stringResource(Res.string.subagent_view_read_only)
    val scope = rememberCoroutineScope()
    val port = remember(session, notice, scope) { ReadOnlySubagentSessionPort(session.port, notice, scope) }
    var presentation by remember { mutableStateOf(ChatSurfacePresentation.initial(openOnCanvas = false, hasCanvas = false)) }
    ChatSurface(
        port = port,
        presentation = presentation,
        onIntent = { intent -> presentation = ChatSurfaceModeReducer.reduce(presentation, intent) },
        host = options.host,
        modifier = modifier,
        appearance = options.appearance,
    )
}

/** The host cannot reach the child's conversation right now (no connection to its backend). */
@Composable
private fun UnavailablePane(modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(Res.string.subagent_view_unavailable),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(LettaDimens.Space.lg).testTag(SubagentDualViewTags.UNAVAILABLE),
        )
    }
}

/**
 * An external coding agent's pane: the status its host reports for its harness session - the
 * dispatch's description, the harness badge, the run's state, its tokens and the latest activity
 * lines the host exposes - projected by the same [projectSubagentRoster] the roster's cards use,
 * so an external agent reads the same on every client. Nothing here opens or reads a Letta
 * conversation: the transcript stays in the harness.
 */
@Composable
private fun ExternalAgentStatusPane(view: SubagentView, statuses: SubagentViewStatuses, modifier: Modifier) {
    // Read per composition, so a status the host reports while the pane is open shows the moment the
    // page recomposes; the projection alone is keyed to the entry it was computed from.
    val entry = statuses.entries().entryForExternalView(view)
    val item = remember(entry) {
        entry?.let { current ->
            projectSubagentRoster(listOf(current), Clock.System.now().toEpochMilliseconds())
                .let { roster -> (roster.running + roster.finished + roster.background).firstOrNull() }
        }
    }
    if (item == null) {
        ExternalStatusUnavailable(modifier)
        return
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(LettaDimens.Space.lg)
            .testTag(SubagentDualViewTags.EXTERNAL_STATUS),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (item.status.isTerminal) {
                RosterStatusGlyph(item.status)
            } else {
                AgentActivityOrb(
                    size = LettaDimens.Orb.sm,
                    activity = if (item.status == SubagentRosterStatus.QUIET) AgentActivity.Idle else AgentActivity.Working,
                )
            }
            Text(
                text = view.title ?: item.title,
                style = LettaTextStyles.titleSemibold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ExternalAgentBadge(view.identity)
        }
        Text(
            text = item.subtitle(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        item.activity.forEach { line -> ActivityLine(line) }
    }
}

/** The host holds no registry entry for this harness session, so there is no status to show. */
@Composable
private fun ExternalStatusUnavailable(modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(Res.string.subagent_view_external_status),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(LettaDimens.Space.lg).testTag(SubagentDualViewTags.EXTERNAL_STATUS),
        )
    }
}
