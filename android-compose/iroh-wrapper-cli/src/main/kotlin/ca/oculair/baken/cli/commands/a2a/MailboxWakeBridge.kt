package ca.oculair.baken.cli.commands.a2a

import ca.oculair.baken.data.mailbox.MailboxMessageKey
import ca.oculair.baken.data.mailbox.MailboxWakePort
import ca.oculair.baken.data.mailbox.MailboxWakeResult
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Host-local client for the Node mailbox wake service. The service resolves the trusted recipient
 * binding itself; this client sends no conversation ID or mailbox content.
 */
internal class UnixMailboxWakePort(
    private val socketPath: File,
    private val tokenFile: File,
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    private val notifyChat: suspend (MailboxMessageKey, String) -> Boolean,
) : MailboxWakePort {
    override suspend fun wakeAuthorizedExistingContext(message: MailboxMessageKey): MailboxWakeResult = withContext(Dispatchers.IO) {
        if (!socketPath.isSocketPathSafe() || !tokenFile.isTokenFileSafe()) return@withContext MailboxWakeResult.NO_CONTEXT
        val token = runCatching { tokenFile.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
            ?.takeIf { it.length in 32..256 } ?: return@withContext MailboxWakeResult.NO_CONTEXT
        val request = buildJsonObject {
            put("op", "mailbox_interactive_v1")
            put("token", token)
            put("agentId", message.recipientAgentId)
            put("messageKey", "${message.senderAgentId}:${message.msgId}")
        }.toString()
        val prepared = UnixMailboxWakeTransport.request(socketPath, request, timeoutMillis)
        val binding = runCatching { Json.parseToJsonElement(requireNotNull(prepared)).jsonObject }.getOrNull()
        val conversation = (binding?.get("conversationId") as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeIf { it.isString && it.content.isNotBlank() }?.content
        if (binding?.get("status") != kotlinx.serialization.json.JsonPrimitive("prepared") || conversation == null) {
            return@withContext MailboxWakeResult.NO_CONTEXT
        }
        val attached = try {
            notifyChat(message, conversation)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
        if (attached) MailboxWakeResult.WOKEN else MailboxWakeResult.NO_CONTEXT
    }

    private fun File.isSocketPathSafe(): Boolean = runCatching {
        val dir = toPath().parent
        Files.isDirectory(dir, NOFOLLOW_LINKS) && !Files.isSymbolicLink(toPath()) &&
            Files.getPosixFilePermissions(dir, NOFOLLOW_LINKS) == PosixFilePermissions.fromString("rwx------") &&
            Files.getOwner(dir, NOFOLLOW_LINKS) == Files.getOwner(toPath(), NOFOLLOW_LINKS) && path.length < 100
    }.getOrDefault(false)

    private fun File.isTokenFileSafe(): Boolean = runCatching {
        parentFile == socketPath.parentFile && Files.isRegularFile(toPath(), NOFOLLOW_LINKS) && length() in 32..256 &&
            Files.getOwner(toPath(), NOFOLLOW_LINKS) == Files.getOwner(parentFile.toPath(), NOFOLLOW_LINKS) &&
            Files.getPosixFilePermissions(toPath(), NOFOLLOW_LINKS) == PosixFilePermissions.fromString("rw-------")
    }.getOrDefault(false)

    private companion object { const val DEFAULT_TIMEOUT_MILLIS = 1_000 }
}

/** JVM-only Unix-domain request/response transport. Every failure is unavailable to the caller. */
internal object UnixMailboxWakeTransport {
    fun request(socket: File, request: String, timeoutMillis: Int): String? = runCatching {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.configureBlocking(false)
            channel.connect(UnixDomainSocketAddress.of(socket.toPath()))
            waitUntil(timeoutMillis) { channel.finishConnect() }
            writeFully(channel, ByteBuffer.wrap((request + "\n").toByteArray(StandardCharsets.UTF_8)), timeoutMillis)
            readLine(channel, timeoutMillis)
        }
    }.getOrNull()

    private fun writeFully(channel: SocketChannel, bytes: ByteBuffer, timeoutMillis: Int) {
        waitUntil(timeoutMillis) {
            if (!bytes.hasRemaining()) return@waitUntil true
            channel.write(bytes)
            !bytes.hasRemaining()
        }
    }

    private fun readLine(channel: SocketChannel, timeoutMillis: Int): String {
        val output = ArrayList<Byte>()
        val buffer = ByteBuffer.allocate(256)
        waitUntil(timeoutMillis) {
            buffer.clear()
            when (val count = channel.read(buffer)) {
                -1 -> true
                0 -> false
                else -> {
                    buffer.flip()
                    repeat(count) {
                        val value = buffer.get()
                        if (value == '\n'.code.toByte()) return@waitUntil true
                        if (output.size >= MAX_RESPONSE_BYTES) throw IllegalStateException("mailbox wake response too large")
                        output += value
                    }
                    false
                }
            }
        }
        return output.toByteArray().toString(StandardCharsets.UTF_8)
    }

    private inline fun waitUntil(timeoutMillis: Int, attempt: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis.coerceAtLeast(1) * 1_000_000L
        while (!attempt()) {
            if (System.nanoTime() >= deadline) throw java.net.SocketTimeoutException("mailbox wake timeout")
            Thread.sleep(5)
        }
    }

    private const val MAX_RESPONSE_BYTES = 4 * 1024
}
