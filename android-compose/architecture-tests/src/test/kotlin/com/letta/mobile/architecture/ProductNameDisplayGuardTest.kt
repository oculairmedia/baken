package com.letta.mobile.architecture

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.streams.asSequence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The product is called Baken. No shipped display string may still say "Meridian".
 *
 * The name has one source, `branding/brand.properties`: the Android launcher label, the desktop packaging
 * values, the web title and manifest, and the generated runtime `Brand.NAME` all read it. These tests check
 * the values through that file and the wiring or generated output that carries them, not repeated literals.
 *
 * The install identities say Baken too (letta-mobile-j7trt): the Android applicationId `ca.oculair.baken`, the
 * desktop packageName `Baken` (launcher, install directory, NSIS GUID), the Linux desktop entry and WM class
 * `baken`, the macOS bundle id `ca.oculair.baken.desktop` and the `baken://` scheme. Only the Windows MSI
 * UpgradeCode is kept, so an MSI upgrades the last one in place; the NSIS installer retires the old
 * "Meridian Desktop" install through `packaging/windows/retire-meridian-desktop.nsh`. The identity tests below pin
 * all of them. The host service names (`meridian-iroh-wrapper`) are server paths, not shipped client identity.
 */
class ProductNameDisplayGuardTest {
    private val root: Path = Path.of(requireNotNull(System.getProperty("architecture.projectRoot")))
    private val compose: Path = root.resolve("android-compose")

    @Test
    fun `the brand source names the product Baken with Dev and Sideload launcher labels`() {
        assertEquals("Baken", brandName())
        assertEquals("Dev", brand("brand.label.debug"))
        assertEquals("Sideload", brand("brand.label.sideloadDebug"))
    }

    @Test
    fun `Android launcher labels and icons come from the brand source`() {
        val gradle = compose.resolve("app/build.gradle.kts").readText()
        check("brand.androidLabel(variant.name, variant.buildType)" in gradle) { "app_name must be generated per variant" }
        check("res.directories.add(rootProject.file(brand.androidRes)" in gradle) { "launcher icons must come from branding/android" }
        val hardcoded = sourceSets(compose.resolve("app/src")).map { it.resolve("res") }
            .flatMap { dir -> files(dir) { it.extension == "xml" } }
            .filter { APP_NAME.containsMatchIn(it.readText().withoutXmlComments()) }
            .map(::relative)
        check(hardcoded.isEmpty()) { "app_name is generated from the brand source; remove it from $hardcoded" }
        val copies = files(compose.resolve("app/src/main/res/drawable")) {
            it.name.startsWith("ic_launcher_") || it.name == "ic_notification.xml"
        }
        check(copies.isEmpty()) { "brand icons live in branding/android only: ${copies.map(::relative)}" }
    }

    @Test
    fun `the generated runtime Brand object carries the brand name`() {
        val gradle = compose.resolve("sharedLogic/build.gradle.kts").readText()
        check("kotlin.srcDir(generateBrandSource)" in gradle) { "sharedLogic must compile the generated Brand object" }
        val generated = compose.resolve("sharedLogic/build/generated/brand/commonMain/kotlin/com/letta/mobile/brand/Brand.kt")
        check(Files.isRegularFile(generated)) { "missing ${relative(generated)}; sharedLogic:jvmMainClasses generates it" }
        check("const val NAME: String = \"${brandName()}\"" in generated.readText()) { "Brand.NAME must equal brand.name" }
        val displayNames = compose.resolve("sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/model/DisplayNames.kt")
        check("const val PRODUCT = Brand.NAME" in displayNames.readText()) { "DisplayNames.PRODUCT must be Brand.NAME" }
    }

    @Test
    fun `no shipped string resource says Meridian`() {
        val resourceDirs = sourceSets(compose.resolve("app/src")).map { it.resolve("res") } +
            compose.resolve("sharedUI/src/commonMain/composeResources")
        val hits = resourceDirs.flatMap { dir ->
            files(dir) { it.extension == "xml" && it.parent.name.startsWith("values") }
                .flatMap { file -> OLD_NAME.findAll(file.readText().withoutXmlComments()).map { "${relative(file)}: ${it.value}" } }
        }
        check(hits.isEmpty()) { "string resources still say Meridian: $hits" }
    }

