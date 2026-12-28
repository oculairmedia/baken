package ca.oculair.baken.data.node.scratch

import ca.oculair.baken.data.node.core.ScratchWriter
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import ca.oculair.baken.data.node.core.cron.CronSession
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.joinwriter.JoinedWriter
import ca.oculair.baken.data.node.joinwriter.beforeRelease
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

class JoinedCronSessionTest {
    @TempDir lateinit var root: File

    @Test
    fun firstAndReplacementUsePinnedSession(): Unit = runTest {
        val bootstrap = root.resolve("membership").apply { writeText("ab".repeat(32) + "\n00\n") }
        val identity = "01".repeat(32)
        // The writer creates its own folder below root; the reservation must open that one.
        val prepared = ScratchWriter(root, bootstrap, identity).backend.parentFile
        val reservation = ScratchWriter.reserved(prepared, bootstrap, identity) {}
        val bindings = Bindings(backgroundScope, reservation.backend).apply { reserve(reservation, emptyMap()) }
        val fence = bindings.create().cronFence
        val sessions = mutableListOf<String>()
        var running = false
        val writer = JoinedWriter("fake", { true }, { true }, { true }) {
            check(!running)
            val session = bindings.profileLaunchEnvironment().getValue("BAKEN_SCRATCH_CRON_SESSION")
            assertTrue(fence.trySettle(CronSession(session), emptyList()))
            sessions += session
            running = true
            AutoCloseable { running = false }
        }
        writer.use {
            it.start { true }
            it.beforeRelease {}
            it.start { true }
        }
        assertEquals(2, sessions.size)
        assertEquals(sessions.first(), sessions.last())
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
