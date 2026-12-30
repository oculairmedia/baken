package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.JoiningDevice
import ca.oculair.baken.data.node.core.device.savePrivate
import ca.oculair.baken.data.node.core.parsePeerAddress
import ca.oculair.baken.data.node.devicejoin.DEVICE_JOIN
import ca.oculair.baken.data.node.devicejoin.DEVICE_RESUME
import ca.oculair.baken.data.node.devicejoin.isJoinHex
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal class JoinedServer(
    val pins: DevicePins,
    val genesis: String,
    val ticket: String,
    val coreAddress: String,
) {
    fun sameAs(other: JoinedServer) = pins == other.pins && genesis == other.genesis &&
        ticket == other.ticket && coreAddress == other.coreAddress

    fun validate() {
        require(isJoinHex(pins.shell, 64) && isJoinHex(pins.core, 64)) { "Invalid joined server pins" }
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

    fun open(server: JoinedServer?): Pair<JoinedServer, JoiningDevice> {
        if (journal.exists()) return reopen(server)
        val initial = checkNotNull(server) { "Joined server configuration required" }
        return initial to create(initial)
    }

    /**
     * An ambiguous send is resumed, never replayed automatically (DJ-2). A local CONFLICT
     * requires the operator to reconcile the old offer and confirm a fresh host offer first.
     */
    fun nextProtocol() = if (attempted.exists()) DEVICE_RESUME else DEVICE_JOIN

    fun beforeRedeem() {
        savePrivate(attempted, "attempted")
    }

    fun confirmNewOffer(device: JoiningDevice) {
        check(!device.hasCommittedReceipt()) { "Cannot replace a committed joined receipt" }
        Files.deleteIfExists(attempted.toPath())
    }

    private fun create(server: JoinedServer): JoiningDevice {
        discardUnsavedDevice()
        val home = Files.createDirectory(deviceHome).toFile()
        val device = JoiningDevice.create(home, server.pins, server.genesis)
        savePrivate(journal, Json.encodeToString(Saved.serializer(), Saved(server, device.pins)))
        return device
    }

    /** A setup cut off before owner.json was saved never sent its keys: they can go. After an attempt they must stay. */
    private fun discardUnsavedDevice() {
        check(root.owned && !attempted.exists()) { "Joined setup needs a look: it may already have been sent" }
        if (Files.isDirectory(deviceHome, LinkOption.NOFOLLOW_LINKS)) {
            Files.walk(deviceHome).use { tree -> tree.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    private fun reopen(server: JoinedServer?): Pair<JoinedServer, JoiningDevice> {
        val saved = Json.decodeFromString(Saved.serializer(), journal.readText())
        check(server == null || saved.server.sameAs(server)) {
            "Joined server configuration changed"
        }
        val pinned = saved.server
        pinned.validate()
        return pinned to JoiningDevice.reopen(deviceHome.toFile(), pinned.pins, pinned.genesis, saved.device)
    }

    @Serializable
    private class Saved(val server: JoinedServer, val device: DevicePins)
}
