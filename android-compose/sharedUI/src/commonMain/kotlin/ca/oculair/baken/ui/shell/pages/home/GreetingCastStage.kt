package ca.oculair.baken.ui.shell.pages.home

import androidx.compose.animation.core.Spring
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import ca.oculair.baken.data.home.HomeAgentRef
import ca.oculair.baken.data.home.greeting.GreetingCastMember
import ca.oculair.baken.data.home.greeting.GreetingInput
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.mascot.MascotIdentityRegistry
import ca.oculair.baken.ui.mascot.greetingMood
import ca.oculair.baken.ui.shell.pages.home.cast.CastBody
import ca.oculair.baken.ui.shell.pages.home.cast.CastField
import ca.oculair.baken.ui.shell.pages.home.cast.CastFrame
import ca.oculair.baken.ui.shell.pages.home.cast.CastGuards
import ca.oculair.baken.ui.shell.pages.home.cast.CastMotion
import ca.oculair.baken.ui.shell.pages.home.cast.CastRules
import ca.oculair.baken.ui.shell.pages.home.cast.CastSlot
import ca.oculair.baken.ui.shell.pages.home.cast.MARK_ID
import ca.oculair.baken.ui.shell.pages.home.cast.CastTuning
import ca.oculair.baken.ui.shell.pages.home.cast.castBoundsInRoot
import ca.oculair.baken.ui.shell.pages.home.cast.ClusterCastPhysics
import ca.oculair.baken.ui.shell.pages.home.cast.LocalCastGuards
import ca.oculair.baken.ui.shell.pages.home.cast.MascotCastSim
import ca.oculair.baken.ui.shell.pages.home.cast.PlazaAnchors
import ca.oculair.baken.ui.shell.pages.home.cast.PlazaAnchorStorage
import ca.oculair.baken.ui.shell.tokens.ShellDimens
import ca.oculair.baken.ui.theme.LettaMotionTokens
import ca.oculair.baken.ui.theme.LocalReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext

/**
 * The greeting's container: its [lines] at the top, a band under them, and the living cast over the
 * whole of it. The container is whatever room the page gives the greeting (the band on a phone, the
 * band and the room beside the lines on a wide page); the cast fills it and never leaves it.
 *
 * Cost, by design: the sim settles off the main thread, once per batch of changes, and only when the
 * cast, the room, a guard or a hand changes; the motion asks for frames only while a mascot moves and
 * reads nothing in composition, so a settled cast does no work at all per frame and nothing here
 * recomposes while mascots move. A hidden window or a stopped page gets no frames, and Home off
 * screen is not composed, so the cast pauses with them.
 */
@Composable
internal fun GreetingCastStage(scene: GreetingScene, cast: GreetingCast, modifier: Modifier, lines: @Composable () -> Unit) {
    val anchorStorage = LocalPlazaAnchorStorage.current
    val stage = remember(scene, cast.agents.isEmpty(), anchorStorage) { CastStage(anchorStorage) }
    val density = LocalDensity.current
    Box(modifier.onGloballyPositioned { stage.place(it.castBoundsInRoot(), density) }) {
        Column {
            lines()
            if (cast.agents.isNotEmpty()) Spacer(Modifier.height(plazaHeight(cast.agents.size) + ShellDimens.homeCastGap))
        }
        if (cast.agents.isNotEmpty()) {
            CastLayer(
                CastActors(scene, cast, stage),
                Modifier.matchParentSize().testTag(HomeGreetingTags.STAGE).semantics {
                    castSettled = stage.settled
                },
            )
        }
    }
}

/**
 * The stage's working parts: the container's root [frame] (read only by flows, never in
 * composition), the [sim] that places the cast, the [motion] that draws it toward its spots, and the
 * [commands] queue the sim is driven through, so it is only ever touched by one coroutine.
 */
@Stable
internal class CastStage(private val anchorStorage: PlazaAnchorStorage? = null) {
    val frame = mutableStateOf(Rect.Zero)
    val sim = MascotCastSim(ClusterCastPhysics(castTuning()))
    var homes by mutableStateOf<Map<String, Offset>>(emptyMap())
        private set
    val friendships = anchorStorage
    var dragging by mutableStateOf(false)
    private val anchors = PlazaAnchors(runCatching { anchorStorage?.load().orEmpty() }.getOrDefault(emptyMap()))
    val motion = CastMotion(CastFrame(Spring.StiffnessMediumLow, LettaMotionTokens.ENTER_MILLIS / MILLIS_PER_SECOND))
    val commands = Channel<CastCommand>(Channel.UNLIMITED)

    /** The current field and bodies, for keeping slots inside while placement runs. */
    var field: CastField? = null
    var bodies: List<CastBody> = emptyList()
    private var enqueued by mutableStateOf(0L)
    private var completed by mutableStateOf(0L)
    val settled: Boolean get() = enqueued > 0L && enqueued == completed && !motion.moving

    fun queue(command: CastCommand) {
        if (commands.trySend(command).isSuccess) enqueued++
    }

