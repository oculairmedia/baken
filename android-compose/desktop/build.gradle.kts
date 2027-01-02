import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.ReleaseType
import dev.nucleusframework.desktop.application.dsl.SigningAlgorithm
import org.gradle.jvm.toolchain.JavaInstallationMetadata
import org.gradle.jvm.toolchain.JavaLanguageVersion
import dev.nucleusframework.desktop.application.dsl.GraalvmDistribution
import dev.nucleusframework.desktop.application.dsl.NativeImageGarbageCollector
import org.gradle.jvm.toolchain.JavaLauncher
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.BufferedOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// WiX 4 still resolves installer sources through Win32 paths. Keep CI's
// packaging workspace short so deeply nested production dependencies remain
// below MAX_PATH; ordinary local builds retain the standard module build dir.
providers.environmentVariable("LETTA_DESKTOP_BUILD_DIR").orNull
    ?.takeIf(String::isNotBlank)
    ?.let { layout.buildDirectory.set(file(it)) }

// Compose on the desktop is 1.13, the version Nucleus 3 is built against (its runtime fails the build
// when org.jetbrains.compose.ui:ui-desktop resolves lower). Verify with:
//   ./gradlew :desktop:dependencyInsight --configuration runtimeClasspath \
//     --dependency org.jetbrains.compose.ui:ui-desktop
val desktopNodeVersion = "24.22.1"
// THE letta-code pin (letta-mobile-by4vm.110 D1), shared with the embedded runtime and the wire
// contract. desktop/runtime/{package.json,package-lock.json,runtime-manifest.json} mirror it
// (LettaCodeVersionPinsTest).
val desktopRuntimePins = Properties().apply {
    val pinFile = rootProject.layout.projectDirectory.file("letta-code-runtime/letta-code-runtime.properties")
    load(providers.fileContents(pinFile).asText.get().reader())
}
val desktopLettaCodeVersion: String = desktopRuntimePins.getProperty("lettaCodeVersion")
val isWindowsHost = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
val isLinuxHost = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
val isDesktopRuntimeHost = isWindowsHost || isLinuxHost
val desktopRuntimePlatform = if (isWindowsHost) "windows" else "linux"
val desktopNodePlatform = if (isWindowsHost) "win-x64" else "linux-x64"
val desktopNodeArchiveName = "node-v$desktopNodeVersion-$desktopNodePlatform." + if (isWindowsHost) "zip" else "tar.gz"
// Upstream: https://nodejs.org/dist/v24.22.1/SHASUMS256.txt (same Node version on both hosts).
val desktopNodeArchiveSha256 = if (isWindowsHost) {
    "d2046d28c2c3dcd211ac5145c0bf30e2047ef9dfb306693c8c6e2eccd8b95fa5"
} else {
    "eb6728e77c576a35162c122c45ccadf224d89ff00abc8dae46cc2897c6002d7c"
}
// Desktop packages bundle JetBrains Runtime 25.0.4 (JBR) rather than Temurin.
// JBR is the JetBrains-maintained OpenJDK 25 build that ships the
// AWT/InputMethod bridge Compose Multiplatform uses to surface the OS
// touch-keyboard on text input â€” Temurin's InputMethod bridge resolves to a
// no-op for non-Swing text components, so the keyboard never pops on touch
// devices. Nothing here embeds a browser through JBR, so we use the vanilla `jbrsdk` (not `jbrsdk_jcef`).
// SHA-512 is published by JetBrains alongside the artifact.
val jbrVersion = "25.0.4"
val jbrBuild = "b508.27"
val jbrPlatformSegment = if (isWindowsHost) "windows-x64" else "linux-x64"
val jbrArchiveName = "jbrsdk-${jbrVersion}-${jbrPlatformSegment}-${jbrBuild}." + if (isWindowsHost) "zip" else "tar.gz"
// JetBrains publishes SHA-512 at https://cache-redirector.jetbrains.com/intellij-jbr/<archive>.checksum
val jbrArchiveSha512 = if (isWindowsHost) {
    "22e09469aaef1190d4320e0621ea35f7e944a872c38b7c485f817672cbe25461ffb82db151e93d413c1889cf42bc486041e54e10c30a2601aa8170ef19e4ed98"
} else {
    "380200957c181c1d97b3a2e9ba2aacc32eb179b22d1c75bfd9a1a7fafd785f229339f382345cbad4bef461ac6adcfb7ee0f846837685c2fa55abee5b6b35f9bd"
}
val jbrExtractDirName = "jbrsdk-${jbrVersion}-${jbrPlatformSegment}-${jbrBuild}"

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("io.gitlab.arturbosch.detekt")
    id("org.jetbrains.compose")
    id("dev.nucleusframework")
    // The `brand` extension: product name and icon paths from branding/brand.properties.
    id("ca.oculair.baken.brand")
    id("ca.oculair.baken.kotzilla")
    // The native image's reachability metadata for the native bindings (JNA, UniFFI, Automerge JNI,
    // DPAPI), generated from the runtime classpath by build-logic's NativeBindingSurface into the
    // resources. The build fails when first-party code uses a JNA type no binding covers.
    id("ca.oculair.baken.native-bindings")
}

// Kotzilla observability, JVM (desktop) target: on request only, as on Android (-Pkotzilla=true), via
// the ca.oculair.baken.kotzilla convention plugin above (runtime SDK only, the compiler plugin does not
// load on Kotlin 2.5; see build-logic/.../kotzilla/KotzillaPlugin.kt). The generated
// `io.kotzilla.generated.initKotzillaConfig()` is called from main() through the shared
// startKotzillaMonitoring() wrapper in sharedLogic/jvmMain, which looks it up reflectively and does
// nothing when the plugin was not applied.

composeCompiler {
    reportsDestination = layout.buildDirectory.dir("compose_compiler")
    metricsDestination = layout.buildDirectory.dir("compose_compiler")
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom("$rootDir/detekt.yml")
    parallel = true
}

java {
    // JVM 21: the desktop module transitively consumes sharedLogic's Iroh QUIC
    // transport binding (computer.iroh:iroh:1.0.0), which requires JVM 21+.
    // Desktop already needs JDK 25+ at runtime (Jewel UI, class-file v69), so
    // targeting 21 here is consistent with the runtime contract, not a regression.
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

fun computeDesktopPackageVersion() = providers.provider {
    providers.gradleProperty("versionNameOverride").orNull?.takeIf { it.isNotBlank() }
        ?: providers.environmentVariable("GITHUB_REF_NAME").orNull
            ?.takeIf { it.startsWith("v") }
            ?.removePrefix("v")
            ?.takeIf { Regex("""\d+\.\d+\.\d+.*""").matches(it) }
}
    .orElse(
        providers.exec {
            commandLine("git", "describe", "--tags", "--always", "--dirty", "--match", "v[0-9]*")
            workingDir = rootProject.projectDir.parentFile ?: rootProject.projectDir
            isIgnoreExitValue = true
        }.standardOutput.asText.map { output ->
            output.trim()
                .removePrefix("v")
                .substringBefore('-')
                .substringBefore('+')
                .takeIf { it.isNotBlank() && it.matches(Regex("""\d+\.\d+\.\d+""")) }
                ?: "0.0.0"
        },
    )

// Jewel 0.43's IntelliJ icon libraries declare IntelliJ's own fork of kotlinx-coroutines
// (org.jetbrains.intellij.deps.kotlinx), which carries the same kotlinx.coroutines classes as the
// upstream release the app already uses. One package from two jars is a split package, so the fork
// stays off the classpath.
configurations.configureEach { exclude(group = "org.jetbrains.intellij.deps.kotlinx") }

// Compile against the versions the app runs with: a library that brings a newer Compose or Skia
// onto the runtime classpath only once compiled this module against an older Skia, and it crashed
// at run time (Skia's Matrix33 became a value class).
mapOf("compileClasspath" to "runtimeClasspath", "testCompileClasspath" to "testRuntimeClasspath").forEach { (compile, runtime) ->
    configurations.named(compile) { shouldResolveConsistentlyWith(configurations.getByName(runtime)) }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=org.jetbrains.jewel.foundation.ExperimentalJewelApi",
        )
    }
}

val mermaidNativeDir = layout.buildDirectory.dir("generated/mermaid-native")
val irohMdnsKotlinOptIn = providers.gradleProperty("irohMdnsKotlinFile").isPresent
val irohMdnsNativeOptIn = providers.gradleProperty("irohMdnsNativeFile").isPresent
require(irohMdnsKotlinOptIn == irohMdnsNativeOptIn) {
    "-PirohMdnsKotlinFile and -PirohMdnsNativeFile must be supplied together"
}
val mermaidNativeLibraryName = when {
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> "letta_mermaid_renderer.dll"
    System.getProperty("os.name").startsWith("Mac", ignoreCase = true) -> "libletta_mermaid_renderer.dylib"
    else -> "libletta_mermaid_renderer.so"
}
val mermaidRendererDir = rootProject.layout.projectDirectory.dir("native/mermaid_renderer")
val buildDesktopMermaidNative = tasks.register<Exec>("buildDesktopMermaidNative") {
    val manifest = mermaidRendererDir.file("Cargo.toml")
    inputs.files(
        manifest,
        mermaidRendererDir.file("Cargo.lock"),
        fileTree(mermaidRendererDir.dir("src")),
    )
    outputs.file(mermaidRendererDir.file("target/release/$mermaidNativeLibraryName"))
    commandLine(
        providers.environmentVariable("CARGO").orElse("cargo").get(),
        "build",
        "--release",
        "--locked",
        "--manifest-path",
        manifest.asFile.absolutePath,
    )
}
val stageDesktopMermaidNative = tasks.register<Sync>("stageDesktopMermaidNative") {
    dependsOn(buildDesktopMermaidNative)
    from(mermaidRendererDir.file("target/release/$mermaidNativeLibraryName"))
    into(mermaidNativeDir)
}

// The window/taskbar icon (sharedUI's BakenAppIcon reads /icons/baken-app-icon.png) is the brand
// source's PNG, the same file the installers use, staged onto the desktop classpath.
val stageDesktopBrandIcon = tasks.register<Sync>("stageDesktopBrandIcon") {
    from(rootProject.file(brand.iconPng)) { rename { "baken-app-icon.png" } }
    into(layout.buildDirectory.dir("generated/brand-resources/icons"))
}

