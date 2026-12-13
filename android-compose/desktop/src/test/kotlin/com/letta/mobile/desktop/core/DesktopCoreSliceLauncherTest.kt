package com.letta.mobile.desktop.core

import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.core.ffi.nodeIdOfSecretKey
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStore
import com.letta.mobile.data.node.core.CoreSliceLaunch
import com.letta.mobile.data.node.core.CoreSliceLauncher
import com.letta.mobile.data.node.core.DesktopPlatformSignals
import com.letta.mobile.data.node.core.NoRuntimeHost
import com.letta.mobile.data.node.core.PlatformSignals
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The desktop core slice: the flag is off unless asked for, and, where `baken_core` is built
 * (Gradle passes `bakenCore.libraryDir` when `core/target/ffi-release` holds it), the flag path
 * loads it, starts a node and reads node.info. Elsewhere, including CI's Kotlin jobs, the native
 * case is skipped.
 */
class DesktopCoreSliceLauncherTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir: File = Files.createTempDirectory("desktop-core-slice").toFile()

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test
    fun theDesktopKeepsTheSliceStoreApart() {
        assertTrue(DesktopCoreSliceLauncher(DesktopPlatformSignals(emptyFlow()).signals).dataDir().path.endsWith("core-slice"))
    }

    @Test
    fun theSliceIsOffUnlessTheFlagAsksForIt() {
        File(dir, "baken_core.dll").writeText("")
        assertFalse(CoreSliceLaunch.from(null, null, dir.path, "Windows 11").requested)
        assertFalse(CoreSliceLaunch.from("false", "0", dir.path, "Windows 11").requested)
        assertTrue(CoreSliceLaunch.from("true", null, dir.path, "Windows 11").requested)
        assertTrue(CoreSliceLaunch.from(null, "1", dir.path, "Windows 11").requested)
        assertEquals(File(dir, "baken_core.dll"), CoreSliceLaunch.from("true", null, dir.path, "Windows 11").library)
        assertNull(CoreSliceLaunch.from("true", null, dir.path, "Linux").library)
        assertNull(CoreSliceLaunch.from("true", null, null, "Windows 11").library)
    }

    @Test
    fun theFlagPathStartsACoreNodeAndReadsNodeInfo(): Unit = runBlocking {
        val libraryDir = System.getProperty("bakenCore.libraryDir")
        assumeTrue(libraryDir != null, "baken_core is not built; build core-ffi with the ffi-release profile to run this.")
        val launch = CoreSliceLaunch.from("true", null, libraryDir, System.getProperty("os.name"))
        val library = assertNotNull(launch.library)
        val key = ByteArray(KEY_BYTES) { 7 }

        val launcher = object : CoreSliceLauncher() {
            override fun keys(): IrohSecretKeyStore = FixedIrohSecretKeyStore(key)
            override fun host(): RuntimeHost = NoRuntimeHost()
            override fun signals(): PlatformSignals = DesktopPlatformSignals(emptyFlow()).signals
            override fun dataDir(): File = dir
        }
        val report = launcher.run(library, scope)

        assertEquals(nodeIdOfSecretKey(key), report.nodeHex)
        assertEquals(1u, report.info.schema)
        assertEquals("unknown", report.info.lettaCodeVersion)
        assertTrue(report.info.os in setOf("windows", "linux"), report.info.os)
        assertTrue("store" in report.info.capabilities, report.infoLine())
        assertTrue(report.timings.startMs >= 0 && report.timings.firstInfoMs >= 0, report.timings.line())
    }

    private companion object {
        const val KEY_BYTES = 32
    }
}
