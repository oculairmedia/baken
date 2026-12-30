package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.nodeIdOfSecretKey
import ca.oculair.baken.data.node.core.device.DevicePins
import ca.oculair.baken.data.node.core.device.JoiningDevice
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir

/** A first setup that stopped before owner.json was saved must not block every later start. */
class JoinedOwnerStoreTest {
    @TempDir lateinit var temp: Path

    private val pins by lazy { DevicePins(nodeIdOfSecretKey(ByteArray(32) { 1 }), nodeIdOfSecretKey(ByteArray(32) { 2 })) }
    private val server by lazy { JoinedServer(pins, "b".repeat(64), "ticket", "unused") }

    @BeforeEach
    fun needsCore() = assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run this")

    private fun <T> withRoot(use: (JoinedRoot) -> T): T = JoinedRoot.open(temp, create = true).use(use)

    @Test
    fun anEmptyDeviceFolderIsReplaced(): Unit = withRoot { root ->
        Files.createDirectory(root.path.resolve("device"))
        val (_, device) = JoinedOwnerStore(root).open(server)
        assertEquals(device.pins, JoiningDevice.reopen(root.path.resolve("device").toFile(), pins, server.genesis, device.pins).pins)
    }

    @Test
    fun aFinishedDeviceWithoutOwnerFileIsReplaced(): Unit = withRoot { root ->
        val (_, first) = JoinedOwnerStore(root).open(server)
        Files.delete(root.path.resolve("owner.json"))
        val (_, second) = JoinedOwnerStore(root).open(server)
        assertTrue(first.pins != second.pins)
    }

    @Test
    fun aDeviceThatMayHaveBeenSentIsKept(): Unit = withRoot { root ->
        val store = JoinedOwnerStore(root)
        val (_, device) = store.open(server)
        store.beforeRedeem()
        Files.delete(root.path.resolve("owner.json"))
        assertFailsWith<IllegalStateException> { JoinedOwnerStore(root).open(server) }
        assertEquals(device.pins, JoiningDevice.reopen(root.path.resolve("device").toFile(), pins, server.genesis, device.pins).pins)
    }
}
