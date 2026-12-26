package ca.oculair.baken.data.controller.node.iroh.push

import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import ca.oculair.baken.data.controller.node.iroh.restrictOwnerOnly
import ca.oculair.baken.data.serialization.LettaJson
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Atomically stores one owner-only registration per paired endpoint. */
internal class FilePushSubscriptionStore(stateDirectory: Path) : PushSubscriptionStore {
    private val file = stateDirectory.resolve("webpush-subscriptions.json")

    override fun get(peerEndpoint: String): WebPushSubscription? =
        AtomicJsonFile.withProcessLock(file) { read()[peerEndpoint] }

    override fun list(): List<WebPushSubscription> = AtomicJsonFile.withProcessLock(file) { read().values.toList() }

    override fun upsert(subscription: WebPushSubscription) = AtomicJsonFile.withProcessLock(file) {
        val current = read()
        if (current.size >= MAX_SUBSCRIPTIONS && subscription.peerEndpointId !in current) {
            throw PushSubscriptionCapacityExceeded()
        }
        write(current + (subscription.peerEndpointId to subscription))
    }

    override fun delete(peerEndpoint: String): Boolean = removeWhen(peerEndpoint) { true }

    override fun deleteIfCurrent(subscription: WebPushSubscription): Boolean =
        removeWhen(subscription.peerEndpointId) { it == subscription }

    private fun removeWhen(peerEndpoint: String, matches: (WebPushSubscription) -> Boolean): Boolean =
        AtomicJsonFile.withProcessLock(file) {
            val current = read()
            val registration = current[peerEndpoint]?.takeIf(matches) ?: return@withProcessLock false
            write(current - registration.peerEndpointId)
            true
        }

    private fun read(): Map<String, WebPushSubscription> {
        val text = readOwnerOnlyPushFile(file) ?: return emptyMap()
        val registrations = decodePushState<List<WebPushSubscription>>(text)
        val keyed = registrations.associateBy(WebPushSubscription::peerEndpointId)
        check(keyed.size == registrations.size && keyed.size <= MAX_SUBSCRIPTIONS) { "Invalid push subscription store" }
        return keyed
    }

    private fun write(current: Map<String, WebPushSubscription>) {
        writeOwnerOnlyPushFile(file, LettaJson.persisted.encodeToString(current.values.toList()))
    }

    private companion object {
        const val MAX_SUBSCRIPTIONS = 64
    }
}

internal class PushSubscriptionCapacityExceeded : IllegalStateException("Push subscription capacity exceeded")

internal inline fun <reified T> decodePushState(text: String): T = try {
    LettaJson.persisted.decodeFromString<T>(text)
} catch (_: kotlinx.serialization.SerializationException) {
    error("Invalid persisted Web Push state")
}

internal fun readOwnerOnlyPushFile(file: Path): String? {
    if (Files.notExists(file, NOFOLLOW_LINKS)) return null
    check(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Invalid push state file" }
    restrictOwnerOnly(file)
    return String(Files.readAllBytes(file), Charsets.UTF_8)
}

internal fun writeOwnerOnlyPushFile(file: Path, text: String) {
    IrohSecretKeyStores.writeOwnerOnly(file, text, requireAtomicMove = true)
    IrohSecretKeyStores.syncParentDirectory(file)
}