// Desktop tests also build jar. Omit the native resource at its source only for
// verification invocations, never for mixed packaging/run and test requests.
val verificationOnly = gradle.startParameter.taskNames.let { tasks ->
    tasks.any { it.substringAfterLast(':') in setOf("test", "jvmTest", "compileTestKotlin") } &&
        tasks.all {
            val name = it.substringAfterLast(':')
            name.startsWith("compile") || name.startsWith("test") || name.endsWith("Test") ||
                name.endsWith("Check") || name.startsWith("check") || name.contains("Detekt") || name == "clean"
        }
}
sourceSets.main {
    if (!verificationOnly) resources.srcDir(mermaidNativeDir)
    resources.srcDir(stageDesktopBrandIcon.map { it.destinationDir.parentFile })
}

tasks.named("processResources") {
    if (!verificationOnly) dependsOn(stageDesktopMermaidNative)
    dependsOn(stageDesktopBrandIcon)
}
// The native image's resource registration reads the same staged directories (-PnucleusGraalvm=true).
tasks.configureEach {
    if (name == "generateGraalvmProjectResourceMetadata") {
        dependsOn(stageDesktopMermaidNative, stageDesktopBrandIcon)
    }
    // The compile task passes the committed metadata directory to native-image without declaring
    // it, so an edited reachability-metadata.json would otherwise leave the image up to date.
    if (name == "nativeImageCompile") {
        inputs.dir(layout.projectDirectory.dir("src/main/graalvm"))
    }
}

// Keep the Java API and every non-Linux native member from the pinned upstream
// JAR. Linux alone rebuilds its hotkey JNI with the source-reviewed handler fix.
abstract class DesktopHotkeyArguments : org.gradle.process.CommandLineArgumentProvider {
    @get:org.gradle.api.tasks.InputFile
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.RELATIVE)
    abstract val buildScript: org.gradle.api.file.RegularFileProperty

    @get:org.gradle.api.tasks.InputFiles
    @get:org.gradle.api.tasks.PathSensitive(org.gradle.api.tasks.PathSensitivity.NONE)
    abstract val upstream: org.gradle.api.file.ConfigurableFileCollection

    @get:org.gradle.api.tasks.Internal
    abstract val outputJar: org.gradle.api.file.RegularFileProperty

    @get:org.gradle.api.tasks.Input
    abstract val javaHome: org.gradle.api.provider.Property<String>

    override fun asArguments(): Iterable<String> = listOf(
        buildScript.get().asFile.absolutePath,
        upstream.singleFile.absolutePath,
        outputJar.get().asFile.absolutePath,
        javaHome.get(),
    )
}

val desktopHotkeyJar = layout.buildDirectory.file("generated/hotkey/nucleus.global-hotkey-linux-patched.jar")
val buildDesktopLinuxHotkey = if (isLinuxHost) {
    val upstreamHotkey = configurations.create("nucleusHotkeyUpstream") {
        isCanBeConsumed = false
        isTransitive = false
    }
    dependencies.add(upstreamHotkey.name, libs.nucleus.global.hotkey)
    val source = rootProject.layout.projectDirectory.dir("native/nucleus_hotkey")
    tasks.register<Exec>("buildDesktopLinuxHotkey") {
        inputs.files(upstreamHotkey, fileTree(source) { exclude("**/__pycache__/**") })
        inputs.property("jniHome", System.getProperty("java.home"))
        outputs.file(desktopHotkeyJar)
        executable = "python3"
        val hotkeyArguments = objects.newInstance<DesktopHotkeyArguments>()
        hotkeyArguments.buildScript.set(source.file("build.py"))
        hotkeyArguments.upstream.from(upstreamHotkey)
        hotkeyArguments.outputJar.set(desktopHotkeyJar)
        hotkeyArguments.javaHome.set(System.getProperty("java.home"))
        argumentProviders.add(hotkeyArguments)
    }
} else {
    null
}

dependencies {
    implementation(project(":sharedLogic"))
    implementation(libs.androidx.paging.compose)
    implementation(project(":sharedUI"))
    implementation(project(":plugin-view"))
    // letta-mobile-cq2ju: Iroh QUIC transport for desktop. sharedLogic declares
    // computer.iroh:iroh as `implementation` (not `api`), so it is NOT exposed
    // transitively for desktop compilation â€” declare it directly here. The JAR
    // bundles host-OS native libs (linux/darwin/win, x86-64 + aarch64), so no
    // native packaging is needed.
    if (!irohMdnsKotlinOptIn) implementation(libs.iroh)
    // The mascot: the shared Rive mapping (brings :avatar:core), driven natively on desktop.
    implementation(project(":avatar:renderer-rive"))

    implementation(libs.filekit.core.jvm)
    implementation(libs.filekit.dialogs.compose.jvm)
    implementation(compose.desktop.currentOs)
    implementation(libs.nucleus.application)
    // GraalVmInitializer, which main() runs first in a native image.
    implementation(libs.nucleus.graalvm.runtime)
    implementation(libs.nucleus.notification.common)
    // Keep the direct Windows and macOS notification API dependencies used by the host.
    implementation(libs.nucleus.notification.windows)
    implementation(libs.nucleus.notification.macos)
    implementation(libs.nucleus.system.info)
    implementation(libs.nucleus.system.color)
    implementation(libs.nucleus.autolaunch)
    implementation(libs.nucleus.launcher.windows)
    implementation(libs.nucleus.launcher.linux)
    implementation(libs.nucleus.launcher.macos)
    if (isLinuxHost) {
        // The patched jar keeps every upstream class byte for byte (build.py checks it) and changes
        // only the Linux native library. So the desktop compiles against the upstream jar and only its
        // runtime takes the patched one: compiling the desktop needs no gcc, gio or xvfb.
        compileOnly(libs.nucleus.global.hotkey)
        runtimeOnly(files(desktopHotkeyJar).builtBy(checkNotNull(buildDesktopLinuxHotkey)))
    } else {
        implementation(libs.nucleus.global.hotkey)
    }
    implementation(libs.nucleus.energy.manager)
    implementation(libs.nucleus.media.control)
    implementation(libs.nucleus.linux.hidpi)
    // The native tray icon and its menu (Nucleus's own, no AWT SystemTray).
    implementation(libs.nucleus.tray)
    // Taskbar progress and attention on a Nucleus window (the AWT overloads in taskbar-progress need a
    // java.awt.Window, which a Tao window is not).
    implementation(libs.nucleus.taskbar.progress.tao)
    // Jewel's Int UI theme and controls for the desktop panes; the window itself is Nucleus's.
    implementation(libs.jewel.int.ui.standalone)
    implementation(libs.compose.desktop.material3)
    implementation(libs.compose.desktop.material.icons)
    implementation(libs.skiko.awt)
    // Conversation tab strip drag-to-reorder (letta-mobile#1258): same
    // library the shared Home page uses for its pinned-items grid
    // (sharedUI ui/shell/pages/home/HomePinnedGrid.kt) -- Kotlin Multiplatform, resolves to the
    // JVM/desktop artifact here via Gradle module metadata.
    implementation(libs.reorderable)
    implementation(libs.texty)
    implementation(libs.calendar.compose.multiplatform)
    implementation(libs.jna.platform)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.websockets)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    // Kotzilla SDK â€” JVM Compose variant for Desktop's instrumentation.
    // The wrapper in sharedLogic/jvmMain calls initKotzillaConfig() from
    // the generated `io.kotzilla.generated` package (reflective lookup so
    // the wrapper still compiles when the plugin isn't applied, e.g.
    // CI without a developer's local kotzilla.json).
    implementation(libs.kotzilla.sdk.compose.jvm)

    testImplementation(kotlin("test"))
    testImplementation(libs.compose.desktop.ui.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
    // The canvas UI tests drive DrawBox's controller directly; sharedUI keeps it an implementation detail.
    testImplementation(project(":drawbox"))
    testImplementation("io.github.linreal:cascade-editor:1.9.2")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // The Rust core slice's native case runs only where core-ffi is built (ffi-release); elsewhere it skips.
    rootDir.resolve("../core/target/ffi-release")
        .takeIf { dir -> listOf("baken_core.dll", "libbaken_core.so").any { dir.resolve(it).isFile } }
        ?.let { dir -> systemProperty("bakenCore.libraryDir", dir.absolutePath) }
}

// letta-mobile-0s5bi spike: native Rive (rive-runtime + D3D11 Rive Renderer) as a Compose node.
// Needs a locally built bridge DLL; see avatar/renderer-rive/native/desktop/README.md.
//   -PriveBridge=path\to\rive_desktop_bridge.dll -PriveFile=path\to\file.riv
//   [-PriveStateMachine=name] [-PriveTriggers=a,b,c]
// The bench lives in its own source set (src/riveSpike) so it never reaches the shipped jar; like
// phonePlayground it sees desktop's internals (BenchInstruments, RiveDesktopScene) as a test would.
val riveSpike: SourceSet = sourceSets.create("riveSpike") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations.named("riveSpikeImplementation") { extendsFrom(configurations.implementation.get()) }
configurations.named("riveSpikeRuntimeOnly") { extendsFrom(configurations.runtimeOnly.get()) }
configurations.named("riveSpikeCompileClasspath") {
    shouldResolveConsistentlyWith(configurations.getByName("riveSpikeRuntimeClasspath"))
}
kotlin.target.compilations.named("riveSpike") {
    associateWith(kotlin.target.compilations.getByName("main"))
}
tasks.register<JavaExec>("runRiveSpike") {
    group = "application"
    description = "Runs the native Rive spike window (Windows / D3D11)."
    mainClass.set("ca.oculair.baken.desktop.avatar.rive.RiveDesktopSpikeKt")
    classpath = riveSpike.runtimeClasspath
    providers.gradleProperty("riveBridge").orNull?.let { systemProperty("rive.bridge.path", it) }
    providers.gradleProperty("riveSelfTest").orNull?.let { systemProperty("rive.spike.selfTest", it) }
    // -PriveRecord=enter-thinking takes one motion signature as soon as the file loads and prints it.
    providers.gradleProperty("riveRecord").orNull?.let { systemProperty("rive.spike.record", it) }
    // -PriveOnion=true opens with the live onion skin already on.
    providers.gradleProperty("riveOnion").orNull?.let { systemProperty("rive.spike.onion", it) }
    args(
        providers.gradleProperty("riveFile").orElse("").get(),
        providers.gradleProperty("riveStateMachine").orElse("").get(),
        providers.gradleProperty("riveTriggers").orElse("").get(),
        rootProject.layout.projectDirectory.file("avatar/renderer-rive/src/androidMain/res/raw/mascot.riv").asFile.absolutePath,
    )
}

