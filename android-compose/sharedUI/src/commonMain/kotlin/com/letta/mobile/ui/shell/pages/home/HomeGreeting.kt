package com.letta.mobile.ui.shell.pages.home

import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import com.letta.mobile.data.home.greeting.GreetingInput
import com.letta.mobile.data.home.greeting.GreetingRunTally
import com.letta.mobile.data.home.greeting.GreetingTarget
import com.letta.mobile.data.home.greeting.greetingLine
import com.letta.mobile.data.home.greeting.greetingStatusLine
import com.letta.mobile.data.home.greeting.markIntent
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.ui.components.foundation.lettaClickable
import com.letta.mobile.ui.mascot.LocalMascotRegistry
import com.letta.mobile.ui.mascot.MascotIdentityRegistry
import com.letta.mobile.ui.mascot.greetingMood
import com.letta.mobile.ui.mascot.greetingRunTally
import com.letta.mobile.ui.shell.pages.home.cast.CastGuards
import com.letta.mobile.ui.shell.pages.home.cast.LocalCastGuards
import com.letta.mobile.ui.shell.pages.home.cast.castGuard
import com.letta.mobile.ui.shell.tokens.ShellDimens
import com.letta.mobile.ui.theme.LettaDimens
import com.letta.mobile.ui.theme.LocalReducedMotion
import kotlinx.coroutines.delay
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * Home's hello: two lines ("Good evening", then what the agents are up to) and the user's agents as a
 * living cast around them ([GreetingCastStage]): a physics sim settles the mascots toward the
 * container's corner, the busiest nearest, never over the lines or the page's other guarded rows;
 * they can be dragged about and tapped for their stats. Nothing is scripted: presence, pointer, taps, typing and the connection go
 * into the greeting's reducer ([com.letta.mobile.data.home.greeting.GreetingPlay]) and each actor plays
 * the intent it gives back. The Baken mark joins the row only once the host can draw the real one.
 */
@Composable
internal fun HomeGreeting(cast: GreetingCast, options: HomeGreetingOptions, hydrating: Boolean, modifier: Modifier = Modifier) {
    val scene = rememberGreetingScene()
    GreetingInputs(scene, options, hydrating)
    GreetingClock(scene)
    // Home provides the page's guards; a greeting drawn on its own still guards its own lines.
    val guards = LocalCastGuards.current ?: remember { CastGuards() }
    BoxWithConstraints(modifier.fillMaxWidth().testTag(HomeGreetingTags.GREETING)) {
        val liveCount = plazaLiveCount(maxWidth)
        // Keep the same faces mounted for a stable cast, even during waves and pointer changes.
        val visible by remember(scene) { derivedStateOf { scene.state.actors.mapTo(mutableSetOf()) { it.id } } }
        val reduced = scene.state.reducedMotion
        val live = remember(scene, liveCount, visible, reduced) { scene.state.plazaLiveIds(liveCount) }
        CompositionLocalProvider(LocalCastGuards provides guards, LocalPlazaLive provides live) {
            GreetingCastStage(scene, cast, Modifier.fillMaxWidth()) {
                GreetingText(cast, options)
            }
        }
    }
}

/** Feeds the reducer the app's state that is not per agent: the link, loading, motion, typing, the arrival. */
@Composable
private fun GreetingInputs(scene: GreetingScene, options: HomeGreetingOptions, hydrating: Boolean) {
    val registry = LocalMascotRegistry.current
    val reduced = LocalReducedMotion.current
    LaunchedEffect(scene, reduced) { scene.send(GreetingInput.ReducedMotion(reduced)) }
    LaunchedEffect(scene, options.connection) { scene.send(GreetingInput.Connection(options.connection)) }
    LaunchedEffect(scene, hydrating) { scene.send(GreetingInput.Hydrating(hydrating)) }
    LaunchedEffect(scene) {
        scene.send(GreetingInput.Arrived(returning = GreetingLaunch.booted))
        GreetingLaunch.booted = true
    }
    TypingWatch(scene, registry)
}

