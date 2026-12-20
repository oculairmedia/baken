package ca.oculair.baken.ui.memory

import ca.oculair.baken.data.memory.MemoryGraphEdge
import ca.oculair.baken.data.memory.MemoryGraphEdgeKind
import ca.oculair.baken.data.memory.MemoryGraphNode
import ca.oculair.baken.data.memory.MemoryGraphNodeKind
import ca.oculair.baken.data.memory.graph.MemoryGraphBounds
import ca.oculair.baken.data.memory.graph.MemoryGraphLayout
import ca.oculair.baken.data.memory.graph.MemoryGraphPoint
import ca.oculair.baken.data.memory.graph.MemoryPageState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val MAX_LEAVES = 8
private const val OUTER_GAP = 110f
internal const val EXTERNAL_PREFIX = "external-memory:"
internal const val TOPIC_PREFIX = "external-memory:topic:"

internal fun MemoryPageState.withExternalMemory(paths: List<String>, detail: Boolean = false): MemoryPageState {
    val root = "agent:${parity.memory.selectedAgentId}"
    val center = layout[root] ?: return this
    if (paths.isEmpty() || !view.isKindEnabled(MemoryGraphNodeKind.Memory) || view.node(root) == null) return this
    val leaves = externalLeaves(paths, if (detail) MAX_LEAVES * 4 else MAX_LEAVES)
    val links = leaves.map { MemoryGraphEdge("link:${it.id}", root, it.id, "On demand", MemoryGraphEdgeKind.Remembers) }
    val degrees = view.degreeById + leaves.associate { it.id to 1 } + (root to view.degreeOf(root) + leaves.size)
    val expanded = view.copy(nodes = view.nodes + leaves, edges = view.edges + links, degreeById = degrees)
    val positions = layout.positions.toMutableMap()
    val radius = layout.fileOrbitRadius()
    leaves.forEachIndexed { index, leaf ->
        val angle = 2 * PI * index / leaves.size
        positions[leaf.id] = MemoryGraphPoint(center.x + radius * cos(angle).toFloat(), center.y + radius * sin(angle).toFloat())
    }
    return copy(view = expanded, layout = MemoryGraphLayout(positions, MemoryGraphBounds.of(positions.values)))
}

/** One ring for projection, live constraints and the first fit, even before files arrive. */
internal fun MemoryGraphLayout.fileOrbitRadius(): Float {
    val primary = MemoryGraphBounds.of(positions.filterKeys { !it.startsWith(EXTERNAL_PREFIX) }.values)
    return maxOf(primary.width, primary.height) / 2 + OUTER_GAP
}

private fun externalLeaves(paths: List<String>, limit: Int): List<MemoryGraphNode> {
    val groups = paths.groupBy { if (paths.size <= limit || limit > MAX_LEAVES) it else it.substringBeforeLast('/', it) }
    val leaves = groups.entries.sortedByDescending { it.value.size }.take(limit).map { (folder, members) ->
        if (members.size == 1) {
            val path = members.first()
            MemoryGraphNode(EXTERNAL_PREFIX + path, "↗ ${path.substringAfterLast('/')}", path, MemoryGraphNodeKind.Memory)
        } else {
            val title = "${folder.substringAfterLast('/')} · ${members.size}"
            MemoryGraphNode(TOPIC_PREFIX + folder + "/", title, folder, MemoryGraphNodeKind.Memory)
        }
    }
    if (groups.size <= limit) return leaves
    return leaves + MemoryGraphNode(EXTERNAL_PREFIX, "All ${paths.size} files", "Deferred", MemoryGraphNodeKind.Memory)
}
