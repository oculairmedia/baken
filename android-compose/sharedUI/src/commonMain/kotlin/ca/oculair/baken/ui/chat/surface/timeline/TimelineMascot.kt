package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.timeline_loading_messages
import ca.oculair.baken.ui.theme.LocalReducedMotion
import org.jetbrains.compose.resources.stringResource
import ca.oculair.baken.ui.chat.AgentSphere
import ca.oculair.baken.ui.mascot.MascotLoading
import ca.oculair.baken.ui.mascot.MascotSeat
import ca.oculair.baken.ui.mascot.MascotSeatVacancy
import ca.oculair.baken.ui.mascot.MascotStage
import ca.oculair.baken.ui.mascot.mascotAvailable
import ca.oculair.baken.ui.theme.ChatMascotDimens
import ca.oculair.baken.ui.components.foundation.LettaSpinner

/** Test tags for the agent's mascot in the timeline. */
internal object TimelineMascotTags {
    const val LOADING = "chat-timeline-mascot-loading"
    const val WELCOME_HERO = "chat-timeline-welcome-hero"
}

/**
 * The first load of a conversation, shown as its agent: the mascot in its
 * loading orbit (desktop's canonical status row). Without a mascot for [agentId], the skeleton.
 */
@Composable
internal fun TimelineLoading(agentId: String?, modifier: Modifier = Modifier) {
    val label = stringResource(Res.string.timeline_loading_messages)
    val status = modifier.semantics {
        contentDescription = label
        liveRegion = LiveRegionMode.Polite
    }
    if (!mascotAvailable(agentId) || LocalReducedMotion.current) {
        TimelineLoadingSkeleton(status)
        return
    }
    Box(status.fillMaxSize().testTag(TimelineMascotTags.LOADING), contentAlignment = Alignment.Center) {
        MascotLoading(agentId, animateMascot = true)
    }
}

/** Older history paging in: the agent fetching it, else the plain spinner. */
@Composable
internal fun TimelineOlderHistoryLoading(agentId: String?) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        MascotLoading(agentId) { LettaSpinner() }
    }
}

/**
 * The fresh conversation's greeting: the agent itself at hero size, the mascot's rest seat while
 * the welcome shows (it moves down to the composer when the conversation starts). While the
 * character stands elsewhere (the agent pane is open) the seat stays bare; the sphere stands in
 * only when the agent has no mascot the host can draw. Nothing at all without a mascot, so a
 * host without a renderer keeps its plain greeting.
 */
@Composable
internal fun TimelineWelcomeHero(agentId: String?, onEditAgent: (() -> Unit)?) {
    if (agentId == null || !mascotAvailable(agentId)) return
    MascotSeat(
        agentId = agentId,
        stage = MascotStage.WELCOME_HERO,
        size = ChatMascotDimens.welcomeHero,
        modifier = Modifier.testTag(TimelineMascotTags.WELCOME_HERO),
        onEdit = onEditAgent,
    ) { vacancy ->
        if (vacancy == MascotSeatVacancy.NO_MASCOT) AgentSphere(size = ChatMascotDimens.welcomeFallbackSphere)
    }
}