    @Test
    fun `no shipped UI string literal says Meridian`() {
        val sourceRoots = listOf(
            "sharedUI/src/commonMain",
            "sharedUI/src/jvmMain",
            "sharedUI/src/androidMain",
            "sharedUI/src/wasmJsMain",
            "desktop/src/main",
            "web/src/wasmJsMain",
            "app/src/main",
            "sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/pairing",
        ).map(compose::resolve)
        val hits = sourceRoots.flatMap { dir ->
            files(dir) { it.extension == "kt" }.flatMap { file -> literalHits(file) }
        }
        check(hits.isEmpty()) { "shipped UI strings still say Meridian: $hits" }
    }

    @Test
    fun `web page title and install manifest name the product Baken`() {
        check("identity.expand(line)" in compose.resolve("web/build.gradle.kts").readText()) {
            "web must fill $BRAND_TOKEN in index.html and the manifest from the brand source"
        }
        val web = compose.resolve("web/src/wasmJsMain/resources")
        val html = web.resolve("index.html").readText().branded()
        assertEquals("Baken", Regex("<title>(.*)</title>").find(html)?.groupValues?.get(1))
        val manifest = web.resolve("manifest.webmanifest").readText().branded()
        assertEquals("Baken", manifest.jsonString("name"))
        assertEquals("Baken", manifest.jsonString("short_name"))
    }

    @Test
    fun `desktop packaging displays Baken`() {
        val gradle = compose.resolve("desktop/build.gradle.kts")
        val text = gradle.readText()
        assertEquals("Baken", brandName())
        listOf("appName = brand.name", "dockName = brand.name", "menuGroup = brand.name", "protocol(brand.name, \"baken\")")
            .forEach { check(it in text) { "desktop/build.gradle.kts must read the display name from the brand: `$it`" } }
        listOf("brand.iconIco", "brand.iconIcns", "brand.iconPng")
            .forEach { check("iconFile.set(rootProject.file($it))" in text) { "desktop installer icons come from $it" } }
        check(text.gradleString("artifactName")?.startsWith("baken-") == true) {
            "installer/AppImage file names must start with baken-, found ${text.gradleString("artifactName")}"
        }
        val hits = gradle.readLines().withIndex()
            .filter { (_, line) -> !line.isCommentLine() }
            .filter { (_, line) -> STRING_LITERAL.findAll(line).any { OLD_NAME.containsMatchIn(it.value) } }
            .map { (index, line) -> "desktop/build.gradle.kts:${index + 1}: ${line.trim()}" }
        check(hits.isEmpty()) { "desktop packaging still displays Meridian: $hits" }
        val release = root.resolve(".github/workflows/release.yml").readText()
        check("name=\"baken-\${ARTIFACT_TAG}-linux-x64.AppImage\"" in release) {
            "the released Linux AppImage must be named baken-<tag>-linux-x64.AppImage"
        }
    }

    @Test
    fun `desktop install identities are Baken and the MSI UpgradeCode is kept`() {
        val text = compose.resolve("desktop/build.gradle.kts").readText()
        assertEquals("Baken", text.gradleString("packageName"))
        check(Regex("""(?m)^\s*packageName = "baken"$""").containsMatchIn(text)) {
            "the Linux packageName names the .desktop entry; it must be baken, like startupWMClass"
        }
        assertEquals("baken", text.gradleString("startupWMClass"))
        assertEquals("44e25263-67d4-443c-b85c-655a41118add", text.gradleString("upgradeUuid"))
        assertEquals("ca.oculair.baken.desktop", text.gradleString("bundleID"))
        check("-Dnucleus.app.id=ca.oculair.baken.desktop" in text) { "the Linux Nucleus app id is ca.oculair.baken.desktop" }
        check("protocol(brand.name, \"baken\")" in text) { "the deep-link scheme is baken://" }
        check("includeScript.set(project.file(\"packaging/windows/retire-meridian-desktop.nsh\"))" in text) {
            "the NSIS installer must retire the old Meridian Desktop install"
        }
        val retire = compose.resolve("desktop/packaging/windows/retire-meridian-desktop.nsh").readText()
        check("e57a80aa-1fb8-551c-96f4-c79cf4b5c2d6" in retire) { "the retire step must name the old install's NSIS GUID" }
        check("Software\\Classes\\baken" in retire) { "a custom NSIS include must register baken:// itself" }
        check("!insertmacro nucleusPinAotJarTimestamps" in retire) { "a custom customInstall must keep the AOT pinning" }
        check("ExecWait" !in retire) { "every wait in the retire step must be bounded (nsExec /TIMEOUT)" }
        check(compose.resolve("desktop/packaging/windows/retire-old-installs.ps1").toFile().isFile) {
            "the retire step's process and shortcut cleanup script must ship beside it"
        }
    }