// Realtime lookdev for the ambient agent-status shader: live-editable SkSL,
// uniform sliders, and production AmbientMotion presets over a fake chat
// column â€” same Skia pipeline as the app, so what you tune is what ships.
tasks.register<JavaExec>("runShaderLookdev") {
    group = "application"
    description = "Runs the ambient-shader lookdev window (live SkSL editing + uniform sliders)."
    mainClass.set("ca.oculair.baken.desktop.lookdev.ShaderLookdevMainKt")
    classpath = sourceSets.main.get().runtimeClasspath
    // Variant carousel folder: *.sksl files here are polled live by the window.
    systemProperty("lookdev.shaderDir", layout.projectDirectory.dir("lookdev-shaders").asFile.absolutePath)
}

// Dedicated runner for the Canvas Workspace debug window (P0 interactive review).
tasks.register<JavaExec>("runCanvas") {
    group = "application"
    description = "Runs the standalone Canvas Workspace window (interactive DrawBox editor + sample import/export)."
    mainClass.set("ca.oculair.baken.desktop.canvas.CanvasDebugWindowKt")
    classpath = sourceSets.main.get().runtimeClasspath
}

/**
 * Lowest JDK that can RUN this app: Jewel ships class-file v69 (Java 25).
 * Compilation still targets JVM 21 for the Iroh binding, so this is
 * deliberately not the compile toolchain.
 */
val minimumRuntimeJdk = 25

// Layout for the JBR install that jpackage uses to build the runtime image.
// The downloader mirrors the existing `downloadDesktopNodeRuntime` pattern:
// verified host-specific download + atomic rename. The extract task
// extracts ZIP on Windows and tar.gz on Linux into `desktop-jbr-runtime/<jbrExtractDirName>/` so that
// `packagingJavaHome` resolves to a fully-formed JDK with bin/, conf/, lib/.
val desktopJbrArchive = layout.buildDirectory.file("downloads/$jbrArchiveName")
val desktopJbrRoot = layout.buildDirectory.dir("desktop-jbr-runtime")
val desktopJbrHome: Provider<Directory> = desktopJbrRoot.map { it.dir(jbrExtractDirName) }

val desktopLinuxRuntimeScript = rootProject.layout.projectDirectory.file("../scripts/desktop/linux-runtime.sh")
val desktopDownloadScript = layout.projectDirectory.file("scripts/download-verified.ps1")
val desktopExtractScript = layout.projectDirectory.file("scripts/extract-zip.ps1")
val desktopNpmCiScript = layout.projectDirectory.file("scripts/npm-ci.ps1")
val desktopStageRuntimeScript = layout.projectDirectory.file("scripts/stage-letta-code-runtime.ps1")

val downloadDesktopJbr = tasks.register<Exec>("downloadDesktopJbr") {
    enabled = isDesktopRuntimeHost
    inputs.property("jbrVersion", jbrVersion)
    inputs.property("jbrBuild", jbrBuild)
    inputs.property("sha512", jbrArchiveSha512)
    inputs.file(desktopDownloadScript)
    outputs.file(desktopJbrArchive)
    // All args are config-time strings so Exec stays configuration-cache safe.
    inputs.file(desktopLinuxRuntimeScript)
    if (isWindowsHost) {
        commandLine(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-File",
            desktopDownloadScript.asFile.absolutePath,
            "-Url",
            "https://cache-redirector.jetbrains.com/intellij-jbr/$jbrArchiveName",
            "-OutFile",
            desktopJbrArchive.get().asFile.absolutePath,
            "-Algorithm",
            "SHA512",
            "-Expected",
            jbrArchiveSha512,
        )
    } else {
        commandLine(
            "bash", desktopLinuxRuntimeScript.asFile.absolutePath,
            "download", "https://cache-redirector.jetbrains.com/intellij-jbr/$jbrArchiveName",
            desktopJbrArchive.get().asFile.absolutePath, "512", jbrArchiveSha512,
        )
    }
}

val extractDesktopJbr = tasks.register<Exec>("extractDesktopJbr") {
    enabled = isDesktopRuntimeHost
    dependsOn(downloadDesktopJbr)
    inputs.file(desktopExtractScript)
    inputs.file(desktopJbrArchive)
    outputs.dir(desktopJbrHome)
    inputs.file(desktopLinuxRuntimeScript)
    if (isWindowsHost) {
        commandLine(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-File",
            desktopExtractScript.asFile.absolutePath,
            "-Archive",
            desktopJbrArchive.get().asFile.absolutePath,
            "-ExtractTo",
            desktopJbrRoot.get().asFile.absolutePath,
            "-Target",
            desktopJbrHome.get().asFile.absolutePath,
        )
    } else {
        commandLine(
            "bash", desktopLinuxRuntimeScript.asFile.absolutePath,
            "extract", desktopJbrArchive.get().asFile.absolutePath,
            desktopJbrHome.get().asFile.absolutePath,
        )
    }
}

/**
 * Path to the JBR that jpackage uses to build the runtime image.
 *
 * Nucleus's `javaHome` is a plain String (not a Property/Provider), so we
 * resolve the path at configuration time. That is safe: `layout.buildDirectory`
 * yields an absolute path even before `extractDesktopJbr` creates the dir.
 * The earlier regression was an *existence* check that returned null and
 * skipped `javaHome=` entirely â€” never the path computation itself.
 * Packaging tasks still `dependsOn(extractDesktopJbr)` so the dir exists
 * before jpackage runs.
 */
val packagingJavaHome: String = desktopJbrHome.get().asFile.absolutePath