/** A run of [agent]'s that ends while Home shows is a moment its neighbours react to. */
@Composable
internal fun RunEndings(scene: GreetingScene, registry: MascotIdentityRegistry, agent: AgentId) {
    val tally = registry.greetingRunTally(agent)
    val seen = remember(agent) { arrayOfNulls<GreetingRunTally>(1) }
    LaunchedEffect(scene, tally) {
        val was = seen[0]
        seen[0] = tally
        if (was == null) return@LaunchedEffect
        if (tally.ok > was.ok) scene.send(GreetingInput.RunFinished(agent.value, ok = true))
        if (tally.notOk > was.notOk) scene.send(GreetingInput.RunFinished(agent.value, ok = false))
    }
}

/**
 * The composer's keystroke count is a plain counter (typing must not recompose anything), so it is
 * sampled a few times a second; a pause of [TYPING_QUIET] ends the typing.
 */
@Composable
private fun TypingWatch(scene: GreetingScene, registry: MascotIdentityRegistry) {
    LaunchedEffect(scene, registry) {
        var seen = registry.composerKeystrokes
        var quiet = 0
        while (true) {
            delay(TYPING_POLL)
            val now = registry.composerKeystrokes
            if (now != seen) {
                seen = now
                quiet = 0
                scene.send(GreetingInput.Typing(true))
            } else if (scene.state.typing && ++quiet * TYPING_POLL.inWholeMilliseconds >= TYPING_QUIET.inWholeMilliseconds) {
                scene.send(GreetingInput.Typing(false))
            }
        }
    }
}

/** "Good evening", and under it what the agents are up to. */
@Composable
private fun GreetingText(cast: GreetingCast, options: HomeGreetingOptions) {
    val registry = LocalMascotRegistry.current
    val hour = options.hour ?: remember { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).hour }
    val status = greetingStatusLine(cast.statusAgents { registry.greetingMood(AgentId(it)) })
    Column(verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.xs)) {
        // The line opens the page, so it is the page's heading (Home draws no title above it).
        Row(
            modifier = Modifier.semantics(mergeDescendants = true) { heading() }.castGuard(GUARD_LINE).testTag(HomeGreetingTags.LINE),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
        ) {
            PlazaSky(hour)
            Text(greetingLine(hour), style = MaterialTheme.typography.headlineMedium)
        }
        Text(
            status,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.castGuard(GUARD_STATUS).testTag(HomeGreetingTags.STATUS),
        )
    }
}

/** The Baken mark as the lineup's smallest member: an actor the cast looks at, answering hover and taps. */
@Composable
internal fun GreetingMark(scene: GreetingScene, size: Dp, modifier: Modifier) {
    val mark by remember(scene) { derivedStateOf { scene.state.markIntent } }
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    LaunchedEffect(scene, hovered) {
        when {
            hovered -> scene.send(GreetingInput.PointerOver(GreetingTarget.Mark))
            scene.state.pointer == GreetingTarget.Mark -> scene.send(GreetingInput.PointerOver(null))
        }
    }
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        LocalBrandMarkHost.current.Mark(
            mark,
            Modifier
                .size(size * ShellDimens.homeLineupBodyShare)
                .hoverable(hover)
                .lettaClickable(role = Role.Button, shape = MaterialTheme.shapes.small) {
                    scene.send(GreetingInput.Tapped(GreetingTarget.Mark))
                }
                .semantics { contentDescription = MARK_LABEL }
                .onGloballyPositioned { scene.place(GreetingTarget.Mark, it.boundsInWindow()) }
                .testTag(HomeGreetingTags.MARK),
        )
    }
}

private const val MARK_LABEL = "Baken"
private const val GUARD_LINE = "greeting-line"
private const val GUARD_STATUS = "greeting-status"
private val TYPING_POLL = 250.milliseconds
private val TYPING_QUIET = 1_500.milliseconds
