package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.device.savePrivate
import ca.oculair.baken.data.node.core.parsePeerAddress
import ca.oculair.baken.data.node.devicejoin.DEVICE_JOIN
import ca.oculair.baken.data.node.devicejoin.DEVICE_RESUME
import ca.oculair.baken.data.node.devicejoin.isJoinHex
import java.nio.file.Files
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal class JoinedServer(
    val pins: DevicePins,
    val genesis: String,
    val ticket: String,
    val coreAddress: String,
) {
    fun validate() {
        require(isJoinHex(genesis, 64)) { "Invalid joined genesis" }
        require(ticket.isNotBlank()) { "Missing joined shell ticket" }
        val match = runCatching { parsePeerAddress(coreAddress).nodeId == pins.core }.getOrDefault(false)
        require(match) { "Joined core address does not match its pin" }
    }
}

internal class JoinedOwnerStore(private val root: JoinedRoot) {
    private val journal = root.path.resolve("owner.json").toFile()
    private val deviceHome = root.path.resolve("device")
    private val attempted = root.path.resolve("join-attempted").toFile()

    fun open(server: JoinedServer) = if (journal.exists()) reopen(server) else create(server)

    fun nextProtocol(): String {
        if (attempted.exists()) return DEVICE_RESUME
        // Persist intent before any redemption can leave this process; never redeem twice.
        savePrivate(attempted, "attempted")
        return DEVICE_JOIN
    }

    private fun create(server: JoinedServer): JoiningDevice {
        val home = Files.createDirectory(deviceHome).toFile()
        val device = JoiningDevice.create(home, server.pins, server.genesis)
        savePrivate(journal, Json.encodeToString(Saved.serializer(), Saved(server, device.pins)))
        return device
    }

    private fun reopen(server: JoinedServer): JoiningDevice {
        val saved = Json.decodeFromString(Saved.serializer(), journal.readText())
        check(Json.encodeToString(JoinedServer.serializer(), saved.server) == Json.encodeToString(JoinedServer.serializer(), server)) {
            "Joined server configuration changed"
        }
        return JoiningDevice.reopen(deviceHome.toFile(), server.pins, server.genesis, saved.device)
    }

    @Serializable
    private class Saved(val server: JoinedServer, val device: DevicePins)
}
