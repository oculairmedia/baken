package ca.oculair.baken.data.node.managed.turn

import ca.oculair.baken.data.node.carrier.HOLDER_RECORD_FRAME_BYTES
import ca.oculair.baken.data.node.carrier.device.HolderLink
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import ca.oculair.baken.data.node.carrier.turn.HolderRecordPlacement
import ca.oculair.baken.data.node.carrier.turn.HolderRecordSink
import ca.oculair.baken.data.node.carrier.turn.classifyHolderPlacement
import ca.oculair.baken.data.node.carrier.turn.serveHolderRecords
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.device.GenerationHost
import ca.oculair.baken.data.node.core.device.JournalPhase
import ca.oculair.baken.data.node.core.device.snapshot
import ca.oculair.baken.data.node.carrier.turn.NoticeHolder
import kotlinx.coroutines.CancellationException

internal class ManagedHolderRecords(private val core: CoreNodeHandle, private val sink: HolderRecordSink) {
    suspend fun receive(link: HolderLink, host: GenerationHost) = link.records { stream ->
        serveHolderRecords({ stream.readFrame(HOLDER_RECORD_FRAME_BYTES) }, {
            stream.writeFrame(it, HOLDER_RECORD_FRAME_BYTES)
        }, sink, NoticeHolder(link.peer)) { key -> placement(host, link.peer, key) }
    }

    private suspend fun placement(host: GenerationHost, peer: String, key: HolderRecordKey): HolderRecordPlacement {
        val state = host.snapshot()
        val binding = state.peer?.takeIf { state.phase == JournalPhase.COMMITTED && it.shell == peer }
            ?: return HolderRecordPlacement.Stale
        val row = try { core.placement(key.agent) } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        val accepting = row != null && row.holderNodeId == binding.core && row.state in ACCEPTING
        return classifyHolderPlacement(row?.epochN, key.epoch, binding.core, row?.epochClaimant, accepting)
    }

    private companion object {
        val ACCEPTING = setOf("active", "moving")
    }
}
