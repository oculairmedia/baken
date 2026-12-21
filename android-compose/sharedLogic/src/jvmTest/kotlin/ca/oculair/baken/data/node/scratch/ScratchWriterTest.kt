package ca.oculair.baken.data.node.scratch

import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.node.core.CoreIdentityProcess
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.ScratchWriter
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.cron.CronFenceServer
import ca.oculair.baken.data.node.core.runtime.AlwaysOnCore
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.core.runtime.HeadlessCoreNetwork
import ca.oculair.baken.data.node.placement.InputAdmission
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir

class ScratchWriterTest {
    @TempDir
    lateinit var root: File
    private val signals = PlatformSignals(emptyFlow(), emptyFlow())
    private val variable = runtimeV2.getValue("scheduler").jsonObject.text("variable")

    private fun fresh(): ScratchWriter {
        // The envelope is deliberately inert. These tests stop before native start and never use external keys.
        val bootstrap = root.resolve("membership").apply { writeText("ab".repeat(32) + "\n00\n") }
        return ScratchWriter(root, bootstrap, "01".repeat(32))
    }

    @Test
    fun isolatedReservationIsSingleUseAndCannotSwitchBackends() = runTest {
        val writer = fresh()
        val bindings = Bindings(backgroundScope, writer.backend)
        assertTrue(bindings.profileLaunchEnvironment().isEmpty())
        bindings.reserve(writer)
        assertFailsWith<IllegalStateException> { bindings.profileLaunchEnvironment() }
        bindings.create()
        val session = bindings.profileLaunchEnvironment().getValue(variable)
        assertEquals(4, UUID.fromString(session).version())
        assertFailsWith<IllegalStateException> { bindings.profileLaunchEnvironment() }
        assertFailsWith<IllegalStateException> { bindings.create() }
        val other = fresh()
        assertNotEquals(writer.backend, other.backend)
        assertFailsWith<IllegalStateException> { Bindings(backgroundScope, writer.backend).reserve(other) }
        assertFailsWith<IllegalStateException> { writer.verifyStore(other.store, "ab".repeat(32)) }
    }

    @Test
    fun desktopRefusesLoopbackAndStartsClosedUntilVerified() = runTest {
        val writer = fresh()
        val bindings = Bindings(backgroundScope, writer.backend).apply { reserve(writer) }
        val keys = FixedIrohSecretKeyStore(ByteArray(32))
        val runtime = bindings.create()
        assertFailsWith<IllegalStateException> { CoreIdentityProcess(backgroundScope, keys, root, signals, runtime) }
        val desktop = CoreIdentityProcess(backgroundScope, keys, root, signals, runtime, networked = true)
        try {
            assertTrue(desktop.reachesPeers)
            assertEquals(InputAdmission.Unavailable, desktop.placementGate.admission(scratchAgent))
        } finally {
            desktop.shutdown()
        }
    }

    @Test
    fun hostAnnouncesBeforeSpawnAndRemainsClosedWithoutCore() = runTest {
        val writer = fresh()
        val bindings = Bindings(backgroundScope, writer.backend).apply { reserve(writer) }
        val network = HeadlessCoreNetwork(root.resolve("key"), "0.0.0.0:0", true, writer.membership)
        val host = AlwaysOnCore(backgroundScope, bindings, writer.store, root.resolve("library"), signals, network)
        val announcement = writer.backend.resolve(CronFenceServer.FILE_NAME)
        try {
            assertTrue(announcement.isFile)
            val generation = bindings.profileLaunchEnvironment().getValue(variable)
            assertFalse(announcement.readText().contains(generation))
            assertEquals(InputAdmission.Unavailable, host.placement.admission(scratchAgent))
        } finally {
            host.shutdown()
        }
        assertFalse(announcement.exists())
        assertEquals(InputAdmission.Unavailable, host.placement.admission(scratchAgent))
    }

    private class Bindings(scope: CoroutineScope, val backend: File) : CoreNodeRuntimeBindings() {
        override val appServer = LocalAppServerHost(
            launcher = LocalAppServerLauncher { _, _, _ -> error("no child before reservation") },
            launch = { error("no child before reservation") }, readyz = { false }, scope = scope,
        )
        override val turns = TurnLedgerRegistry()
        override fun backendDir() = backend
        override fun lettaEntryPoint(): File? = null
        override fun launchEnvironment() = emptyMap<String, String>()
    }
}
