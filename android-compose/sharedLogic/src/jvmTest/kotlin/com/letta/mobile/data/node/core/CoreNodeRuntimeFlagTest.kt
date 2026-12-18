package com.letta.mobile.data.node.core

import com.letta.mobile.data.node.core.runtime.CoreRuntimeInfo
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import com.letta.mobile.data.node.info.RuntimePatchSetSource
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.data.runtime.host.LocalAppServerLauncher
import java.io.File
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

/**
 * runtime-host-v1 RH-13: with the core flag off the desktop never builds the core's runtime, so no
 * library loads and no backend lock is taken; with it on, the core node gets the platform's runtime.
 */
class CoreNodeRuntimeFlagTest {
    @TempDir
    lateinit var directory: Path

    private var previous: String? = null

    @BeforeTest
    fun saveFlag() {
        previous = System.getProperty(FLAG)
    }

    @AfterTest
    fun restoreFlag() {
        previous?.let { System.setProperty(FLAG, it) } ?: System.clearProperty(FLAG)
    }

    @Test
    fun withTheFlagOffNoRuntimeIsBuiltAndNoLockTaken() = runTest {
        // The property wins over BAKEN_CORE_NODE, so this holds whatever the environment says.
        System.setProperty(FLAG, "off")
        var built = 0
        var ran = false
        var bound: CoreIdentityProcess? = null

        withCoreIdentity(FixedIrohSecretKeyStore(KEY), idleSignals(), { built++; runtime() }) {
            ran = true
            bound = it
        }

        assertTrue(ran)
        assertNull(bound)
        assertEquals(0, built)
        assertFalse(File(backend(), LOCK_FILE).exists())
    }

    @Test
    fun withTheFlagOnTheCoreNodeGetsThePlatformRuntime() = runTest {
        System.setProperty(FLAG, "identity")
        var built = 0
        var bound: CoreIdentityProcess? = null

        withCoreIdentity(FixedIrohSecretKeyStore(KEY), idleSignals(), { built++; runtime() }) { bound = it }

        assertNotNull(bound)
        assertEquals(1, built)
        // Building is not starting: nothing loads the library or locks the backend until start().
        assertFalse(File(backend(), LOCK_FILE).exists())
    }

    @Test
    fun theCronFenceIsWithdrawnOnlyAfterTheNativeNodeHasStopped() = runTest {
        val order = mutableListOf<String>()
        stopThenWithdraw({ order += "native stopped" }) { order += "fence withdrawn" }
        assertEquals(listOf("native stopped", "fence withdrawn"), order)

        order.clear()
        runCatching { stopThenWithdraw({ error("native stop failed") }) { order += "fence withdrawn" } }
        assertEquals(listOf("fence withdrawn"), order, "a failed stop still withdraws the fence")
    }

    private fun idleSignals() = PlatformSignals(emptyFlow(), emptyFlow())

    private fun backend(): File = directory.resolve("backend").toFile()

    private fun TestScope.runtime() = CoreNodeRuntime(
        appServer = LocalAppServerHost(
            launcher = LocalAppServerLauncher { _, _, _ -> error("not launched in this test") },
            launch = { error("not launched in this test") },
            readyz = { false },
            scope = backgroundScope,
        ),
        launchBackendDir = ::backend,
        turns = TurnLedgerRegistry(),
        info = CoreRuntimeInfo({ null }, RuntimePatchSetSource.Unknown, ::emptyList)::current,
    )

    private companion object {
        const val FLAG = "baken.coreNode"
        const val LOCK_FILE = ".baken-node.lock"
        val KEY = ByteArray(32) { 3 }
    }
}