// RUNTIME NOTE: this module compiles to JVM 21 bytecode (required by the
// transitively-consumed Iroh transport binding, computer.iroh:iroh:1.0.0). The
// Jewel UI dependency ships class-file version 69 (Java 25), so running the app
// (`:desktop:run` or a packaged distribution) requires a JDK 25+ at runtime â€” an
// older JRE fails at startup with UnsupportedClassVersionError loading
// org.jetbrains.jewel.*. Compilation and unit tests run on JDK 21+.
nucleus.application {
    mainClass = "ca.oculair.baken.desktop.MainKt"

    // jpackage builds its bundled runtime image from the JDK specified
    // here, not from JAVA_HOME. Always point at the JBR path (do not gate
    // on directory existence at config time). The previous
    // Temurin/JDK-26 toolchain produced a JVM 21 image that couldn't load
    // Jewel's Java-25 classes; JBR 25.0.4 satisfies the class-file v69
    // minimum and additionally carries the AWT input bridge Compose
    // Multiplatform requires for touch IME on text input (see
    // letta-mobile-jbr for the touch-keyboard investigation; the JBR
    // TLDR is that Temurin's InputMethod bridge is a no-op for non-Swing
    // text components, so the touch keyboard never pops).
    javaHome = packagingJavaHome

    // The Windows touch keyboard: DesktopWindowsTouchKeyboard raises it through the WinRT
    // InputPane of our window, in both runtimes. When the pane does not answer, the JVM build falls
    // back to reflecting onto WToolkit.showTouchKeyboard/hideTouchKeyboard, which needs this open;
    // without it DesktopJdkTouchKeyboardAccessor.bindOrNull() returns null and only the pane is tried.
    //
    // Nucleus feeds `jvmArgs` to BOTH the `run` task and jpackage's
    // --java-options, so dev runs and installed builds stay in sync; verify a
    // packaged build with:
    //   findstr add-opens "<install dir>\app\Baken.cfg"
    jvmArgs("--add-opens=java.desktop/sun.awt.windows=ALL-UNNAMED")

    if (isLinuxHost) {
        // jpackage expands $APPDIR to lib/app at launch, including after AppImage relocation.
        // Bind the existing explicit-runtime contract; never capture a build-machine path. The native
        // image has no launcher to expand it: DesktopLettaCodeRuntimeLocator finds the runtime in the
        // resources directory beside the executable, and main() sets the app id.
        jvmArgs(
            // Nucleus uses this ID for MPRIS: a display name with spaces leaves its
            // native D-Bus registration waiting on the AWT event thread at startup.
            "-Dnucleus.app.id=ca.oculair.baken.desktop",
            "-Dletta.desktop.runtime.node=\$APPDIR/resources/letta-code-runtime/node",
            "-Dletta.desktop.runtime.lettaJs=\$APPDIR/resources/letta-code-runtime/node_modules/@letta-ai/letta-code/letta.js",
        )
    }

    // Skiko's FrameWatcher calls System.gc() every 30s once 1,000 frames have rendered, to
    // reclaim native Skia peers. It assumes a concurrent collector; under G1's default that
    // is a stop-the-world FULL collection (~80ms here), felt as a periodic halt while drawing
    // on the canvas. This makes those calls start a concurrent cycle instead, which still
    // reclaims the peers without freezing the UI.
    jvmArgs("-XX:+ExplicitGCInvokesConcurrent")

    // How Compose renders popups, menus and tooltips: drawn into the window's own canvas as
    // scene "layers" (the default), or as separate heavyweight components. Overridable for
    // bisecting a layer-disposal crash: -PcomposeLayers=COMPONENT.
    providers.gradleProperty("composeLayers").orNull?.let { jvmArgs("-Dcompose.layers.type=$it") }

    // -PbakenCoreSlice=true runs the opt-in Rust core slice at startup (CoreSliceLauncher); off by default.
    providers.gradleProperty("bakenCoreSlice").orNull?.let { jvmArgs("-Dbaken.coreSlice=$it") }
    providers.systemProperty("baken.coreNode").orNull?.let { jvmArgs("-Dbaken.coreNode=$it") }

    // -PreproNewCanvas=<rounds> drives the new-canvas crash in the real shell (see LettaDesktopApp).
    providers.gradleProperty("reproNewCanvas").orNull?.let { jvmArgs("-Dletta.repro.newCanvas=$it") }

    // Unattended runs. -ProuteWalk=<ms per page> walks every shell page and quits (ShellRouteWalk);
    // -PreadyFile=<path> writes "ready <endpoint id>" once an Iroh endpoint is up (IrohReadinessProbe);
    // -PprobeFile=<path> writes one pass/fail line per native path user actions reach (DesktopNativeProbes,
    // which the route walk also runs); -PdesktopUserHome=<dir> runs against another profile. The native
    // image takes the same four as -D arguments on its command line.
    providers.gradleProperty("routeWalk").orNull?.let { jvmArgs("-Dletta.desktop.routeWalk=$it") }
    providers.gradleProperty("readyFile").orNull?.let { jvmArgs("-Dletta.desktop.readyFile=$it") }
    providers.gradleProperty("probeFile").orNull?.let { jvmArgs("-Dletta.desktop.probeFile=$it") }
    providers.gradleProperty("desktopUserHome").orNull?.let { jvmArgs("-Duser.home=$it") }
    // -PperfReport=<path> runs the perf harness's scripted session and quits (UnattendedPerfRun, scripts/desktop/native-perf.py).
    providers.gradleProperty("perfReport").orNull?.let { jvmArgs("-Dletta.desktop.perfReport=$it") }

    // The GraalVM native image is the release build (release.yml, desktop.yml); the JVM distribution
    // is the fallback artifact, from the same source tree. The committed metadata under src/main/graalvm
    // covers what static analysis cannot see (JNA, JNI, reflection, proxies). Refresh it by walking the
    // app under the agent and committing the merged result:
    //   :desktop:runWithNativeAgent -PnucleusGraalvm=true -ProuteWalk=2500 -PdesktopUserHome=<profile>
    // (the retrace job in desktop-graalvm.yml runs exactly that). Do not prune it with
    // cleanupGraalvmMetadata: that drops JNI access automerge's native side needs (its loader then
    // dies). The native tasks exist only with -PnucleusGraalvm=true, so JVM packaging and tests never
    // configure the GraalVM toolchain.
    graalvm {
        isEnabled = providers.gradleProperty("nucleusGraalvm").orNull.toBoolean()
        imageName = "baken"
        javaLanguageVersion = 25
        // JNA resolves the platform's default code page by name (Cp1252 on Windows) when it loads.
        allCharsets = true
        // The heap cap baked into the image: a quarter of RAM, like the JVM build's compact heap.
        maxHeapSizePercent = 25
        // The executable's main thread runs the whole Tao event loop and composition, which nest far
        // deeper than the 1 MB a Windows linker reserves by default; Linux takes ulimit's 8 MB.
        if (isWindowsHost) buildArgs.add("-H:NativeLinkerOption=/STACK:16777216")
        // Serial GC sizes the young generation at 10% of the max heap: 1.6 GB on a 64 GB machine, so UI
        // allocation churn fills a huge eden before the first young collection and the pages stay
        // resident. A 32 MB young generation (as -Xmn32m) keeps the session's working set ~8% lower.
        buildArgs.add("-R:MaxNewSize=33554432")
        // After a collection Serial GC keeps free heap chunks committed for reuse (54 MB of them with
        // 6 MB live, before the young cap). Keeping at most 8 MB free hands the rest back to the OS.
        buildArgs.add("-R:MaxHeapFree=8388608")
        nativeImageConfigBaseDir.set(layout.projectDirectory.dir("src/main/graalvm"))
        // A/B knobs for the perf harness (desktop-graalvm.yml's native_args input), off by default:
        // -PnativeImageArgs="<extra native-image args>", -PnativeGc=SERIAL|G1|EPSILON, -PnativeDistribution=COMMUNITY|ORACLE.
        providers.gradleProperty("nativeImageArgs").orNull?.split(' ')?.filter(String::isNotBlank)?.let(buildArgs::addAll)
        providers.gradleProperty("nativeGc").orNull?.let { garbageCollector = NativeImageGarbageCollector.valueOf(it) }
        providers.gradleProperty("nativeDistribution").orNull?.let { toolchain { distribution = GraalvmDistribution.valueOf(it) } }
    }

    // Nucleus' JVM startup pack: compact heap (-Xms32m, MaxRAMPercentage=25), one flattened jar,
    // GC while idle (minimized or unfocused), and capped glibc malloc arenas on Linux. Two knobs
    // stay off: serialGc, because Skiko's periodic System.gc() would become a stop-the-world full
    // collection (see ExplicitGCInvokesConcurrent above), and lastJdk, which the explicit JBR
    // javaHome already disables (the JBR carries the touch IME bridge).
    nucleusOptimization = true
    nucleusOptimization {
        serialGc = false
        lastJdk = false
    }

    nativeDistributions {
        appResourcesRootDir.set(project.layout.buildDirectory.dir("generated/desktop-app-resources"))
        homepage = "https://github.com/oculairmedia/baken"
        if (providers.gradleProperty("nucleusAllFormats").orNull.toBoolean()) {
            targetFormats(*TargetFormat.entries.toTypedArray())
        } else if (isLinuxHost) {
            if (providers.gradleProperty("desktopLinuxDeb").orNull.toBoolean()) {
                targetFormats(TargetFormat.AppImage, TargetFormat.Deb)
            } else {
                targetFormats(TargetFormat.AppImage)
            }
        } else {
            targetFormats(TargetFormat.Exe, TargetFormat.Msi)
        }
        // letta-mobile-q056w: the packaged runtime is jlinked to the default module set plus these.
        // `jdeps --print-module-deps --ignore-missing-deps` over the packaged jars names everything
        // but java.management (reached through jdk.management) and the ServiceLoader-only charsets
        // and zipfs providers. A class from a missing module fails at runtime, not at packaging:
        // ManagementFactory crashed every installed launch (DesktopMemoryPressureMonitor).
        // letta-mobile-qxy9d: jdk.httpserver comes from the sink's nucleus.media-player
        // (mediaplayer.desktop.HeaderProxy/OfflineServer serve range requests through
        // com.sun.net.httpserver.HttpServer); the check below failed packaging without it.
        modules(
            "java.compiler",
            "java.instrument",
            "java.management",
            "java.sql",
            "jdk.charsets",
            "jdk.httpserver",
            "jdk.management",
            "jdk.net",
            "jdk.security.auth",
            "jdk.unsupported",
            "jdk.zipfs",
        )
        // Startup is dominated by loading and linking ~180 jars' classes. Packaging launches the
        // app once in training mode (it exits itself: DesktopAotTraining.kt) and ships the JVM's
        // AOT cache beside it, so installed launches start with those classes already loaded and
        // linked. -PnucleusAotCache=false skips the training run for a quicker local package.
        // Keep the Windows AOT behavior. Linux starts without a machine-specific training cache.
        enableAotCache = providers.gradleProperty("nucleusAotCache").orNull?.toBoolean() ?: !isLinuxHost
        // letta-mobile-j7trt: packageName is the install identity. It names the jpackage launcher
        // (Baken.exe, bin/Baken) and its .cfg, the Windows install directory
        // (%LOCALAPPDATA%\Programs\Baken), electron-builder's appId (`com.app.Baken`, from which the
        // NSIS install GUID derives), the npm name and the Windows Nucleus app id. It was
        // "Meridian Desktop" until 0.31: the NSIS installer retires that install through
        // packaging/windows/retire-meridian-desktop.nsh, and the MSI upgrades in place through the
        // unchanged upgradeUuid. appName is the display name: productName (installer, Start Menu,
        // uninstall entry), the Linux .desktop Name= and the macOS bundle name.
        packageName = "Baken"
        appName = brand.name
        packageVersion = computeDesktopPackageVersion().get()
        description = "${brand.name} desktop client."
        copyright = "Copyright (C) 2026 Oculair"
        vendor = "Oculair"
        // File names only: the updater picks the installer by extension and arch from latest.yml.
        artifactName = $$"baken-${version}-${os}-${arch}.${ext}"
        // The scheme is identity (existing links and registrations); only its label is display.
        protocol(brand.name, "baken")

        publish {
            github {
                enabled = true
                owner = "oculairmedia"
                repo = "baken"
                channel = ReleaseChannel.Latest
                releaseType = ReleaseType.Release
            }
        }

        windows {
            // Preserve the existing installer identity and discoverability
            // while moving packaging from Compose Desktop to Nucleus.
            // The app icon, 16-256 px, from the brand source.
            iconFile.set(rootProject.file(brand.iconIco))
            menuGroup = brand.name
            menu = true
            shortcut = true
            perUserInstall = true
            // Unchanged since Letta Desktop: the MSI's UpgradeCode, so every MSI upgrades the last in place.
            upgradeUuid = "44e25263-67d4-443c-b85c-655a41118add"
            nsis {
                createDesktopShortcut = true
                createStartMenuShortcut = true
                // Removes the "Meridian Desktop" install and registers baken:// (see the script).
                includeScript.set(project.file("packaging/windows/retire-meridian-desktop.nsh"))
            }
            providers.environmentVariable("WINDOWS_SIGNING_CERTIFICATE").orNull?.let { certificate ->
                signing {
                    enabled = true
                    certificateFile.set(file(certificate))
                    certificatePassword = providers.environmentVariable("WINDOWS_SIGNING_PASSWORD").orNull
                    algorithm = SigningAlgorithm.Sha256
                    timestampServer = "http://timestamp.digicert.com"
                }
            }
        }

        macOS {
            bundleID = "ca.oculair.baken.desktop"
            appCategory = "public.app-category.productivity"
            dockName = brand.name
            iconFile.set(rootProject.file(brand.iconIcns))
            // Voice mode records through Java Sound and dictates through Nucleus speech recognition
            // (SFSpeechRecognizer), which refuses to ask without both usage descriptions.
            infoPlist {
                extraKeysRawXml = """
                    <key>NSMicrophoneUsageDescription</key>
                    <string>Voice mode and dictation use the microphone.</string>
                    <key>NSSpeechRecognitionUsageDescription</key>
                    <string>Dictation transcribes your speech on this Mac.</string>
                """.trimIndent()
            }
            providers.environmentVariable("APPLE_SIGNING_IDENTITY").orNull?.let { signingIdentity ->
                signing {
                    sign.set(true)
                    identity.set(signingIdentity)
                }
            }
            val appleId = providers.environmentVariable("APPLE_NOTARIZATION_ID").orNull
            val applePassword = providers.environmentVariable("APPLE_NOTARIZATION_PASSWORD").orNull
            val appleTeam = providers.environmentVariable("APPLE_TEAM_ID").orNull
            if (appleId != null && applePassword != null && appleTeam != null) {
                notarization {
                    this.appleID.set(appleId)
                    password.set(applePassword)
                    teamID.set(appleTeam)
                }
            }
        }

        linux {
            // The app icon at 512 px from the brand source, used for the .desktop entry.
            iconFile.set(rootProject.file(brand.iconPng))
            appCategory = "Utility"
            // Ties running windows to the installed launcher entry (the WM class the app sets).
            // The .desktop file is named after packageName, so the entry and the class are both baken.
            packageName = "baken"
            startupWMClass = "baken"
            // Inline chat audio and video play through the system's GStreamer (1.20+ with playbin3 and
            // the base, good, bad and libav plugins); Nucleus media does not bundle it and the AppImage
            // cannot declare it. Without it the cards say what to install instead of offering controls.
            debDepends = listOf(
                "gstreamer1.0-plugins-base",
                "gstreamer1.0-plugins-good",
                "gstreamer1.0-plugins-bad",
                "gstreamer1.0-libav",
            )
        }
    }
}