    fun anchorPositions(): Map<String, ca.oculair.baken.ui.shell.pages.home.cast.PlazaAnchor> = anchors.positions()

    fun afterBatch(count: Int, spots: Map<String, Offset>) {
        val nextCompleted = completed + count
        if (nextCompleted != enqueued) {
            completed = nextCompleted
            return
        }
        val field = field ?: run {
            completed = nextCompleted
            return
        }
        val bodies = bodies.associateBy { it.id }
        val current = spots.mapNotNull { (id, spot) ->
            val body = bodies[id] ?: return@mapNotNull null
            if (body.tile > field.width || body.tile > field.height) return@mapNotNull null
            id to CastRules.keepInside(body, spot, field)
        }.toMap()
        homes = current
        motion.retarget(current)
        motion.constrain(this.bodies, field)
        completed = nextCompleted
    }

    /** Records a completed drag once; moves and frames never touch durable storage. */
    fun anchor(id: String, at: Offset) {
        val field = field ?: return
        val body = bodies.firstOrNull { it.id == id } ?: return
        anchors.place(id, body, at, field)
        runCatching { anchorStorage?.save(anchors.positions()) }
        queue(CastCommand.Update(bodies, field, anchors.positions()))
    }

    fun place(bounds: Rect, density: Density) {
        if (frame.value != bounds) frame.value = bounds
        val current = field ?: return
        val resized = current.copy(width = bounds.width / density.density, height = bounds.height / density.density)
        if (current == resized) return
        field = resized
        motion.constrain(bodies, resized)
        queue(CastCommand.Update(bodies, resized, anchorPositions()))
    }
}

/** A change for the sim, queued by the main thread and applied by the stage's one driver. */
internal sealed interface CastCommand {
    fun applyTo(sim: MascotCastSim)

    class Update(
        private val bodies: List<CastBody>,
        private val field: CastField,
        private val anchors: Map<String, ca.oculair.baken.ui.shell.pages.home.cast.PlazaAnchor> = emptyMap(),
    ) : CastCommand {
        override fun applyTo(sim: MascotCastSim) {
            sim.update(bodies, field)
            sim.updateAnchors(anchors)
        }
    }

    class Hold(private val id: String, private val at: Offset) : CastCommand {
        override fun applyTo(sim: MascotCastSim) = sim.hold(id, at)
    }

    class Release(private val id: String) : CastCommand {
        override fun applyTo(sim: MascotCastSim) = sim.release(id)
    }
}

/** What every actor on the stage shares: the greeting [scene], the [cast] and the [stage]. */
private class CastActors(val scene: GreetingScene, val cast: GreetingCast, val stage: CastStage)

/**
 * The cast over the container. The sim (behind [MascotCastSim]) settles the crew toward the
 * container's bottom-left corner, the busiest today nearest it, clear of every guard on the page
 * that reaches into the container (the greeting's lines, the running row, Recent, the rail). Only the
 * agents that found room are the reducer's cast, so its neighbours are the ones the user sees.
 */
@Composable
private fun CastLayer(actors: CastActors, modifier: Modifier) {
    val stage = actors.stage
    val registry = LocalMascotRegistry.current
    val members = lineupMembers(actors.cast.agents, registry, LocalBrandMarkHost.current.available)
    val reduced = LocalReducedMotion.current
    // In a window that is not in use the cast stands at its places in one frame instead of walking there.
    val snap = reduced || !ca.oculair.baken.ui.theme.LocalDecorationActive.current
    SideEffect { stage.motion.snap = snap }
    CastInputs(actors, members)
    CastDriver(stage)
    CastFrames(stage.motion)
    PlazaVisits(stage, actors.scene, reduced)
    val slots = stage.motion.slots
    val onStage = slots.filter { it.id != MARK_ID }.map { GreetingCastMember(it.id, registry.greetingMood(AgentId(it.id))) }
    LaunchedEffect(actors.scene, onStage) { actors.scene.send(GreetingInput.Cast(onStage)) }
    Box(modifier) {
        slots.forEach { slot ->
            val member = members.firstOrNull { it.id == slot.id } ?: return@forEach
            key(slot.id) { CastActor(slot, member, actors) }
        }
    }
}

/**
 * Feeds the sim the cast and the field: the container's size, the guards that reach into it and the
 * huddle, in the container's dp. Read in a flow, not in composition, and only a real change goes on
 * (scrolling moves the root rects but not the field).
 */
@Composable
private fun CastInputs(actors: CastActors, members: List<LineupMember>) {
    val guards = LocalCastGuards.current
    val density = LocalDensity.current
    val scene = actors.scene
    // Rank on arrival, not on each tool call, mood change or fleet refresh.
    val roster = members.mapTo(mutableSetOf()) { it.id }
    val bodies = rememberUpdatedState(remember(actors.stage, roster) { members.map { castBody(it, actors.cast) } })
    val huddled: State<Boolean> = remember(scene) { derivedStateOf { scene.state.connection.unsettled && !scene.state.reducedMotion } }
    LaunchedEffect(actors.stage, guards, density) {
        snapshotFlow {
            val frame = actors.stage.frame.value
            val room = frame.size / density.density
            CastField(room.width, room.height, localGuards(guards, frame, density), huddled.value) to bodies.value
        }.distinctUntilChanged().collect { (field, cast) ->
            actors.stage.field = field
            actors.stage.bodies = cast
            actors.stage.motion.constrain(cast, field)
            actors.stage.queue(CastCommand.Update(cast, field, actors.stage.anchorPositions()))
        }
    }
}

