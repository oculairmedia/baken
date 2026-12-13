package com.letta.mobile.cli.commands

import com.letta.mobile.cli.commands.a2a.UnixMailboxWakePort
import com.letta.mobile.data.mailbox.MailboxMessageKey
import com.letta.mobile.data.mailbox.MailboxWakeResult
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

@EnabledOnOs(OS.LINUX)
class MailboxWakeBridgeTest {
    @Test
    fun `only a private socket receives the wake key and returns a receipt`(@TempDir dir: Path) = runBlocking {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        val token = Files.writeString(dir.resolve("token"), "t".repeat(64))
        val socket = dir.resolve("wake.sock")
        val key = MailboxMessageKey("recipient", "sender", "msg")
        val attached = java.util.concurrent.atomic.AtomicBoolean()
        val port = UnixMailboxWakePort(socket.toFile(), token.toFile()) { received, conversation ->
            assertEquals(key, received)
            assertEquals("default", conversation)
            attached.compareAndSet(false, true)
        }
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
            server.bind(UnixDomainSocketAddress.of(socket))
            Files.setPosixFilePermissions(token, PosixFilePermissions.fromString("rw-r--r--"))
            assertEquals(MailboxWakeResult.NO_CONTEXT, port.wakeAuthorizedExistingContext(key))
            Files.setPosixFilePermissions(token, PosixFilePermissions.fromString("rw-------"))
            val reply = async(Dispatchers.IO) {
                server.accept().use { peer ->
                    val line = Channels.newInputStream(peer).bufferedReader().readLine()
                    val request = Json.parseToJsonElement(line).jsonObject
                    assertEquals("\"mailbox_interactive_v1\"", request["op"].toString())
                    assertEquals(setOf("op", "token", "agentId", "messageKey"), request.keys)
                    Channels.newOutputStream(peer).write("{\"status\":\"prepared\",\"conversationId\":\"default\"}\n".toByteArray())
                }
            }
            try {
                assertEquals(MailboxWakeResult.WOKEN, port.wakeAuthorizedExistingContext(key))
                assertEquals(true, attached.get())
                reply.await()
            } finally {
                server.close()
            }
        }
    }
}