// electron-builder 26.15.5 otherwise selects appimage-12.0.1 and bundles a
// GTK2 indicator dependency chain. Use its supported toolset-path override.
val desktopAppImageToolsArchive = layout.buildDirectory.file("downloads/appimage-tools-1.0.3.tar.gz")
val desktopAppImageToolsDir = layout.buildDirectory.dir("desktop-appimage-tools")
val downloadDesktopAppImageTools = tasks.register<Exec>("downloadDesktopAppImageTools") {
    onlyIf { isLinuxHost }
    inputs.file(desktopLinuxRuntimeScript)
    val digest = "84021a78ee214ae6fd33a2d62a92ba25542dd10bc86bf117a9b2d0bba44e7665"
    inputs.property("sha256", digest)
    outputs.file(desktopAppImageToolsArchive)
    commandLine(
        "bash", desktopLinuxRuntimeScript.asFile.absolutePath, "download",
        "https://github.com/electron-userland/electron-builder-binaries/releases/download/" +
            "appimage%401.0.3/appimage-tools-runtime-20251108.tar.gz",
        desktopAppImageToolsArchive.get().asFile.absolutePath, "256", digest,
    )
}
val prepareDesktopAppImageTools = tasks.register<Exec>("prepareDesktopAppImageTools") {
    onlyIf { isLinuxHost }
    dependsOn(downloadDesktopAppImageTools)
    inputs.file(desktopLinuxRuntimeScript)
    inputs.file(desktopAppImageToolsArchive)
    outputs.dir(desktopAppImageToolsDir)
    commandLine(
        "bash", desktopLinuxRuntimeScript.asFile.absolutePath, "appimage-tools",
        desktopAppImageToolsArchive.get().asFile.absolutePath,
        desktopAppImageToolsDir.get().asFile.absolutePath,
    )
}

if (isLinuxHost) {
    tasks.withType<dev.nucleusframework.desktop.application.tasks.AbstractElectronBuilderPackageTask>().configureEach {
        if (targetFormat == TargetFormat.AppImage) {
            dependsOn(prepareDesktopAppImageTools)
            inputs.dir(desktopAppImageToolsDir)
            doFirst {
                val toolsPath = desktopAppImageToolsDir.get().asFile.absolutePath
                check(System.getenv("APPIMAGE_TOOLS_PATH") == null) {
                    "Unset APPIMAGE_TOOLS_PATH: Linux packaging uses the pinned GTK3 toolset"
                }
                // electron-builder loads this from its project directory (destinationDir).
                // The generated configuration and this build path never enter the app image.
                destinationDir.file("electron-builder.env").get().asFile.apply {
                    parentFile.mkdirs()
                    writeText("APPIMAGE_TOOLS_PATH='$toolsPath'\n")
                }
                // Nucleus 2.1.5 only writes this generated file when absent. Refresh it
                // so an incremental version change also reaches the outer AppImage.
                val metadata = destinationDir.file("package.json").get().asFile
                check(!metadata.exists() || metadata.delete()) { "Cannot refresh AppImage metadata: $metadata" }
            }
        }
    }
}

val desktopRuntimeSourceDir = layout.projectDirectory.dir("runtime")
val desktopNodeArchive = layout.buildDirectory.file("downloads/$desktopNodeArchiveName")
val desktopNodeRuntimeRoot = layout.buildDirectory.dir("desktop-node-runtime")
val desktopNodeExtractDir = desktopNodeRuntimeRoot.map { it.dir("node-v$desktopNodeVersion-$desktopNodePlatform") }
val desktopRuntimeInstallDir = layout.buildDirectory.dir("desktop-letta-code-runtime")
val desktopAppResourcesDir = layout.buildDirectory.dir("generated/desktop-app-resources")
val desktopBundledRuntimeDir = desktopAppResourcesDir.map { it.dir("$desktopRuntimePlatform/letta-code-runtime") }

val downloadDesktopNodeRuntime = tasks.register<Exec>("downloadDesktopNodeRuntime") {
    enabled = isDesktopRuntimeHost
    inputs.property("nodeVersion", desktopNodeVersion)
    inputs.property("sha256", desktopNodeArchiveSha256)
    inputs.file(desktopDownloadScript)
    outputs.file(desktopNodeArchive)
    inputs.file(desktopLinuxRuntimeScript)
    if (isWindowsHost) {
        commandLine(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-File",
            desktopDownloadScript.asFile.absolutePath,
            "-Url",
            "https://nodejs.org/dist/v$desktopNodeVersion/$desktopNodeArchiveName",
            "-OutFile",
            desktopNodeArchive.get().asFile.absolutePath,
            "-Algorithm",
            "SHA256",
            "-Expected",
            desktopNodeArchiveSha256,
        )
    } else {
        commandLine(
            "bash", desktopLinuxRuntimeScript.asFile.absolutePath,
            "download", "https://nodejs.org/dist/v$desktopNodeVersion/$desktopNodeArchiveName",
            desktopNodeArchive.get().asFile.absolutePath, "256", desktopNodeArchiveSha256,
        )
    }
}

val extractDesktopNodeRuntime = tasks.register<Exec>("extractDesktopNodeRuntime") {
    enabled = isDesktopRuntimeHost
    dependsOn(downloadDesktopNodeRuntime)
    inputs.file(desktopExtractScript)
    inputs.file(desktopNodeArchive)
    outputs.dir(desktopNodeExtractDir)
    inputs.file(desktopLinuxRuntimeScript)
    if (isWindowsHost) {
        commandLine(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-File",
            desktopExtractScript.asFile.absolutePath,
            "-Archive",
            desktopNodeArchive.get().asFile.absolutePath,
            "-ExtractTo",
            desktopNodeRuntimeRoot.get().asFile.absolutePath,
            "-Target",
            desktopNodeExtractDir.get().asFile.absolutePath,
        )
    } else {
        commandLine(
            "bash", desktopLinuxRuntimeScript.asFile.absolutePath,
            "extract", desktopNodeArchive.get().asFile.absolutePath,
            desktopNodeExtractDir.get().asFile.absolutePath,
        )
    }
}

val prepareDesktopRuntimeInstallDir = tasks.register<Copy>("prepareDesktopRuntimeInstallDir") {
    from(desktopRuntimeSourceDir)
    include("package.json", "package-lock.json", "runtime-manifest.json")
    into(desktopRuntimeInstallDir)
}

val installDesktopLettaCodeRuntime = tasks.register<Exec>("installDesktopLettaCodeRuntime") {
    enabled = isDesktopRuntimeHost
    dependsOn(extractDesktopNodeRuntime)
    dependsOn(prepareDesktopRuntimeInstallDir)
    inputs.files(
        desktopRuntimeSourceDir.file("package.json"),
        desktopRuntimeSourceDir.file("package-lock.json"),
    )
    inputs.file(desktopNpmCiScript)
    inputs.property("lettaCodeVersion", desktopLettaCodeVersion)
    outputs.dir(desktopRuntimeInstallDir.map { it.dir("node_modules") })
    inputs.file(desktopLinuxRuntimeScript)
    if (isWindowsHost) {
        commandLine(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-File",
            desktopNpmCiScript.asFile.absolutePath,
            "-NpmCmd",
            desktopNodeExtractDir.get().file("npm.cmd").asFile.absolutePath,
            "-WorkDir",
            desktopRuntimeInstallDir.get().asFile.absolutePath,
        )
    } else {
        commandLine(
            "bash", desktopLinuxRuntimeScript.asFile.absolutePath,
            "npm", desktopNodeExtractDir.get().asFile.absolutePath,
            desktopRuntimeInstallDir.get().asFile.absolutePath,
        )
    }
}

val prepareDesktopLettaCodeRuntime = tasks.register<Exec>("prepareDesktopLettaCodeRuntime") {
    enabled = isDesktopRuntimeHost
    dependsOn(installDesktopLettaCodeRuntime)
    inputs.file(desktopStageRuntimeScript)
    inputs.file(desktopNodeExtractDir.map { it.file(if (isWindowsHost) "node.exe" else "bin/node") })
    inputs.dir(desktopRuntimeInstallDir)
    val patches = rootProject.layout.projectDirectory.dir("../scripts/appserver/runtime-patches")
    inputs.files(patches.file("prepare-desktop.mjs"), patches.file("letta-code-patch-loader.mjs"))
    outputs.dir(desktopBundledRuntimeDir)
    inputs.file(desktopLinuxRuntimeScript)
    if (isWindowsHost) {
        commandLine(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-File",
            desktopStageRuntimeScript.asFile.absolutePath,
            "-NodeExe",
            desktopNodeExtractDir.get().file("node.exe").asFile.absolutePath,
            "-InstallDir",
            desktopRuntimeInstallDir.get().asFile.absolutePath,
            "-DestDir",
            desktopBundledRuntimeDir.get().asFile.absolutePath,
        )
    } else {
        commandLine(
            "bash", desktopLinuxRuntimeScript.asFile.absolutePath,
            "stage", desktopNodeExtractDir.get().file("bin/node").asFile.absolutePath,
            desktopRuntimeInstallDir.get().asFile.absolutePath, desktopBundledRuntimeDir.get().asFile.absolutePath,
        )
    }
}

