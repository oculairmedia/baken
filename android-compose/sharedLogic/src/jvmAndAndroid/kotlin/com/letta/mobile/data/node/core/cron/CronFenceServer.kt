package com.letta.mobile.data.node.core.cron

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.serialization.LettaJson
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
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

        private const val OP = "cron_fence_v1"
        private const val TOKEN_BYTES = 32
        private const val READ_TIMEOUT_MS = 2_000
        private const val MAX_REQUEST_BYTES = 64 * 1024
        private const val MAX_IDS = 256

        /** Binds a loopback port, writes the announcement into [backend] and serves [fence] in [scope]. */
        fun start(fence: CronPlacementFence, backend: File, scope: CoroutineScope, pid: Long): CronFenceServer {
            val listener = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(TOKEN_BYTES).also(SecureRandom()::nextBytes))
            val announcement = File(backend, FILE_NAME)
            try {
                announce(announcement, listener.localPort, token, pid)
            } catch (e: IOException) {
                listener.close()
                throw e
            }
            val job = scope.launch(Dispatchers.IO) { serve(listener, fence, token) }
            return CronFenceServer(announcement, listener, job)
        }

        private fun announce(file: File, port: Int, token: String, pid: Long) {
            val text = buildJsonObject {
                put("v", 1)
                put("port", port)
                put("token", token)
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

        private suspend fun serve(listener: ServerSocket, fence: CronPlacementFence, token: String) {
            while (!listener.isClosed) {
                val peer = try {
                    runInterruptible { listener.accept() }
                } catch (_: SocketException) {
                    return
                }
                peer.use { answer(it, fence, token) }
            }
        }

        private suspend fun answer(peer: Socket, fence: CronPlacementFence, token: String) {
            val reply = try {
                peer.soTimeout = READ_TIMEOUT_MS
                val line = runInterruptible { readLine(peer) } ?: return
                reply(line, fence, token)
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

        /** RH-3b.2: one request to its answer. */
        internal suspend fun reply(line: String, fence: CronPlacementFence, token: String): JsonObject {
            val request = CronFenceRequest.parse(line, token) ?: return decision("denied")
            if (request.action == SETTLE) {
                fence.settle(request.session, request.ids)
                return decision("ok")
            }
            return when (val answer = fence.ask(request.session, AgentId(request.agent), request.ids)) {
                CronFenceAnswer.Admit -> decision("admit")
                is CronFenceAnswer.Skip -> buildJsonObject {
                    put("decision", "skip")
                    put("reason", answer.reason)
                }
            }
        }

        private fun decision(value: String) = buildJsonObject { put("decision", value) }

        private const val BACKLOG = 16
        private const val SETTLE = "settle"
        private val ACTIONS = setOf("admit", "start", SETTLE)

        /** A request, validated: its token matches and every field has its type. */
        private class CronFenceRequest(val session: String, val action: String, val agent: String, val ids: List<String>) {
            companion object {
                fun parse(line: String, expected: String): CronFenceRequest? {
                    val value = runCatching { LettaJson.wire.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
                    val text = { key: String -> (value[key] as? JsonPrimitive)?.takeIf { it.isString }?.content }
                    val authorized = value["op"] == JsonPrimitive(OP) && text("token")?.let { sameToken(it, expected) } == true
                    return if (authorized) fields(text, value["occurrence_ids"] as? JsonArray) else null
                }

                /** The request's fields, each of its type; null when any is missing or malformed. */
                private fun fields(text: (String) -> String?, occurrences: JsonArray?): CronFenceRequest? {
                    val session = text("session")?.takeIf(String::isNotBlank) ?: return null
                    val agent = text("agent_id")?.takeIf(String::isNotBlank) ?: return null
                    val action = text("action")?.takeIf { it in ACTIONS } ?: return null
                    val ids = occurrences?.let(::texts)?.takeIf { it.size in 1..MAX_IDS }
                    return ids?.let { CronFenceRequest(session, action, agent, it) }
                }

                private fun texts(array: JsonArray): List<String>? {
                    val values = array.mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
                    return values.takeIf { it.size == array.size }
                }

                private fun sameToken(actual: String, expected: String) =
                    MessageDigest.isEqual(actual.encodeToByteArray(), expected.encodeToByteArray())
            }
        }
    }
}
