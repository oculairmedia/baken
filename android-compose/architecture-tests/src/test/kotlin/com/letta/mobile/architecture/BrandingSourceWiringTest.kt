package com.letta.mobile.architecture

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.streams.asSequence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The product name and icons have one source, `branding/brand.properties`. Each display surface reads
 * it (through the `brand` Gradle extension or the generated `Brand.NAME`) instead of repeating the
 * name, so a rename is one edit. Install and update identities stay literal in the build files and
 * are pinned here, so wiring a display value can never move them.
 */
class BrandingSourceWiringTest {
    private val compose: Path = Path.of(requireNotNull(System.getProperty("architecture.projectRoot"))).resolve("android-compose")

    @Test
    fun `the brand source names the product Baken with Dev and Sideload launcher labels`() {
        val brand = compose.resolve("branding/brand.properties").readText()
        assertEquals("Baken", property(brand, "brand.name"))
        assertEquals("Dev", property(brand, "brand.label.debug"))
        assertEquals("Sideload", property(brand, "brand.label.sideloadDebug"))
    }

    @Test
    fun `the Android launcher label and icons come from the brand source`() {
        val gradle = compose.resolve("app/build.gradle.kts").readText()
        check("id(\"com.letta.mobile.brand\")" in gradle) { "app must apply the brand plugin" }
        check("brand.androidLabel(variant.name, variant.buildType)" in gradle) { "app_name must be generated per variant" }
        check("res.directories.add(rootProject.file(brand.androidRes)" in gradle) { "launcher icons must come from branding/android" }
        val hardcoded = Files.list(compose.resolve("app/src")).use { it.toList() }
            .map { it.resolve("res") }
            .filter { it.isDirectory() }
            .flatMap { res -> xmlFiles(res) }
            .filter { APP_NAME.containsMatchIn(it.readText()) }
        check(hardcoded.isEmpty()) { "app_name is generated from the brand source; remove it from $hardcoded" }
        val launcherCopies = listOf("ic_launcher_background", "ic_launcher_foreground", "ic_launcher_monochrome", "ic_notification")
            .map { compose.resolve("app/src/main/res/drawable/$it.xml") }
            .filter(Files::exists)
        check(launcherCopies.isEmpty()) { "brand icons live in branding/android only: $launcherCopies" }
    }

    @Test
    fun `desktop packaging displays the brand and keeps its install identities`() {
        val gradle = compose.resolve("desktop/build.gradle.kts").readText()
        listOf(
            "appName = brand.name",
            "dockName = brand.name",
            "menuGroup = brand.name",
            "protocol(brand.name, \"meridian\")",
            "iconFile.set(rootProject.file(brand.iconIco))",
            "iconFile.set(rootProject.file(brand.iconIcns))",
            "iconFile.set(rootProject.file(brand.iconPng))",
        ).forEach { check(it in gradle) { "desktop/build.gradle.kts must wire `$it`" } }
        listOf(
            "packageName = \"Meridian Desktop\"",
            "startupWMClass = \"Meridian Desktop\"",
            "upgradeUuid = \"44e25263-67d4-443c-b85c-655a41118add\"",
            "bundleID = \"ca.oculair.meridian.desktop\"",
            "-Dnucleus.app.id=ca.oculair.meridian.desktop",
        ).forEach { check(it in gradle) { "install identity `$it` must not move with the display name" } }
    }

    @Test
    fun `the web title and install manifest are filled from the brand source`() {
        val web = compose.resolve("web/src/wasmJsMain/resources")
        val title = Regex("<title>(.*)</title>").find(web.resolve("index.html").readText())?.groupValues?.get(1)
        assertEquals(BRAND_TOKEN, title)
        val manifest = web.resolve("manifest.webmanifest").readText()
        assertEquals(BRAND_TOKEN, jsonString(manifest, "name"))
        assertEquals(BRAND_TOKEN, jsonString(manifest, "short_name"))
        val gradle = compose.resolve("web/build.gradle.kts").readText()
        check("identity.expand(line)" in gradle) { "web must fill $BRAND_TOKEN from the brand source" }
    }

    @Test
    fun `runtime product names read the generated Brand object`() {
        val sharedUi = compose.resolve("sharedUI/build.gradle.kts").readText()
        check("GenerateBrandSourceTask" in sharedUi && "kotlin.srcDir(generateBrandSource)" in sharedUi) {
            "sharedUI must generate com.letta.mobile.ui.brand.Brand from the brand source"
        }
        val main = compose.resolve("desktop/src/main/kotlin/com/letta/mobile/desktop/Main.kt").readText()
        check("LETTA_DESKTOP_APP_NAME = com.letta.mobile.ui.brand.Brand.NAME" in main) { "the desktop app name must be Brand.NAME" }
        val window = compose.resolve("desktop/src/main/kotlin/com/letta/mobile/desktop/DesktopJewelWindow.kt").readText()
        check("icon = rememberBrandWindowIcon()" in window) { "the desktop window must show the brand icon" }
        val shell = compose.resolve("sharedUI/src/commonMain/kotlin/com/letta/mobile/ui/shell/workspace")
        listOf("ShellWorkspaceHeader.kt", "ShellMinimalHeader.kt").forEach { file ->
            check("title ?: Brand.NAME" in shell.resolve(file).readText()) { "$file must fall back to Brand.NAME" }
        }
    }

    private fun xmlFiles(dir: Path): List<Path> =
        Files.walk(dir).use { walk -> walk.asSequence().filter { it.name.endsWith(".xml") }.toList() }

    private fun property(text: String, key: String): String? =
        Regex("""(?m)^\s*${Regex.escape(key)}\s*=\s*(.*?)\s*$""").find(text)?.groupValues?.get(1)

    private fun jsonString(json: String, key: String): String? =
        Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1)

    private companion object {
        const val BRAND_TOKEN = "@BRAND_NAME@"
        val APP_NAME = Regex("""<string\s+name="app_name"""")
    }
}