tasks.configureEach {
    if (name == "prepareAppResources") dependsOn(prepareDesktopLettaCodeRuntime)
}

/*
 * The lcp runtime patch loader and the profile-provider mod (scripts/appserver/runtime-patches, the
 * files a Linux host loads), beside letta-code-runtime: the desktop runtime registers the loader
 * through NODE_OPTIONS and installs the mod into letta-code's global mods directory
 * (LettaCodeRuntimePatches.prepareLaunch).
 */
val desktopRuntimePatchesSource = rootProject.layout.projectDirectory.dir("../scripts/appserver/runtime-patches")
val desktopBundledRuntimePatchesDir = desktopAppResourcesDir.map { it.dir("$desktopRuntimePlatform/lcp-runtime-patches") }
val stageDesktopRuntimePatches = tasks.register<Sync>("stageDesktopRuntimePatches") {
    from(desktopRuntimePatchesSource) {
        include("letta-code-patch-register.mjs", "letta-code-patch-loader.mjs", "mods/profile-provider.mjs")
    }
    into(desktopBundledRuntimePatchesDir)
    doLast {
        val staged = desktopBundledRuntimePatchesDir.get().asFile
        listOf("letta-code-patch-register.mjs", "letta-code-patch-loader.mjs", "mods/profile-provider.mjs").forEach { file ->
            check(staged.resolve(file).isFile) { "Runtime patch file missing from $desktopRuntimePatchesSource: $file" }
        }
    }
}

tasks.configureEach {
    if (name == "prepareAppResources") dependsOn(stageDesktopRuntimePatches)
}

// CI invokes this integration test after jpackage has produced the host app image.
tasks.register<JavaExec>("verifyDesktopRuntimePatches") {
    group = "verification"
    description = "Compare node.info patch counts and digests from the staged and packaged CLI."
    dependsOn(prepareDesktopLettaCodeRuntime, stageDesktopRuntimePatches)
    mustRunAfter("packageDistributionForCurrentOS")
    mainClass.set("ca.oculair.baken.desktop.runtime.StagedRuntimeCheck")
    classpath = sourceSets.test.get().runtimeClasspath
    args(
        desktopBundledRuntimeDir.get().asFile.parentFile.absolutePath,
        layout.buildDirectory.dir("compose/binaries/main/app").get().asFile.absolutePath,
        desktopLettaCodeVersion,
        desktopRuntimePins.getProperty("lcpPatchesApplied"),
    )
}

/*
 * The native Rive mascot renderer (avatar/renderer-rive/native/desktop). It is built outside Gradle -
 * VS 2022 or Linux EGL/OpenGL, scripted by build-bridge.sh - and handed in by path:
 *   -PriveBridge=C:\path\to\rive_desktop_bridge.dll   or   LETTA_RIVE_BRIDGE_DLL
 * It is staged into the app resources, so `:desktop:run` and the installed app both find it through
 * compose.application.resources.dir (RiveBridgeNative.PATH). Without it every agent draws the
 * gradient orb, so Linux packaging always requires it; Windows permits -PallowMissingRiveBridge=true.
 */
val riveBridgeSource: String? = providers.gradleProperty("riveBridge")
    .orElse(providers.environmentVariable("LETTA_RIVE_BRIDGE"))
    .orElse(providers.environmentVariable("LETTA_RIVE_BRIDGE_DLL"))
    .orNull
    ?.takeIf { it.isNotBlank() }
val allowMissingRiveBridge = providers.gradleProperty("allowMissingRiveBridge").orNull.toBoolean()
val riveBridgeFileName = if (isWindowsHost) "rive_desktop_bridge.dll" else "librive_desktop_bridge.so"
val stagedRiveBridge = desktopAppResourcesDir.map { it.file("$desktopRuntimePlatform/$riveBridgeFileName") }
val stageDesktopRiveBridge = tasks.register("stageDesktopRiveBridge") {
    val source = riveBridgeSource?.let(::File)
    val target = stagedRiveBridge.get().asFile
    enabled = isDesktopRuntimeHost
    inputs.property("source", riveBridgeSource.orEmpty())
    source?.takeIf { it.isFile }?.let { inputs.file(it) }
    outputs.file(target)
    doLast {
        if (source == null) {
            // Nothing handed in: make sure a library staged by an earlier build does not linger silently.
            target.delete()
            logger.warn("stageDesktopRiveBridge: missing native mascot renderer; pass -PriveBridge / LETTA_RIVE_BRIDGE")
            return@doLast
        }
        require(source.isFile) { "Rive bridge not found at $source (-PriveBridge / LETTA_RIVE_BRIDGE)" }
        target.parentFile.mkdirs()
        source.copyTo(target, overwrite = true)
        logger.lifecycle("stageDesktopRiveBridge: staged $source")
    }
}

tasks.configureEach {
    if (name == "prepareAppResources") dependsOn(stageDesktopRiveBridge)
}

/*
 * The Rust core's combined library (core-ffi, ffi-release profile) for the opt-in core slice
 * (-PbakenCoreSlice=true, -Dbaken.coreSlice=true or BAKEN_CORE_SLICE=1; CoreSliceLauncher). Handed in
 * like the Rive bridge, -PbakenCoreLibrary=path or BAKEN_CORE_LIBRARY, or found in core/target/ffi-release.
 * Staged into the app resources, so `:desktop:run` and the installed app both find it through
 * compose.application.resources.dir. `:desktop:run` and the tests work without it; packaging an
 * installer refuses to (the check after this block) unless -PallowMissingBakenCore=true.
 */
val bakenCoreFileName = if (isWindowsHost) "baken_core.dll" else "libbaken_core.so"
val bakenCoreExplicit: String? = providers.gradleProperty("bakenCoreLibrary")
    .orElse(providers.environmentVariable("BAKEN_CORE_LIBRARY"))
    .orNull
    ?.takeIf { it.isNotBlank() }
val bakenCoreSource: File? = bakenCoreExplicit?.let(::File)
    ?: rootDir.resolve("../core/target/ffi-release/$bakenCoreFileName").takeIf { it.isFile }
val stagedBakenCore = desktopAppResourcesDir.map { it.file("$desktopRuntimePlatform/$bakenCoreFileName") }
val speechLibs = fileTree(rootDir.resolve("../scripts")) { include("*/speech.properties") }.files
    .sorted().flatMap { descriptor ->
        val metadata = Properties().apply { descriptor.inputStream().use { load(it) } }
        checkNotNull(metadata.getProperty("desktop")) { "Missing desktop in $descriptor" }.split(' ')
    }.distinct().map { System.mapLibraryName(it) }.also { check(it.isNotEmpty()) }
val stageDesktopBakenCore = tasks.register("stageDesktopBakenCore") {
    val source = bakenCoreSource
    val target = stagedBakenCore.get().asFile
    val companions = speechLibs.associate { name ->
        target.resolveSibling(name) to source?.resolveSibling(name)?.takeIf { it.isFile }
    }
    inputs.files(companions.values.filterNotNull())
    outputs.files(companions.keys)
    enabled = isDesktopRuntimeHost
    inputs.property("source", source?.absolutePath.orEmpty())
    source?.takeIf { it.isFile }?.let { inputs.file(it) }
    outputs.file(target)
    doLast {
        companions.forEach { (file, input) ->
            file.delete()
            input?.copyTo(file, overwrite = true)
        }
        if (source == null) {
            target.delete()
            return@doLast
        }
        require(source.isFile) { "baken_core not found at $source (-PbakenCoreLibrary / BAKEN_CORE_LIBRARY)" }
        target.parentFile.mkdirs()
        source.copyTo(target, overwrite = true)
        logger.lifecycle("stageDesktopBakenCore: staged $source")
    }
}

tasks.configureEach {
    if (name == "prepareAppResources") dependsOn(stageDesktopBakenCore)
}

tasks.configureEach {
    if (!(name.startsWith("createDistributable") ||
            name.startsWith("createReleaseDistributable") ||
            // The native image ships the same app resources beside its executable (copyGraalvmAppResources).
            name.startsWith("createGraalvmNativeDistributable") ||
            name.startsWith("packageGraalvm") ||
            name.startsWith("packageDistributionForCurrentOS") ||
            name.startsWith("packageReleaseDistributionForCurrentOS"))) return@configureEach
    val staged = stagedRiveBridge
    doFirst {
        if (!isDesktopRuntimeHost || (isWindowsHost && allowMissingRiveBridge)) return@doFirst
        check(staged.get().asFile.isFile) {
            "No $riveBridgeFileName staged: this installer would ship without the mascot renderer. " +
                "Build it with avatar/renderer-rive/native/desktop/build-bridge.sh and pass " +
                "-PriveBridge=<native library> (or LETTA_RIVE_BRIDGE)."
        }
    }
    val stagedCore = stagedBakenCore
    val companions = speechLibs
    val allowMissingCore = providers.gradleProperty("allowMissingBakenCore").orNull.toBoolean()
    doFirst {
        if (!isDesktopRuntimeHost || allowMissingCore) return@doFirst
        companions.forEach { check(stagedCore.get().asFile.resolveSibling(it).isFile) { "Missing $it" } }
        check(stagedCore.get().asFile.isFile) {
            "No $bakenCoreFileName staged: this installer would ship without the Rust core. Build it with " +
                "`cargo build -p core-ffi --lib --profile ffi-release` in core/ and pass -PbakenCoreLibrary=<library> " +
                "(or BAKEN_CORE_LIBRARY), or -PallowMissingBakenCore=true for a local installer that does not need it."
        }
    }
}

