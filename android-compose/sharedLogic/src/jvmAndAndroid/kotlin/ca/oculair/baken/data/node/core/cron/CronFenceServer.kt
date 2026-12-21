package ca.oculair.baken.data.node.core.cron

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.serialization.LettaJson
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Serves a [CronPlacementFence] to the App Server on loopback and announces it in the backend directory
 * (runtime-host-v1 RH-3b.1): `<backend>/.baken-cron-fence.json` = `{"v":1,"port","token","pid"}`, owner-only. One
 * JSON line in, one JSON line out (RH-3b.2). [close] removes the announcement, so a backend no core governs is
 * never fenced by a stale file.
 */
internal class CronFenceServer private constructor(
    private val announcement: File,
    private val listener: ServerSocket,
    private val job: Job,
) : AutoCloseable {
    /** The loopback port the fence listens on. */
    val port: Int get() = listener.localPort

    override fun close() {
        announcement.delete()
        try {
            listener.close()
        } catch (_: IOException) {
            // Already closed; the serving loop ends either way.
        }
        job.cancel()
    }

    companion object {
        /** The announcement's name in the backend directory; node-local housekeeping. */
        const val FILE_NAME = ".baken-cron-fence.json"

        private const val READ_TIMEOUT_MS = 2_000
        private const val MAX_REQUEST_BYTES = 64 * 1024
        private const val MAX_CONCURRENT = 16

        /** Binds a loopback port, writes the announcement into [backend] and serves [fence] in [scope]. */
        fun start(fence: CronPlacementFence, backend: File, scope: CoroutineScope, pid: Long): CronFenceServer {
            val listener = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
            val token = CronFenceToken.random()
            val announcement = File(backend, FILE_NAME)
            try {
                announce(announcement, listener.localPort, token, pid)
            } catch (e: IOException) {
                listener.close()
                throw e
            }
            val responder = CronFenceResponder(fence, token)
            val job = scope.launch(Dispatchers.IO) { serve(listener, responder) }
            return CronFenceServer(announcement, listener, job)
        }

        private fun announce(file: File, port: Int, token: CronFenceToken, pid: Long) {
            val text = buildJsonObject {
                put("v", 1)
                put("port", port)
                put("token", token.value)
                put("pid", pid)
            }.toString()
            val temp = File(file.parentFile, "${file.name}.$pid.tmp")
            temp.delete()
            temp.createNewFile()
            ownerOnly(temp)
            temp.writeText(text)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }

        private fun ownerOnly(file: File) {
            runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------")) }
                .onFailure {
                    file.setReadable(false, false)
                    file.setWritable(false, false)
                    file.setReadable(true, true)
                    file.setWritable(true, true)
                }
        }

        /**
         * Each request is answered on its own coroutine, so one agent's slow gate read never delays another agent's
         * answer or a settle. At most [MAX_CONCURRENT] are answered at once; the rest wait for a slot, and every
         * request is bounded by the read timeout and the fence's own gate-read limit.
         */
        private suspend fun serve(listener: ServerSocket, responder: CronFenceResponder) = coroutineScope {
            val slots = Semaphore(MAX_CONCURRENT)
            while (!listener.isClosed) {
                val peer = try {
                    runInterruptible { listener.accept() }
                } catch (_: SocketException) {
                    break
                }
                val handler = launch { peer.use { slots.withPermit { answer(it, responder) } } }
                handler.invokeOnCompletion { cause -> if (cause != null) runCatching { peer.close() } }
            }
        }

        private suspend fun answer(peer: Socket, responder: CronFenceResponder) {
            val reply = try {
                peer.soTimeout = READ_TIMEOUT_MS
                val line = runInterruptible { readLine(peer) } ?: return
                responder.reply(line)
            } catch (_: IOException) {
                return
            }
            try {
                peer.getOutputStream().write((reply.toString() + "\n").encodeToByteArray())
            } catch (_: IOException) {
                // The scheduler gave up waiting; it treats a missing answer as placement_unavailable.
            }
        }

        private fun readLine(peer: Socket): String? {
            val input = peer.getInputStream()
            val bytes = java.io.ByteArrayOutputStream()
            while (bytes.size() < MAX_REQUEST_BYTES) {
                val byte = input.read()
                if (byte < 0) return null
                if (byte == '\n'.code) return bytes.toString(Charsets.UTF_8.name())
                bytes.write(byte)
            }
            return null
        }

        private const val BACKLOG = 16
    }
}

/** The secret a request must carry, from the announcement. */
@JvmInline
internal value class CronFenceToken(val value: String) {
    fun matches(candidate: String): Boolean = MessageDigest.isEqual(candidate.encodeToByteArray(), value.encodeToByteArray())

    companion object {
        private const val BYTES = 32

        fun random(): CronFenceToken {
            val bytes = ByteArray(BYTES).also(SecureRandom()::nextBytes)
            return CronFenceToken(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
        }
    }
}

/** RH-3b.2: answers one request line for [fence], if it carries [token]. */
internal class CronFenceResponder(private val fence: CronPlacementFence, private val token: CronFenceToken) {
    suspend fun reply(line: String): JsonObject {
        val request = CronFenceRequest.parse(line, token) ?: return decision("denied")
        if (request.action == CronFenceAction.SETTLE) {
            return decision(if (fence.trySettle(request.session, request.ids)) "ok" else "denied")
        }
        return when (val answer = fence.ask(request.session, request.agent, request.ids)) {
            CronFenceAnswer.Admit -> decision("admit")
            is CronFenceAnswer.Skip -> buildJsonObject {
                put("decision", "skip")
                put("reason", answer.reason.wire)
            }
        }
    }

    private fun decision(value: String) = buildJsonObject { put("decision", value) }
}

/** What a request asks of the fence (RH-3b.2). */
private enum class CronFenceAction(val wire: String) {
    ADMIT("admit"),
    START("start"),
    SETTLE("settle"),
    ;

    companion object {
        fun of(wire: String?): CronFenceAction? = entries.firstOrNull { it.wire == wire }
    }
}

/** A request, validated: its token matches and every field has its type. */
private class CronFenceRequest(
    val session: CronSession,
    val action: CronFenceAction,
    val agent: AgentId,
    val ids: List<CronOccurrenceId>,
) {
    companion object {
        private const val OP = "cron_fence_v1"
        private const val MAX_IDS = 256

        fun parse(line: String, expected: CronFenceToken): CronFenceRequest? {
            val value = runCatching { LettaJson.wire.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
            val fields = Fields(value)
            val authorized = value["op"] == JsonPrimitive(OP) && fields.text("token")?.let(expected::matches) == true
            return if (authorized) fields.request() else null
        }
    }

    /** The typed fields of one request object. */
    private class Fields(private val value: JsonObject) {
        fun text(key: String): String? = (value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        private fun nonBlank(key: String): String? = text(key)?.takeIf(String::isNotBlank)

        fun request(): CronFenceRequest? {
            val session = nonBlank("session")?.let(::CronSession) ?: return null
            val agent = nonBlank("agent_id")?.let(::AgentId) ?: return null
            val action = CronFenceAction.of(text("action")) ?: return null
            return ids()?.let { CronFenceRequest(session, action, agent, it) }
        }

        private fun ids(): List<CronOccurrenceId>? {
            val array = value["occurrence_ids"] as? JsonArray ?: return null
            val ids = array.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
            return ids.takeIf { it.size == array.size && it.size in 1..MAX_IDS }?.map(::CronOccurrenceId)
        }
    }
}

