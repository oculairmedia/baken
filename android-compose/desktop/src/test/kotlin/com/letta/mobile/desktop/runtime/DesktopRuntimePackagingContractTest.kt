package com.letta.mobile.desktop.runtime

import com.letta.mobile.desktop.desktopProjectDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class DesktopRuntimePackagingContractTest {
    @Test
    fun `runtime versions and checksum stay pinned together`() {
        val project = desktopProjectDirectory()
        val build = project.resolve("build.gradle.kts").readText()
        val manifest = project.resolve("runtime/runtime-manifest.json").readText().trim()
        val packageJson = project.resolve("runtime/package.json").readText()
        val lockfile = project.resolve("runtime/package-lock.json").readText()

        assertEquals("{\"node\":\"24.13.1\",\"lettaCode\":\"0.29.12\"}", manifest)
        assertContains(packageJson, "\"@letta-ai/letta-code\": \"0.29.12\"")
        assertContains(lockfile, "\"node_modules/@letta-ai/letta-code\"")
        assertContains(lockfile, "\"version\": \"0.29.12\"")
        assertContains(build, "val desktopNodeVersion = \"24.13.1\"")
        assertContains(build, "val desktopLettaCodeVersion = \"0.29.12\"")
        assertContains(build, "fba577c4bb87df04d54dd87bbdaa5a2272f1f99a2acbf9152e1a91b8b5f0b279")
    }

    @Test
    fun `Windows packaging uses short paths and omits type-only assets`() {
        val build = desktopProjectDirectory().resolve("build.gradle.kts").readText()

        assertContains(build, "LETTA_DESKTOP_BUILD_DIR")
        assertContains(build, "node_modules/**/dist-types/**")
        assertContains(build, "node_modules/**/*.d.ts")
        assertContains(build, "node_modules/**/*.map")
    }
}
