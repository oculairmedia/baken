package com.letta.mobile.ui.shell.pages.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.letta.mobile.data.home.HomeAgentRef
import com.letta.mobile.data.home.greeting.GreetingCastMember
import com.letta.mobile.data.home.greeting.GreetingInput
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.ui.mascot.LocalMascotRegistry
import com.letta.mobile.ui.mascot.MascotIdentityRegistry
import com.letta.mobile.ui.mascot.greetingMood
import com.letta.mobile.ui.shell.pages.home.cast.CastBody
import com.letta.mobile.ui.shell.pages.home.cast.CastField
import com.letta.mobile.ui.shell.pages.home.cast.CastGuards
import com.letta.mobile.ui.shell.pages.home.cast.CastTuning
import com.letta.mobile.ui.shell.pages.home.cast.KuiverCastPhysics
import com.letta.mobile.ui.shell.pages.home.cast.LocalCastGuards
import com.letta.mobile.ui.shell.pages.home.cast.MascotCastSim
import com.letta.mobile.ui.shell.tokens.ShellDimens
import com.letta.mobile.ui.theme.LettaMotionTokens
import com.letta.mobile.ui.theme.LocalReducedMotion

/**
 * The greeting's container: its [lines] at the top, a band under them, and the living cast over the
 * whole of it. The container is whatever room the page gives the greeting (the band on a phone, the
 * band and the room beside the lines on a wide page); the cast fills it and never leaves it.
 */
@Composable
internal fun GreetingCastStage(scene: GreetingScene, cast: GreetingCast, modifier: Modifier, lines: @Composable () -> Unit) {
    var frame by remember { mutableStateOf(Rect.Zero) }
    val sim = remember(scene) { MascotCastSim(KuiverCastPhysics(castTuning())) }
    Box(modifier.onGloballyPositioned { frame = it.boundsInWindow() }) {
        Column {
            lines()
            if (cast.agents.isNotEmpty()) Spacer(Modifier.height(GreetingStageHeight + ShellDimens.homeCastGap))
        }
        if (cast.agents.isNotEmpty() && frame.width > 0f) {
            CastLayer(CastStage(scene, cast, frame, sim), Modifier.matchParentSize().testTag(HomeGreetingTags.STAGE))
        }
    }
}

/** What every actor on the stage shares: the greeting [scene], the [cast], the container's window [frame] and the [sim]. */
private class CastStage(val scene: GreetingScene, val cast: GreetingCast, val frame: Rect, val sim: MascotCastSim)

/**
 * The cast over the container. Kuiver (behind [MascotCastSim]) settles the crew toward the
 * container's bottom-left corner, the busiest today nearest it, clear of every guard on the page
 * that reaches into the container (the greeting's lines, the running row, Recent, the rail). Only the
 * agents that found room are the reducer's cast, so its neighbours are the ones the user sees.
 */
@Composable
private fun CastLayer(stage: CastStage, modifier: Modifier) {
    val scene = stage.scene
    val registry = LocalMascotRegistry.current
    val guards = LocalCastGuards.current
    val density = LocalDensity.current
    val sim = stage.sim
    val huddled by remember(scene) { derivedStateOf { scene.state.connection.unsettled && !scene.state.reducedMotion } }
    val members = lineupMembers(stage.cast.agents, registry, LocalBrandMarkHost.current.available)
    val bodies = members.map { castBody(it, stage.cast) }
    BoxWithConstraints(modifier) {
        val field = CastField(maxWidth.value, maxHeight.value, localGuards(guards, stage.frame, density), huddled)
        LaunchedEffect(sim, bodies, field) { sim.update(bodies, field) }
        val spots = sim.spots
        val onStage = members.filter { !it.mark && it.id in spots }.map { GreetingCastMember(it.id, registry.greetingMood(AgentId(it.id))) }
        LaunchedEffect(scene, onStage) { scene.send(GreetingInput.Cast(onStage)) }
        members.forEach { member ->
            val spot = spots[member.id] ?: return@forEach
            key(member.id) { CastActor(member, spot, stage) }
        }
    }
}

/**
 * One member on the stage: it fades in where the sim put it (quick, no travel), then settles to each
 * new spot with a critically damped spring (no bounce), follows the hand exactly while dragged, and
 * settles back into the sim when let go. A tapped agent opens its stats card here, so the card
 * anchors to the mascot.
 */