/*
 * letta-mobile-qxy9d: Nucleus 3.0.1's startup pack (nucleusOptimization) merges every runtime jar
 * into one flattened.jar (:desktop:flattenJars). The merge dedupes entry names first-wins, so the
 * merged jar keeps ONE input jar's module-info.class and silently drops the other ~180 jars'
 * descriptors: it claims one module's identity while containing every module's classes. With the
 * sink's classpath the surviving descriptor is org.freedesktop.dbus.transport.jre
 * (dbus-java-transport-native-unixsocket, which filekit-dialogs pulls in), and it `requires
 * org.freedesktop.dbus` -- the core jar's descriptor that the merge dropped. jdeps
 * (verifyBundledModules below) resolves that stale descriptor as a root module and dies: "Module
 * org.freedesktop.dbus not found, required by org.freedesktop.dbus.transport.jre" -- a hard
 * module-resolution error that --ignore-missing-deps does not cover. A merged classpath jar is not
 * a module, so strip every module-info.class (root and META-INF/versions/<n>) from it: JPMS
 * consumers then analyze its classes instead of resolving a descriptor that no longer describes
 * anything, and the app itself runs the jar on the classpath, where descriptors are never read.
 *
 * letta-mobile-3w20c: the same rewrite drops the libopus JNI builds of every other platform.
 * kopus-jvm (live-call codec, #3099) is a universal jar: five libopus_jni builds, ~5 MB each and
 * barely compressible (79-83% of their size once deflated), added ~20 MB to the Windows installers
 * (EXE 343.2 -> 363.2 MB, MSI 344.9 -> 365.0 MB) and pushed them over the 360 MB ceiling. Its
 * OpusLoader picks `native/<os>/<arch>/libopus_jni.<ext>` from os.name/os.arch alone, so an x64
 * host only ever opens its own entry; the other four have no caller on this host and the packaged
 * app is single-platform (x64). The host's own entry is asserted present, so a kopus layout change
 * fails packaging instead of shipping an app whose live calls cannot load libopus.
 */
