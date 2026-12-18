package com.letta.mobile.cli.commands.runtime

import com.letta.mobile.data.node.core.runtime.RuntimeModelProfiles
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.data.runtime.host.LocalAppServerLauncher
import com.letta.mobile.data.runtime.host.ownedLocalAppServerHost
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir

class WrapperCoreBindingsTest {
    @Test
    fun ownedRuntimeReadsTheInstalledVersionAndExplicitPatchFile(@TempDir root: File) = runTest {
        val server = LocalAppServerHost(
            launcher = LocalAppServerLauncher { _, _, _ -> error("unexpected child launch") },
            launch = { error("unexpected launch") },
            readyz = { false },
            scope = backgroundScope,
        )
        val backend = root.resolve("backend").apply { mkdirs() }
        val command = root.resolve("letta.js").apply { createNewFile() }
        root.resolve("package.json").writeText("""{"name":"@letta-ai/letta-code","version":"0.34.98"}""")
        val status = root.resolve("host.status")
        val digest = "ab".repeat(32)
        status.writeText("lcp-patches applied=3 skipped=0 ids_sha256=$digest\n")
        val bindings = WrapperCoreBindings(server, backend, command.path, status.path)
        val runtime = bindings.create()
        assertEquals(backend, runtime.backendDir())
        val info = runtime.host.info()
        assertEquals("0.34.98", info.lettaCodeVersion)
        assertEquals(digest, info.patchIdsSha256)
        status.writeText("invalid")
        assertEquals(null, runtime.host.info().patchIdsSha256)
    }

    /**
     * runtime-host-v1 RH-12a, the wrapper's composition: the owned App Server's spawn is launched with the
     * profile files the core's bindings write, and those files hold only this node's handles.
     */
    @Test
    @Timeout(60)
    fun theOwnedAppServerSpawnReadsTheNodesProfileFiles(@TempDir root: File) = runBlocking {
        assumeTrue(File("/bin/sh").canExecute(), "needs a POSIX shell")
        val operator = root.resolve("operator").apply { mkdirs() }
        val catalog = operator.resolve("catalog.json").apply { writeText("""{"main": {"name": "Main", "apiKey": "sk-SECRET"}}""") }
        val bound = operator.resolve("bindings.json").apply {
            writeText("""{"main": {"handle": "lmstudio/x-main", "model_settings": {"api_key": "sk-SECRET"}}}""")
        }
        val seen = root.resolve("seen.env")
        val script = "printf '%s\\n%s\\n' \"${'$'}LETTA_MODEL_PROFILES\" \"${'$'}LETTA_MODEL_PROFILE_BINDINGS\" > '${seen.path}'"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var spawnEnvironment: () -> Map<String, String> = ::emptyMap
        val server = ownedLocalAppServerHost(listOf("sh", "-c", script), root.resolve("backend").path, scope, { spawnEnvironment() }) {}
        val operatorEnvironment = mapOf(RuntimeModelProfiles.CATALOG_ENV to catalog.path, RuntimeModelProfiles.BINDINGS_ENV to bound.path)
        val profiles = root.resolve("core/runtime-profiles")
        val bindings = WrapperCoreBindings(server, root.resolve("backend"), "letta", null, profiles) { operatorEnvironment }
        spawnEnvironment = bindings::profileLaunchEnvironment
        try {
            val started = runCatching { server.acquire() }
            assertTrue(started.isFailure, "the script exits without serving")
            val (catalogPath, bindingsPath) = seen.readLines()
            assertEquals(profiles.resolve("model-profiles.json").absolutePath, catalogPath)
            assertEquals("""{"main":{"handle":"lmstudio/x-main"}}""", File(bindingsPath).readText())
            val environment = mapOf(RuntimeModelProfiles.CATALOG_ENV to catalogPath, RuntimeModelProfiles.BINDINGS_ENV to bindingsPath)
            assertEquals(listOf("profile/main"), RuntimeModelProfiles.runnable(environment))
            assertTrue(listOf(catalogPath, bindingsPath).none { "SECRET" in File(it).readText() })
            assertFalse(catalogPath == catalog.path || bindingsPath == bound.path, "the spawn reads the host's copies")
        } finally {
            server.close()
            scope.cancel()
        }
    }
}
