package ca.oculair.baken.data.node.joinwriter.turn

import ca.oculair.baken.data.controller.node.iroh.deltaEndsRun
import ca.oculair.baken.data.controller.node.iroh.journalTerminalDelta
import ca.oculair.baken.data.controller.node.iroh.journalUserEchoDelta
import ca.oculair.baken.data.node.carrier.HolderTurnFrame
import ca.oculair.baken.data.node.carrier.turn.HolderRecordKey
import ca.oculair.baken.data.runtime.StreamTextFrameSource
import ca.oculair.baken.data.runtime.admitsParentStreamDelta
import ca.oculair.baken.data.runtime.messageText
import ca.oculair.baken.data.runtime.stringField
import ca.oculair.baken.data.runtime.turnStreamIdentityFor
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal class JoinedRecordTurn(
    private val source: DiskHolderRecords,
    val request: HolderTurnFrame.Request,
    private val redact: (String) -> String,
) {
    private val key = HolderRecordKey(request.agent, request.conversation, request.epoch)
    private val identity = turnStreamIdentityFor(request.messageIdentity.value)
    private val snapshots = HolderTextSnapshots({ System.nanoTime() / 1_000_000L }) { source.append(key, request.id, it) }
    private var started = false
    private var terminal = false
    private var echoed = false

    fun begin() {
        source.begin(key, request.id)
        started = true
    }

    fun accepted() {
        if (echoed) return
        val echo = journalUserEchoDelta(request.messageIdentity, JsonPrimitive(request.text))
        append(identity.stampDelta(echo))
        echoed = true
    }

    fun observe(received: AppServerReceivedFrame) {
        if (terminal) return
        when (val frame = received.frame) {
            is AppServerInboundFrame.StreamDelta -> observeDelta(received, frame)
            is AppServerInboundFrame.TurnFinished -> {
                if (frame.clientMessageIds.isNotEmpty() && request.messageIdentity.value !in frame.clientMessageIds) return
                accepted()
                append(frame.journalTerminalDelta())
            }
            else -> Unit
        }
    }

    private fun observeDelta(received: AppServerReceivedFrame, frame: AppServerInboundFrame.StreamDelta) {
        val delta = frame.delta as? JsonObject ?: return
        val parent = frame.subagentId == null && admitsParentStreamDelta(delta, frame.runtime)
        if (!parent || delta.stringField("message_type") == "user_message") return
        val stamped = identity.stamp(received.raw.toString(), StreamTextFrameSource.AppServerDelta) ?: return
        val body = AppServerProtocol.json.parseToJsonElement(stamped).jsonObject["delta"] as? JsonObject ?: return
        accepted()
        recordDelta(body)
    }

    private fun recordDelta(body: JsonObject) {
        val type = body.stringField("message_type")
        val logical = body.stringField("logical_message_id")
        val text = body.messageText()
        if (type !in TEXT_TYPES) return append(body)
        if (logical != null && text != null) {
            snapshots.offer(logical, redact(body.toString()), text.length)
        } else {
            append(body)
        }
    }

    fun waitMs(): Long? = snapshots.waitMs()

    fun flushDue() = snapshots.flushDue()

    private fun append(body: JsonObject) {
        snapshots.flush()
        source.append(key, request.id, redact(body.toString()))
        terminal = deltaEndsRun(body)
    }

    fun close() {
        if (!started) return
        try {
            snapshots.flush()
        } catch (_: HolderRecordCapacity) {
            java.util.logging.Logger.getLogger(JoinedRecordTurn::class.java.name).warning("Joined holder record capacity reached")
        } finally {
            source.close(key, request.id, terminal)
        }
    }

    private companion object {
        val TEXT_TYPES = setOf("assistant_message", "reasoning_message", "hidden_reasoning_message")
    }
}
