package ca.oculair.baken.data.plugin.host

import ca.oculair.baken.data.canvas.CanvasOp
import ca.oculair.baken.data.canvas.CanvasRelayHost
import ca.oculair.baken.data.canvas.HostCanvasBackend
import ca.oculair.baken.data.canvas.HostCanvasCaller
import ca.oculair.baken.data.canvas.HostCanvasEntry
import ca.oculair.baken.data.canvas.InMemoryCanvasRelayStore
import ca.oculair.baken.data.canvas.InMemoryHostCanvasDirectory
import ca.oculair.baken.data.canvas.mount.lookup.HostCanvasMount
import ca.oculair.baken.data.canvas.mount.lookup.HostCanvasMountLookup
import ca.oculair.baken.data.controller.extras.identity.CallerIdentity
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.plugin.host.PluginHostRig.Companion.PLUGIN_ID
import ca.oculair.baken.data.plugin.host.PluginHostRig.Companion.catalog
import ca.oculair.baken.data.plugin.host.PluginHostRig.Companion.place
import ca.oculair.baken.plugin.api.PluginEmit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Documents CURRENT behaviour, pending an owner decision: plugin placement inherits the canvas mount grant of the
 * call it is attributed to, when that call is verified (its scope vouched for by the host or runtime). A plugin called by agent A in
 * conversation A, which is mounted on agent B's board, places on B's board, and so does that plugin's later
 * background emit (attributed to the last caller once no call is in flight). The grant still follows the live mount:
 * once the mount is gone, the same emit lands on A's own board. A call whose scope is only claimed inherits nothing.
 * If the owner decides placement must not inherit the grant, this test changes with that decision.
 */
class PluginPlacementMountGrantTest {
    private val store = InMemoryCanvasRelayStore()
    private val directory = InMemoryHostCanvasDirectory()

    @Volatile private var mounted: CanvasId? = null

    private val backend = HostCanvasBackend(
        CanvasRelayHost(store, hostId = { "host-1" }),
        store,
        directory,
        kinds = catalog,
        mounts = HostCanvasMountLookup<HostCanvasCaller> { caller ->
            mounted?.takeIf { caller.conversationId == CONVERSATION_A }?.let { HostCanvasMount.Mounted(it.value) } ?: HostCanvasMount.None
        },
    )
    private val board = CallerBoard(backend)
    private var nextId = 0
    private val placement = PlacementCompiler(PLUGIN_ID, catalog, backend, board, PluginRefusals(), newIdSuffix = { "e${++nextId}" })

    @Test
    fun aPluginCallFromAMountedConversationPlacesOnTheMountedBoardIncludingLaterBackgroundEmits() = runTest {
        val othersBoard = backend.create(HostCanvasCaller(AGENT_B, CONVERSATION_B), "Agent B's board")
        mounted = othersBoard.id

        val call = board.begin(HostCanvasCaller(AGENT_A, CONVERSATION_A, identity = CallerIdentity.VERIFIED))
        placement.emit(PluginEmit(place = listOf(place()), callId = call.value))
        board.end(call)
        assertEquals(1, placedOn(othersBoard), "the call's emit lands on the board mounted for its conversation")

        // Background work after the call ended: an untagged emit is attributed to the last caller.
        placement.emit(PluginEmit(place = listOf(place())))
        assertEquals(2, placedOn(othersBoard), "a background emit inherits the same mount grant")

        // The grant follows the live mount: unmounted, the same late emit lands on agent A's own board.
        mounted = null
        placement.emit(PluginEmit(place = listOf(place()), callId = call.value))
        assertEquals(2, placedOn(othersBoard))
        val own = checkNotNull(directory.forConversation(ca.oculair.baken.data.model.ConversationId(CONVERSATION_A)))
        assertTrue(placedOn(own) >= 1)
    }

    @Test
    fun aPluginCallWithAClaimedScopeInheritsNoMountGrant() = runTest {
        val othersBoard = backend.create(HostCanvasCaller(AGENT_B, CONVERSATION_B), "Agent B's board")
        mounted = othersBoard.id

        val call = board.begin(HostCanvasCaller(AGENT_A, CONVERSATION_A, identity = CallerIdentity.CLAIMED))
        placement.emit(PluginEmit(place = listOf(place()), callId = call.value))
        board.end(call)

        assertEquals(0, placedOn(othersBoard), "a claimed scope never reaches the board mounted for it")
        val own = checkNotNull(directory.forConversation(ca.oculair.baken.data.model.ConversationId(CONVERSATION_A)))
        assertEquals(1, placedOn(own))
    }

    private suspend fun placedOn(entry: HostCanvasEntry): Int =
        store.readAfter(entry.topic, 0L).map { it.op }.filterIsInstance<CanvasOp.BatchOp>().size

    private companion object {
        const val AGENT_A = "agent-a"
        const val AGENT_B = "agent-b"
        const val CONVERSATION_A = "conv-a"
        const val CONVERSATION_B = "conv-b"
    }
}
