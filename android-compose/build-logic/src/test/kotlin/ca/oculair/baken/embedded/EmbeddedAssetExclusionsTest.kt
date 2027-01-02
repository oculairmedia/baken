package ca.oculair.baken.embedded

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

/**
 * letta-mobile-m0zpv: drives the production [PrepareEmbeddedLettaCodeAssetsTask.copyNodeModules] (not a
 * re-applied filter), so dropping its `exclude(HOST_ONLY_NODE_MODULES)` or the build-only excludes
 * fails here.
 */
class EmbeddedAssetExclusionsTest {
    @TempDir
    lateinit var root: File

    @Test
    fun `staging excludes host binaries cursor worker and duplicate wasm but retains android fallback`() {
        val nested = "@letta-ai/letta-code/node_modules"
        val excluded = listOf(
            "@letta-ai/letta-code/cursor-worker.js",
            "$nested/@cursor/sdk/dist/esm/index.js",
            "$nested/@cursor/sdk-darwin-arm64/binary",
            "$nested/@cursor/sdk-darwin-x64/binary",
            "$nested/@cursor/sdk-linux-arm64/binary",
            "$nested/@cursor/sdk-linux-x64/binary",
            "$nested/@cursor/sdk-win32-x64/binary",
            "$nested/@img/sharp-freebsd-wasm32/node_modules/@img/sharp-wasm32/sharp.wasm",
            "$nested/@img/sharp-webcontainers-wasm32/node_modules/@img/sharp-wasm32/sharp.wasm",
            "$nested/@img/sharp-wasm32/sharp.wasm",
            "$nested/@img/sharp-libvips-linuxmusl-arm64/lib.so",
            "$nested/@img/sharp-libvips-linux-ppc64/lib.so",
            "$nested/@img/sharp-libvips-linux-s390x/lib.so",
            "$nested/@img/sharp-libvips-linux-riscv64/lib.so",
            "$nested/@img/sharp-linuxmusl-x64/sharp.node",
            "$nested/@img/sharp-win32-ia32/sharp.node",
            "$nested/.bin/rg",
            "$nested/.bin/pi-ai",
            ".bin/letta",
            "@babel/core/lib/index.js",
            "$nested/openai/src/client.ts",
            "$nested/openai/client.d.mts",
            "$nested/openai/CHANGELOG.md",
            "npm/docs/content/index.md",
            "npm/man/man1/npm.1",
            "$nested/@google/genai/dist/web/index.mjs",
            "$nested/@google/genai/dist/index.cjs",
            "$nested/@google/genai/dist/index.mjs",
            "$nested/react-dom/cjs/react-dom-client.production.js",
            "$nested/@pierre/diffs/dist/worker/worker-portable.js",
        )
        val kept = listOf(
            "@letta-ai/letta-code/lcp-patches.status",
            "@img/sharp-wasm32/sharp.wasm", "@letta-ai/letta-code/letta.js",
            "$nested/@google/genai/dist/node/index.cjs", "$nested/@google/genai/dist/node/index.mjs",
            "$nested/@pierre/diffs/dist/index.js", "$nested/@pierre/diffs/dist/ssr/index.js",
            "$nested/openai/client.js", "$nested/openai/LICENSE.md", "npm/bin/npm-cli.js",
        )
        val npmWorkDir = root.resolve("work")
        (excluded + kept).forEach { path ->
            npmWorkDir.resolve("node_modules/$path").apply { parentFile.mkdirs(); writeText("fixture") }
        }
        val assetRoot = root.resolve("assets")

        val project = ProjectBuilder.builder().withProjectDir(root.resolve("project")).build()
        project.tasks.register("prepare", PrepareEmbeddedLettaCodeAssetsTask::class.java).get()
            .copyNodeModules(npmWorkDir, assetRoot)

        val staged = assetRoot.resolve("node_modules").walkTopDown().filter(File::isFile)
            .map { it.relativeTo(assetRoot.resolve("node_modules")).invariantSeparatorsPath }.toSet()
        assertEquals(kept.toSet(), staged)
    }
}
