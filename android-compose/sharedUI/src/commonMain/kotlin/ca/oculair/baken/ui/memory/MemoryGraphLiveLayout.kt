package ca.oculair.baken.ui.memory

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.memory.MemoryGraphNode
import ca.oculair.baken.data.memory.MemoryGraphNodeKind
import ca.oculair.baken.data.memory.MemoryParityItem
import ca.oculair.baken.data.memory.MemoryParityState
import ca.oculair.baken.data.memory.graph.MemoryGraphBounds
import ca.oculair.baken.data.memory.graph.MemoryGraphLayout
import ca.oculair.baken.data.memory.graph.MemoryGraphPoint
import ca.oculair.baken.data.memory.graph.MemoryGraphTuning
import ca.oculair.baken.data.memory.graph.MemoryGraphTunings
import ca.oculair.baken.data.memory.graph.MemoryGraphView
import kotlin.math.sqrt
import kotlinx.coroutines.channels.Channel

/**
 * The positions the memory graph draws and hit-tests against, moved by [MemoryGraphPhysics].
 * A conflated wake channel starts a per-frame loop only while the simulation is hot (a bloom, a
 * drag, nodes added); once it settles the loop parks, so a still graph does no work per frame.
 */
@Stable
internal class MemoryGraphLiveLayout(initial: MemoryGraphLayout = MemoryGraphLayout()) {
    var layout: MemoryGraphLayout by mutableStateOf(initial)
        private set

    private var physics: MemoryGraphPhysics? = null
    private val follower = MemoryGraphFollower()
    private var goal = initial
    private var steppedAt = NOT_STEPPED

    fun openingFrame(target: MemoryGraphLayout) = physics?.openingFrame(target) ?: target

    /** Park only once the last physics step has actually reached the display. */
    val isSettled: Boolean get() = physics?.isHot != true && layout == goal
    private val wakes = Channel<Unit>(Channel.CONFLATED)

    // What the simulation was last built over, so a new tuning can rebuild it in place.
    private var view: MemoryGraphView? = null
    private var target = MemoryGraphLayout()
    private var looks: Map<String, MemoryNodeLook> = emptyMap()
    private var motion = true
    private var tuning = MemoryGraphTuning()
    private var reheatRequest: Int? = null

    /** Rebuild the simulation for a new view/target, keeping positions of nodes already shown. */
    fun retarget(view: MemoryGraphView, target: MemoryGraphLayout, looks: Map<String, MemoryNodeLook>, motion: Boolean) {
        this.view = view
        this.target = target
        this.looks = looks
        this.motion = motion
        rebuild(reheat = false)
    }

    /**
     * Apply [next] (a dev tuning window's change) or a new [request] to reheat: the simulation is
     * rebuilt from where every node is and set moving. The first call records unchanged defaults
     * without reheating; changed tuning takes effect immediately.
     */
    fun retune(next: MemoryGraphTuning, request: Int) {
        val first = reheatRequest == null
        val changed = next != tuning
        val requested = request != reheatRequest
        if (!changed && !requested) return
        tuning = next
        reheatRequest = request
        if (!first || changed) rebuild(reheat = true)
    }

    private fun rebuild(reheat: Boolean) {
        val shown = view ?: return
        // A rebuild during the easing tail must not discard its remaining destination.
        val coast = physics?.isHot == false && motion
        val previous = (if (coast) goal else layout).takeUnless { it.isEmpty }
        val next = MemoryGraphPhysics.create(
            view = shown,
            target = target,
            radiusOf = { id -> looks[id]?.radius ?: MemoryNodeLooks.SMALL_RADIUS },
            start = MemoryGraphPhysicsStart(
                previous = previous,
                bloom = true,
                motion = motion,
                tuning = tuning,
                reheat = reheat,
                continuingAlpha = physics?.continuingAlpha,
            ),
        )
        physics = next
        goal = next.snapshot()
        layout = if (coast && next.motion) displayedStart(goal) else goal
        follower.retain(layout)
        steppedAt = NOT_STEPPED
        wake()
    }

    private fun displayedStart(next: MemoryGraphLayout): MemoryGraphLayout {
        val points = next.positions.mapValues { (id, seed) -> layout[id] ?: seed }
        return MemoryGraphLayout(points, MemoryGraphBounds.of(points.values))
    }

    /** Hold node [id] at [point] (layout space) while the rest follow. */
    fun drag(id: String, point: MemoryGraphPoint) {
        val sim = physics ?: return
        if (layout[id] == null) return
        sim.pin(id, point)
        follower.pin(id)
        val points = layout.positions + (id to point)
        layout = MemoryGraphLayout(points, MemoryGraphBounds.of(points.values))
        goal = sim.snapshot()
        steppedAt = NOT_STEPPED
        wake()
    }

    fun endDrag() {
        physics?.release()
        wake()
    }