    @Test
    fun `the Android application id is ca oculair baken and opens baken links only`() {
        val gradle = compose.resolve("app/build.gradle.kts").readText()
        assertEquals("ca.oculair.baken", gradle.gradleString("applicationId"))
        val manifest = compose.resolve("app/src/main/AndroidManifest.xml").readText().withoutXmlComments()
        check("android:scheme=\"baken\"" in manifest) { "the app opens baken:// links" }
        check("android:scheme=\"meridian\"" !in manifest && "android:scheme=\"letta\"" !in manifest) {
            "the retired meridian:// and letta:// schemes must not be registered"
        }
    }

    private fun brand(key: String): String? =
        Regex("""(?m)^\s*${Regex.escape(key)}\s*=\s*(.*?)\s*$""")
            .find(compose.resolve("branding/brand.properties").readText())?.groupValues?.get(1)

    private fun brandName(): String = requireNotNull(brand("brand.name")) { "branding/brand.properties has no brand.name" }

    private fun String.branded(): String = replace(BRAND_TOKEN, brandName())

    private fun literalHits(file: Path): List<String> = file.readText().literalHitsIn().map { (line, text) -> "${relative(file)}:$line: $text" }

    private fun sourceSets(src: Path): List<Path> =
        Files.list(src).use { listing -> listing.filter { it.isDirectory() && !it.name.contains("test", ignoreCase = true) }.toList() }

    private fun files(dir: Path, accept: (Path) -> Boolean): List<Path> =
        if (!dir.isDirectory()) {
            emptyList()
        } else {
            Files.walk(dir).use { walk -> walk.asSequence().filter { Files.isRegularFile(it) && accept(it) }.toList() }
        }

    private fun relative(file: Path): String = compose.relativize(file).invariantSeparatorsPathString

    private fun String.withoutXmlComments(): String = replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    private fun String.jsonString(key: String): String? =
        Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"([^\"]*)\"").find(this)?.groupValues?.get(1)

    private fun String.gradleString(key: String): String? =
        Regex("""(?m)^\s*${Regex.escape(key)}\s*=\s*(?:\$\$)?"((?:[^"\\]|\\.)*)"""").find(this)?.groupValues?.get(1)

    @Test
    fun `the scanner finds the old name in a multiline raw string`() {
        val source = "val greeting = \"\"\"\n    Welcome to Meridian\n\"\"\"\nval ok = \"Baken\""
        assertEquals(listOf(2 to "Welcome to Meridian"), source.literalHitsIn().map { (line, text) -> line to text.trim() })
        assertEquals(listOf(1 to "\"Meridian\""), "val name = \"Meridian\"".literalHitsIn())
    }

    private companion object {
        val OLD_NAME = Regex("""\bMeridian\b""")
        val STRING_LITERAL = Regex(""""(?:[^"\\]|\\.)*"""")
        const val RAW_QUOTE = "\"\"\""
        const val BRAND_TOKEN = "@BRAND_NAME@"
        val APP_NAME = Regex("""<string\s+name="app_name"""")

        /**
         * The old name inside string literals of this source, as (1-based line, matched text): ordinary quoted strings on
         * code lines, and the lines of triple-quoted raw strings, which a line-by-line scan would split from their quotes.
         */
        fun String.literalHitsIn(): List<Pair<Int, String>> {
            val hits = mutableListOf<Pair<Int, String>>()
            var inRaw = false
            lines().forEachIndexed { index, line ->
                val quotes = line.windowed(RAW_QUOTE.length).count { it == RAW_QUOTE }
                val rawLine = inRaw || quotes > 0
                when {
                    rawLine && OLD_NAME.containsMatchIn(line) -> hits += index + 1 to line
                    !rawLine && !line.isCommentLine() -> STRING_LITERAL.findAll(line)
                        .filter { OLD_NAME.containsMatchIn(it.value) }.forEach { hits += index + 1 to it.value }
                }
                if (quotes % 2 == 1) inRaw = !inRaw
            }
            return hits
        }

        fun String.isCommentLine(): Boolean = trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }
    }
}
