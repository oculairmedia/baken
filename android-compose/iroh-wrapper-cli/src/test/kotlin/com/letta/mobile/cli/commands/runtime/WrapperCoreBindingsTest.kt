package com.letta.mobile.cli.commands.runtime

import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.data.runtime.host.LocalAppServerLauncher
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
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
}