@Composable
private fun CastActor(member: LineupMember, spot: Offset, stage: CastStage) {
    val sim = stage.sim
    val trait = remember(member) { LineupTrait.of(member) }
    val reduced = LocalReducedMotion.current
    val position = remember { Animatable(spot, Offset.VectorConverter) }
    val shown = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(Unit) { shown.animateTo(1f, tween(LettaMotionTokens.ENTER_MILLIS)) }
    LaunchedEffect(spot) {
        if (reduced || sim.isHeld(member.id)) position.snapTo(spot) else position.animateTo(spot, SETTLE)
    }
    Box(
        Modifier
            .offset { IntOffset(position.value.x.dp.roundToPx(), position.value.y.dp.roundToPx()) }
            .size(trait.size)
            .castDrag(member.id, sim)
            .zIndex(if (member.busy || sim.isHeld(member.id)) 1f else 0f)
            .graphicsLayer {
                val scale = ShellDimens.homeCastEnterScale + (1f - ShellDimens.homeCastEnterScale) * shown.value
                alpha = shown.value
                scaleX = scale
                scaleY = scale
                rotationZ = trait.tilt
            },
    ) {
        if (member.mark) {
            GreetingMark(stage.scene, trait.size, Modifier)
        } else {
            val agent = stage.cast.agents.first { it.id == member.id }
            RunEndings(stage.scene, LocalMascotRegistry.current, AgentId(agent.id))
            GreetingMascot(agent, stage.scene, trait.size)
            if (stage.scene.statsFor == agent.id) {
                GreetingMascotStats(agent, stage.cast.fleet[agent.id]) { stage.scene.statsFor = null }
            }
        }
    }
}

/** Dragging the mascot takes it out of the sim and holds it under the hand; letting go hands it back. */
private fun Modifier.castDrag(id: String, sim: MascotCastSim): Modifier = pointerInput(id, sim) {
    var hand = Offset.Zero
    detectDragGestures(
        onDragStart = {
            hand = sim.spots[id] ?: Offset.Zero
            sim.hold(id, hand)
        },
        onDragEnd = { sim.release(id) },
        onDragCancel = { sim.release(id) },
    ) { change, drag ->
        change.consume()
        hand += drag / density
        sim.hold(id, hand)
    }
}

/** The page's guards that reach into the container, in the container's dp. */
private fun localGuards(guards: CastGuards?, frame: Rect, density: Density): List<Rect> {
    guards ?: return emptyList()
    return guards.rects.values
        .filter { it.overlaps(frame) }
        .map { rect ->
            val local = rect.translate(-frame.left, -frame.top)
            Rect(local.left / density.density, local.top / density.density, local.right / density.density, local.bottom / density.density)
        }
        .sortedWith(compareBy({ it.top }, { it.left }))
}

/**
 * A member as a body for the sim. Its activity is today's conversation updates, and an agent busy
 * right now outranks every quiet one, so whoever is doing the most stands nearest the corner.
 */
internal fun castBody(member: LineupMember, cast: GreetingCast): CastBody {
    val updates = cast.updatesToday[member.id] ?: 0
    val activity = if (member.busy) BUSY_ACTIVITY + updates else updates
    return CastBody(member.id, LineupTrait.of(member).size.value, ShellDimens.homeLineupBodyShare, activity)
}

/** The cast's spacing, from the shell's tokens. */
internal fun castTuning(): CastTuning = CastTuning(
    gap = ShellDimens.homeCastGap.value,
    huddleGap = ShellDimens.homeCastHuddleGap.value,
    guardMargin = ShellDimens.homeCastGuardMargin.value,
    step = ShellDimens.homeCastSearchStep.value,
)

/** The members the stage offers the sim: the crew, and the mark among them once it can draw. */
internal fun lineupMembers(agents: List<HomeAgentRef>, registry: MascotIdentityRegistry, withMark: Boolean): List<LineupMember> {
    val crew = agents.map { LineupMember(it.id, busy = registry.greetingMood(AgentId(it.id)).busy) }
    if (!withMark) return crew
    // The mark stands among the crew, a couple of places in, never first.
    return crew.toMutableList().apply { add(minOf(MARK_PLACE, size), LineupMember(MARK_ID, mark = true)) }
}

/** A settle with no overshoot: the sim's moves end soft and never bounce. */
private val SETTLE = spring<Offset>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)

/** Busy now counts for more than any day's updates. */
private const val BUSY_ACTIVITY = 1_000_000

internal const val MARK_ID = "baken-mark"
private const val MARK_PLACE = 2