// withType().configureEach, not tasks.named(): the plugin registers flattenJars lazily, after this
// script body runs, and the type filter never realizes tasks (like the configureEach blocks above).
tasks.withType(dev.nucleusframework.desktop.tasks.AbstractJarsFlattenTask::class.java).configureEach {
    val staleModuleDescriptor = Regex("META-INF/versions/\\d+/module-info\\.class")
    // The libopus JNI the packaged app loads on this host. Everything else under the pattern is dead weight.
    // Only the Windows and Linux hosts package an installer; any other host (a Mac developer running the
    // startup pack) keeps every build rather than guess which one it needs.
    val trimOpusNatives = isDesktopRuntimeHost
    val hostOpusNative = if (isWindowsHost) "native/windows/x86_64/libopus_jni.dll" else "native/linux/x86_64/libopus_jni.so"
    val anyOpusNative = Regex("native/(windows|linux|macos)/[^/]+/libopus_jni\\.(dll|so|dylib)")
    doLast {
        val merged = flattenedJar.get().asFile
        val rewritten = File(merged.parentFile, "${merged.name}.without-module-infos")
        // The rename happens after ZipFile is closed: Windows refuses to replace a file that is still open.
        val dropped = ZipFile(merged).use { zip ->
            check(!trimOpusNatives || zip.getEntry(hostOpusNative) != null) {
                "flattenJars: $hostOpusNative is missing from the merged jar; live calls could not load libopus on this host."
            }
            val descriptors = zip.entries().asSequence()
                .filter {
                    it.name == "module-info.class" || staleModuleDescriptor.matches(it.name) ||
                        (trimOpusNatives && anyOpusNative.matches(it.name) && it.name != hostOpusNative)
                }
                .map { it.name }.toSet()
            if (descriptors.isEmpty()) return@use 0
            ZipOutputStream(BufferedOutputStream(rewritten.outputStream(), 1 shl 16)).use { out ->
                zip.entries().asSequence().filter { it.name !in descriptors }.forEach { entry ->
                    val copy = ZipEntry(entry.name).apply {
                        time = entry.time
                        if (entry.method == ZipEntry.STORED) {
                            method = ZipEntry.STORED
                            size = entry.size
                            crc = entry.crc
                            compressedSize = entry.size
                        } else {
                            method = ZipEntry.DEFLATED
                        }
                    }
                    out.putNextEntry(copy)
                    zip.getInputStream(entry).use { input -> input.copyTo(out) }
                    out.closeEntry()
                }
            }
            descriptors.size
        }
        if (dropped == 0) return@doLast
        Files.move(rewritten.toPath(), merged.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        logger.lifecycle(
            "flattenJars: dropped $dropped entries from the merged jar (stale module-info descriptors, a merged " +
                "classpath jar is not a module; libopus JNI builds for other platforms, kept $hostOpusNative).",
        )
    }
}

/*
 * letta-mobile-u4u8q: :desktop:packageUberJarForCurrentOS (the Nucleus plugin's Jar task that re-packs
 * flattened.jar for the GraalVM native build) failed with "Archive contains more than 65535 entries.
 * To build this archive, please enable the zip64 extension." once the merged runtime classpath
 * crossed the classic zip entry limit (main was green at 19418f1887 and red from the kitchen-sink
 * merge #3113 on: the merged jar was already close to the limit, and the jar holds every dependency's
 * classes, so any growth tips it over). Gradle's Zip tasks default to zip64 off; the JDK's
 * ZipFile/JarFile and GraalVM's native-image classpath reader both read zip64 archives, so
 * enabling it on this one task is all that is needed. Matched by name so no other Jar task
 * changes, and withType().configureEach so the lazily registered task is never realized early.
 */
tasks.withType(org.gradle.jvm.tasks.Jar::class.java).configureEach {
    if (name == "packageUberJarForCurrentOS") isZip64 = true
}

tasks.configureEach {
    if (name == "checkRuntime" || name == "checkReleaseRuntime") dependsOn(extractDesktopJbr)
}

/**
 * Verify the JBR we're about to package IS actually a JetBrains Runtime.
 * Runs against the source JBR (extractDesktopJbr's output) before jpackage
 * runs, because jpackage strips IMPLEMENTOR/JAVA_VENDOR from the bundled
 * runtime/release â€” there is no reliable post-package signal that the
 * runtime is JBR vs stock OpenJDK. Treating this as a `doLast` rather
 * than a Gradle config-time check means extractDesktopJbr has already
 * populated the directory by the time we read it.
 *
 * The vendor guarantee matters: a future toolchain change could silently
 * swap the source back to Temurin and re-break touch IME on every install
 * (Temurin's InputMethod bridge is a no-op for non-Swing text components,
 * so the keyboard never pops on Compose Multiplatform text input).
 */
tasks.configureEach {
    if (!(name.startsWith("createDistributable") ||
            name.startsWith("createReleaseDistributable") ||
            name.startsWith("packageDistributionForCurrentOS"))) return@configureEach
    dependsOn(extractDesktopJbr)
    doLast {
        if (!isDesktopRuntimeHost) return@doLast
        val release = File(desktopJbrHome.get().asFile, "release")
        require(release.isFile) { "Missing JBR release file at $release â€” extractDesktopJbr did not produce one." }
        val props = release.readLines().associate { line ->
            val key = line.substringBefore('=', missingDelimiterValue = "").trim()
            val value = line.substringAfter('=', missingDelimiterValue = "").trim().trim('"')
            key to value
        }
        val implementor = props["IMPLEMENTOR"].orEmpty()
        val vendor = props["JAVA_VENDOR"].orEmpty()
        val isJbr = implementor.contains("JetBrains", ignoreCase = true) ||
            vendor.contains("JetBrains", ignoreCase = true)
        check(isJbr) {
            "Source JBR vendor is \"$implementor\" / \"$vendor\" but must be a JetBrains Runtime build. " +
                "Compose Multiplatform's AWT input bridge requires JBR for touch IME; a " +
                "non-JBR source will produce a non-functional touch keyboard in the installer. " +
                "Check the [jbrArchiveName] and [jbrArchiveSha512] constants â€” they pin to a " +
                "specific JBR release and rejecting repointing to a different runtime."
        }
        logger.lifecycle("verifyJbrSource: bundled runtime is JBR ($implementor / $vendor).")
    }
}

/**
 * Fails the build when a packaged distribution bundles a runtime too old to
 * load the app's own classes. `:desktop:run` overrides its launcher and so
 * never exercised the packaged runtime â€” the JVM-21 image shipped in
 * v0.17.1 was only discovered by installing it. jpackage writes the
 * image's version metadata into `runtime/release` even though it strips
 * the more identifying fields, so a version check is still reliable.
 *
 * Note: this check intentionally does NOT verify JetBrains vendor â€” see
 * the `verifyJbrSource` doLast above. That guard runs against the
 * pre-package JBR source so the vendor can still be confirmed before
 * jpackage strips it.
 */
fun verifyBundledRuntime(distributableDir: File) {
    val release = distributableDir.walkTopDown()
        .firstOrNull { it.name == "release" && it.parentFile?.name == "runtime" }
        ?: error("No runtime/release under $distributableDir â€” cannot verify the bundled JVM.")
    val props = release.readLines().associate { line ->
        val key = line.substringBefore('=', missingDelimiterValue = "").trim()
        val value = line.substringAfter('=', missingDelimiterValue = "").trim().trim('"')
        key to value
    }
    val version = props["JAVA_VERSION"].orEmpty()
    require(version.isNotBlank()) { "No JAVA_VERSION in $release â€” cannot verify the bundled JVM." }
    val feature = version.substringBefore('.').toIntOrNull()
        ?: error("Unparseable JAVA_VERSION \"$version\" in $release.")
    check(feature >= minimumRuntimeJdk) {
        "Bundled runtime is Java $version, but the app needs $minimumRuntimeJdk+ to load its own " +
            "dependencies (Jewel ships class-file v69). The installer would fail at startup with " +
            "\"Failed to launch JVM\". Re-run downloadDesktopJbr and repackage."
    }
    logger.lifecycle("verifyBundledRuntime: bundled runtime is Java $version (>= $minimumRuntimeJdk required).")
    verifyBundledModules(distributableDir, release, props["MODULES"].orEmpty().split(' ').filter(String::isNotBlank).toSet())
}

/**
 * letta-mobile-q056w: every JDK module the packaged jars reference is in the jlinked runtime. A
 * missing one is a NoClassDefFoundError at runtime, not a packaging failure, so it is checked here
 * with `jdeps` from the extracted JBR (a full SDK). Hosts without that JBR skip the check; the
 * Windows installer job always has it.
 */
fun verifyBundledModules(distributableDir: File, release: File, bundled: Set<String>) {
    val jdeps = desktopJbrHome.get().asFile.resolve(if (isWindowsHost) "bin/jdeps.exe" else "bin/jdeps")
    if (!jdeps.isFile) {
        logger.lifecycle("verifyBundledModules: no jdeps at $jdeps; skipped.")
        return
    }
    val app = release.parentFile.parentFile
    val jars = app.walkTopDown().filter { it.isFile && it.extension == "jar" }.map { it.relativeTo(app).path }.toList()
    check(jars.isNotEmpty()) { "No jars under $distributableDir - cannot verify the bundled modules." }
    // One run over every jar, so modular jars resolve each other. jdeps takes no @argfile, and
    // ~180 absolute paths overflow a Windows command line, so the paths are relative to the app.
    val command = listOf(jdeps.absolutePath, "--print-module-deps", "--ignore-missing-deps", "--multi-release", "$minimumRuntimeJdk", "-q") + jars
    val process = ProcessBuilder(command).directory(app).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText().trim()
    check(process.waitFor() == 0) { "jdeps failed on the packaged jars:\n$output" }
    val needed = output.lines().last().split(',').map(String::trim).filter(String::isNotEmpty).toSet()
    val missing = needed - bundled
    check(missing.isEmpty()) {
        "The packaged jars need JDK modules the bundled runtime lacks: ${missing.sorted()}. Add them to " +
            "nativeDistributions.modules(...); a missing module crashes the installed app at runtime."
    }
    logger.lifecycle("verifyBundledModules: all ${needed.size} modules the jars need are bundled.")
}

tasks.configureEach {
        if (!(name.startsWith("createDistributable") || name.startsWith("createReleaseDistributable"))) return@configureEach
        doLast {
            outputs.files.files.filter { it.isDirectory }.forEach { distributable ->
                if (isLinuxHost) {
                    // Nucleus 2.1.5 copies resources with File.copyTo, losing executable bits.
                    // Restore them BEFORE electron-builder consumes the jpackage app image.
                    val resources = distributable.walkTopDown().firstOrNull {
                        it.isDirectory && it.name == "resources" && it.resolve("letta-code-runtime/node").isFile
                    } ?: error("Linux bundled runtime resources missing under $distributable")
                    val source = desktopAppResourcesDir.get().dir("linux").asFile
                    resources.walkTopDown().filter { it.isFile }.forEach { packaged ->
                        if (source.resolve(packaged.relativeTo(resources)).canExecute()) {
                            check(packaged.setExecutable(true, false)) { "Cannot restore executable mode: $packaged" }
                        }
                    }
                }
                verifyBundledRuntime(distributable)
            }
        }
    }

// Jewel ships Java-25 bytecode (class-file v69), while this module targets
// JVM 21 for the Iroh binding. Gradle otherwise selects the compile toolchain
// for `run`, which fails before the window is created. Run the dev launcher
// against the extracted JBR so dev iteration matches the packaged runtime
// (in particular, JBR's AWT input bridge is the only thing that produces a
// working touch keyboard on Compose Multiplatform).
afterEvaluate {
    tasks.named<JavaExec>("run") {
        // Dev launches keep a class-data-sharing archive of what startup loaded: the first run
        // writes it, later runs map it instead of loading and verifying those classes again. The
        // JVM rewrites it by itself when the JDK or the jars change.
        jvmArgs(
            "-XX:+AutoCreateSharedArchive",
            "-XX:SharedArchiveFile=${layout.buildDirectory.file("desktop-run.jsa").get().asFile.absolutePath}",
        )
        if (isWindowsHost) {
            dependsOn(extractDesktopJbr)
            val jbrJava = desktopJbrHome.map { it.file("bin/java.exe") }
            javaLauncher.set(provider {
                val executable = jbrJava.get()
                object : JavaLauncher {
                    override fun getExecutablePath() = executable
                    override fun getMetadata() = object : JavaInstallationMetadata {
                        override fun getLanguageVersion() = JavaLanguageVersion.of(minimumRuntimeJdk)
                        override fun getJavaRuntimeVersion() = jbrVersion
                        override fun getJvmVersion() = jbrVersion
                        override fun getVendor() = "JetBrains"
                        override fun getInstallationPath() = desktopJbrHome.get()
                        override fun isCurrentJvm() = false
                    }
                }
            })
            doFirst {
                val resolved = jbrJava.get().asFile
                check(resolved.isFile) { "JBR java missing at $resolved â€” extractDesktopJbr did not produce it." }
            }
        }
    }
}

// Packaging tasks depend on extractDesktopJbr via the verifyJbrSource
// configureEach block above (the doLast needs the directory to exist on
// disk to read its release file). All packaging entry points are covered
// by that match â€” no separate dependency wiring here.

/*
 * Phone preview (docs/development/phone-preview.md): the desktop app as a phone, and a gallery of the
 * shared chat page's phone fixtures. Dev-only - nothing here is packaged, and the normal `run` and
 * the installers are untouched.
 *
 *   ./gradlew :desktop:runPhone             the real app in a Pixel-sized window (LETTA_DESKTOP_PHONE=1)
 *   ./gradlew :desktop:runPhonePlayground   the fixture gallery (no server)
 *   ./gradlew :desktop:runPhoneHot / :desktop:runPhonePlaygroundHot   the same under Compose Hot Reload
 */

// The playground lives in its own source set, so the fixtures (sharedUI-devfixtures) never reach the
// production classpath. It sees desktop's internals (the phone screen, the theme) as a test would.
val phonePlayground: SourceSet = sourceSets.create("phonePlayground") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations.named("phonePlaygroundImplementation") { extendsFrom(configurations.implementation.get()) }
configurations.named("phonePlaygroundRuntimeOnly") { extendsFrom(configurations.runtimeOnly.get()) }
configurations.named("phonePlaygroundCompileClasspath") {
    shouldResolveConsistentlyWith(configurations.getByName("phonePlaygroundRuntimeClasspath"))
}
dependencies {
    "phonePlaygroundImplementation"(project(":sharedUI-devfixtures"))
    // The phone shell's tests render the same fixture screens.
    testImplementation(project(":sharedUI-devfixtures"))
}
kotlin.target.compilations.named("phonePlayground") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

/** The extracted JBR as a launcher, as the `run` task uses it (Jewel needs a 25+ runtime; JBR has the AWT input bridge). */
val desktopJbrLauncher: Provider<JavaLauncher> = provider {
    val executable = desktopJbrHome.get().file("bin/java.exe")
    object : JavaLauncher {
        override fun getExecutablePath() = executable
        override fun getMetadata() = object : JavaInstallationMetadata {
            override fun getLanguageVersion() = JavaLanguageVersion.of(minimumRuntimeJdk)
            override fun getJavaRuntimeVersion() = jbrVersion
            override fun getJvmVersion() = jbrVersion
            override fun getVendor() = "JetBrains"
            override fun getInstallationPath() = desktopJbrHome.get()
            override fun isCurrentJvm() = false
        }
    }
}

/** The git-ignored native Rive bridge, when one was copied into the module (see avatar/renderer-rive/native/desktop). */
val phoneRiveBridge = layout.projectDirectory.file(riveBridgeFileName).asFile

/** What both phone launchers share: the JBR, the app's JVM flags, the Rive bridge and its warning. */
fun JavaExec.configurePhoneLaunch() {
    group = "application"
    workingDir = projectDir
    jvmArgs(
        "--add-opens=java.desktop/sun.awt.windows=ALL-UNNAMED",
        "-XX:+ExplicitGCInvokesConcurrent",
    )
    if (isWindowsHost) {
        dependsOn(extractDesktopJbr)
        javaLauncher.set(desktopJbrLauncher)
    }
    val bridge = riveBridgeSource?.let(::File)?.takeIf { it.isFile } ?: phoneRiveBridge.takeIf { it.isFile }
    if (bridge != null) {
        systemProperty("rive.bridge.path", bridge.absolutePath)
    } else {
        doFirst {
            logger.warn(
                "WARNING: no $riveBridgeFileName (copy it to ${phoneRiveBridge.path}, or pass -PriveBridge=<library>); " +
                    "mascots fall back to orbs in the phone preview.",
            )
        }
    }
}

fun JavaExec.configurePhoneApp() {
    description = "Runs the desktop app as a phone: Pixel 9 Pro window, Touch chat, simulated insets and keyboard."
    mainClass.set("ca.oculair.baken.desktop.MainKt")
    environment("LETTA_DESKTOP_PHONE", "1")
    configurePhoneLaunch()
}

fun JavaExec.configurePhonePlayground() {
    description = "Runs the phone playground: the shared chat page's phone fixtures, live, without a server."
    mainClass.set("ca.oculair.baken.desktop.phone.playground.PhonePlaygroundKt")
    configurePhoneLaunch()
}

tasks.register<JavaExec>("runPhone") {
    classpath = sourceSets.main.get().runtimeClasspath
    configurePhoneApp()
}

tasks.register<JavaExec>("runPhonePlayground") {
    classpath = phonePlayground.runtimeClasspath
    configurePhonePlayground()
}

// Compose Hot Reload (JetBrains Runtime + its agent; the JBR above supports enhanced class
// redefinition). Applied only when a hot task is on the command line, because the plugin also adds
// compiler flags and runtime artifacts that ordinary builds should not carry.
val hotReloadRequested = gradle.startParameter.taskNames.any { name ->
    name.substringAfterLast(':').let { it.startsWith("hot") || it.endsWith("Hot") }
}
if (hotReloadRequested) {
    apply(plugin = "org.jetbrains.compose.hot-reload")
    tasks.register<org.jetbrains.compose.reload.gradle.ComposeHotRun>("runPhoneHot") {
        compilation.set(kotlin.target.compilations.getByName("main"))
        configurePhoneApp()
    }
    tasks.register<org.jetbrains.compose.reload.gradle.ComposeHotRun>("runPhonePlaygroundHot") {
        compilation.set(kotlin.target.compilations.getByName("phonePlayground"))
        configurePhonePlayground()
    }
}