/**
 * The stage's one sim driver: takes every queued change, settles once for the batch off the main
 * thread, and hands the spots to the motion.
 */
@Composable
private fun CastDriver(stage: CastStage) {
    LaunchedEffect(stage) {
        val batch = ArrayList<CastCommand>()
        while (true) {
            batch += stage.commands.receive()
            while (true) batch += stage.commands.tryReceive().getOrNull() ?: break
            val commands = batch.toList()
            batch.clear()
            val spots = withContext(Dispatchers.Default) {
                commands.forEach { it.applyTo(stage.sim) }
                stage.sim.spots
            }
            stage.afterBatch(commands.size, spots)
        }
    }
}

/** Frames for the motion only while a mascot moves; none at all once the cast has settled. */
@Composable
private fun CastFrames(motion: CastMotion) {
    LaunchedEffect(motion) {
        while (true) {
            motion.awaitMotion()
            while (motion.moving) withFrameNanos(motion.onFrame)
        }
    }
}

/**
 * One member on the stage, drawn where its [slot] is: the slot's position is read by the offset at
 * layout and its fade by the layer at draw, so moving never recomposes it. A tapped agent opens its
 * stats card here, so the card anchors to the mascot; the stats are read only then.
 */
@Composable
private fun CastActor(slot: CastSlot, member: LineupMember, actors: CastActors) {
    val trait = remember(member) { LineupTrait.of(member) }
    val tile = rememberUpdatedState(trait.size.value)
    val scene = actors.scene
    DisposableEffect(scene, member.id) {
        onDispose { if (scene.statsFor == member.id) scene.statsFor = null }
    }
    Box(
        Modifier
            .offset { IntOffset(slot.x.floatValue.dp.roundToPx(), slot.y.floatValue.dp.roundToPx()) }
            .size(trait.size)
            .castDrag(slot, tile, actors.stage)
            .pointerInput(member.id) {
                if (!member.mark) detectTapGestures(onLongPress = { scene.statsFor = member.id })
            }
            .zIndex(if (member.busy) 1f else 0f)
            .graphicsLayer {
                val shown = slot.shown.floatValue
                val scale = ShellDimens.homeCastEnterScale + (1f - ShellDimens.homeCastEnterScale) * shown
                alpha = shown
                scaleX = scale
                scaleY = scale
                rotationZ = trait.tilt
            },
    ) {
        if (member.mark) {
            GreetingMark(scene, trait.size, Modifier)
        } else {
            val agent = actors.cast.agents.first { it.id == member.id }
            RunEndings(scene, LocalMascotRegistry.current, AgentId(agent.id))
            GreetingMascot(agent, scene, trait.size, actors.cast.openAgent)
            if (scene.statsFor == agent.id) {
                GreetingMascotStats(agent, actors.cast.fleet.firstOrNull { it.agentId == agent.id }) { scene.statsFor = null }
            }
        }
    }
}

/**
 * Dragging a mascot takes it out of the sim: the motion holds it exactly under the hand (kept inside
 * the field) at once, and the sim makes room around it off the main thread. Letting go hands it back.
 */
private fun Modifier.castDrag(slot: CastSlot, tile: State<Float>, stage: CastStage): Modifier = pointerInput(slot, stage) {
    val id = slot.id
    var hand = Offset.Zero
    fun holdAt(at: Offset) {
        val field = stage.field ?: return
        val kept = CastRules.keepInside(CastBody(id, tile.value, ShellDimens.homeLineupBodyShare, 0), at, field)
        stage.motion.hold(slot, kept)
        stage.queue(CastCommand.Hold(id, kept))
    }
    detectDragGestures(
        onDragStart = {
            stage.dragging = true
            hand = slot.position
            holdAt(hand)
        },
        onDragEnd = { release(slot, stage, persist = true) },
        onDragCancel = { release(slot, stage, persist = false) },
    ) { change, drag ->
        change.consume()
        hand += drag / density
        holdAt(hand)
    }
}

private fun release(slot: CastSlot, stage: CastStage, persist: Boolean) {
    stage.dragging = false
    if (persist) stage.anchor(slot.id, slot.position)
    stage.motion.release(slot)
    stage.queue(CastCommand.Release(slot.id))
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

/** Busy now counts for more than any day's updates. */
private const val BUSY_ACTIVITY = 1_000_000
private const val MILLIS_PER_SECOND = 1_000f

internal val CastSettledKey = SemanticsPropertyKey<Boolean>("CastSettled")
internal var SemanticsPropertyReceiver.castSettled by CastSettledKey

private const val MARK_PLACE = 2