    /** The solver supplies destinations at its own rate; drawing follows them every frame. */
    suspend fun run() {
        while (true) {
            wakes.receive()
            while (!isSettled) {
                val now = withFrameNanos { it }
                stepIfDue(now)
                layout = follower.advance(layout, goal)
            }
        }
    }

    private fun stepIfDue(now: Long) {
        val sim = physics ?: return
        if (!sim.isHot) return
        val interval = stepIntervalNanos()
        if (steppedAt != NOT_STEPPED && now - steppedAt < interval) return
        sim.tick()
        goal = sim.snapshot()
        // Carry sub-frame remainder but do not catch up a backlog after a slow frame.
        steppedAt = if (steppedAt == NOT_STEPPED) now else maxOf(now - interval, steppedAt + interval)
    }

    /** Nanoseconds between steps; 0 steps every frame. */
    private fun stepIntervalNanos(): Long {
        val steps = tuning.stepsPerSecond
        return if (steps <= 0f) 0L else (NANOS_PER_SECOND / steps).toLong()
    }

    private fun wake() {
        if (!isSettled) wakes.trySend(Unit)
    }
}

val LocalMemoryGraphTunings = staticCompositionLocalOf<MemoryGraphTunings?> { null }

internal val LocalMemoryPositions = staticCompositionLocalOf<MutableMap<String, MemoryGraphLayout>?> { null }

/** Only retain coordinates, bounded to the last few agents in this backend generation. */
@Composable
internal fun rememberAgentLayout(agent: String?): MemoryGraphLiveLayout {
    val positions = LocalMemoryPositions.current
    val live = remember(positions, agent) { MemoryGraphLiveLayout(agent?.let { positions?.get(it) } ?: MemoryGraphLayout()) }
    DisposableEffect(live) {
        onDispose {
            if (positions != null && agent != null && !live.layout.isEmpty) {
                positions.remove(agent)
                positions[agent] = live.layout
                if (positions.size > 4) positions.remove(positions.keys.first())
            }
        }
    }
    return live
}

/** Keeps a [MemoryGraphLiveLayout] retargeted (before the next draw) whenever the graph changes. */
@Composable
internal fun rememberMemoryGraphLiveLayout(
    view: MemoryGraphView,
    target: MemoryGraphLayout,
    looks: Map<String, MemoryNodeLook>,
    motion: Boolean,
): MemoryGraphLiveLayout {
    val live = LocalGraphSession.current?.live ?: remember { MemoryGraphLiveLayout() }
    val localTunings = LocalMemoryGraphTunings.current
    val tunings = remember(localTunings) { localTunings ?: MemoryGraphTunings() }
    val tuning by tunings.current.collectAsState()
    val reheats by tunings.reheatRequests.collectAsState()
    DisposableEffect(view, target, looks, motion) {
        live.retarget(view, target, looks, motion)
        onDispose { }
    }
    LaunchedEffect(live, tuning, reheats) { live.retune(tuning, reheats) }
    LaunchedEffect(live) { live.run() }
    return live
}

/**
 * How one node reads at a glance: its [radius] (layout units ≈ dp) and, for a memory block with a
 * limit, how full it is ([usage] in 0..1).
 */
@Immutable
internal data class MemoryNodeLook(val radius: Float, val usage: Float? = null)

internal object MemoryNodeLooks {
    const val SMALL_RADIUS = 9f
    private const val ROOT_RADIUS = 22f
    private const val BLOCK_MIN_RADIUS = 8f
    private const val BLOCK_RADIUS_SPAN = 11f

    /** Blocks grow with sqrt(chars) against the biggest block, so a 4,000-char block reads big. */
    fun build(view: MemoryGraphView, memory: MemoryParityState): Map<String, MemoryNodeLook> {
        val blocks = blocksById(memory)
        val largest = blocks.values.maxOfOrNull { it.length }?.coerceAtLeast(1) ?: 1
        return view.nodes.associate { node -> node.id to lookOf(node, blocks[node.sourceItemId], largest) }
    }

    private fun lookOf(node: MemoryGraphNode, block: MemoryParityItem.MemoryBlock?, largest: Int): MemoryNodeLook = when {
        node.kind == MemoryGraphNodeKind.Agent || node.kind == MemoryGraphNodeKind.Backend -> MemoryNodeLook(ROOT_RADIUS)
        block != null -> MemoryNodeLook(
            radius = BLOCK_MIN_RADIUS + BLOCK_RADIUS_SPAN * sqrt(block.length.toFloat() / largest),
            usage = block.limit?.takeIf { it > 0 }?.let { (block.length.toFloat() / it).coerceIn(0f, 1f) },
        )
        else -> MemoryNodeLook(SMALL_RADIUS)
    }

    private fun blocksById(memory: MemoryParityState): Map<String, MemoryParityItem.MemoryBlock> =
        memory.sections.flatMap { it.items }.filterIsInstance<MemoryParityItem.MemoryBlock>().associateBy { it.id }
}

private const val NOT_STEPPED = Long.MIN_VALUE
private const val NANOS_PER_SECOND = 1_000_000_000f
