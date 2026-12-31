import java.time.Duration
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    id("ca.oculair.baken.api-documentation")
    id("org.jetbrains.kotlin.multiplatform")
    // jvmTarget 17 + catalog compileSdk/minSdk for the KMP targets (build-logic).
    id("ca.oculair.baken.kmp.library")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.gitlab.arturbosch.detekt")
    id("org.jetbrains.kotlinx.kover")
}

kover {
    currentProject {
        createVariant("ci") {
            add("jvm")
        }
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom("$rootDir/detekt.yml")
    parallel = true
}

compose.resources {
    // letta-mobile-bglj6.1: one generated Res for the shared chat page's strings.
    packageOfResClass = "ca.oculair.baken.sharedui.resources"
    publicResClass = false
    generateResClass = always
}

kotlin {
    // Every target, wasm included (letta-mobile-o4ygk.4).
    compilerOptions {
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
    }

    android {
        namespace = "ca.oculair.baken.sharedui"

        // letta-mobile-bglj6.1: package the Compose Multiplatform strings into the APK.
        withHostTestBuilder {}
        androidResources {
            enable = true
        }
    }

    jvm()

    // letta-mobile-o4ygk.4: the web client compiles the same shared UI. The required
    // shared-multiplatform job compiles main and test for wasm; the browser tests are not run yet.
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
    }

    sourceSets {
        commonMain {
            dependencies {
                // Domain/transport contracts and projection models stay in
                // :sharedLogic; this module renders them.
                api(project(":sharedLogic"))
                // The mascot's identity model (shape + colour) and presence vocabulary; the picker
                // and the size-tiered avatar composable render them.
                api(project(":avatar:core"))
                api("org.jetbrains.compose.runtime:runtime:1.13.0")
                api("org.jetbrains.compose.foundation:foundation:1.13.0")
                api("org.jetbrains.compose.material3:material3:1.13.0")
                api("org.jetbrains.compose.ui:ui:1.13.0")
                api("org.jetbrains.compose.animation:animation:1.13.0")
                api("com.composables:icons-lucide:1.1.0")
                // Material icon set the lifted desktop composables still use (Lucide is the target; see letta-mobile-nm9te).
                api(libs.compose.desktop.material.icons)
                // A2UI Image widget — coil3.compose.LocalPlatformContext is
                // multiplatform (unlike androidx LocalContext).
                api("io.coil-kt.coil3:coil-compose:3.5.0-beta01")
                // Shared Android/Desktop Markdown paint layer.
                api("com.mikepenz:multiplatform-markdown-renderer-m3:0.41.0")
                api("com.mikepenz:multiplatform-markdown-renderer-code:0.41.0")

                // Block document editor for canvas notes (letta-mobile-4i2z9.7): Notion-style blocks,
                // JSON round trip, undo; Android/JVM/iOS/wasm. MIT.
                implementation("io.github.linreal:cascade-editor:1.9.2")
                // DrawBox canvas editor, vendored (drawbox/VENDORED.md). api: the canvas's public
                // surface takes a DrawBoxController, and hosts and tests build one.
                api(project(":drawbox"))
                // Connector geometry only (letta-mobile-4i2z9.21). Kuiver's EdgePathFactory is a
                // pure function of two points, so it computes where a connector runs while DrawBox
                // keeps owning the element, its selection, undo and eraser. Its graph layout and
                // renderer are deliberately unused here.
                implementation(libs.kuiver)
                // Colour picking (skydoves' colorpicker-compose, Apache-2.0): a colour wheel and a brightness
                // slider drawn with Compose foundation only, so no Material 3 ABI to keep in step with.
                implementation(libs.colorpicker)
                // Picking images for a canvas: the system photo picker (several at once) on
                // Android, a file dialog on desktop. The same library the hosts already use.
                implementation(libs.filekit.core)
                implementation(libs.filekit.dialogs.compose)
                // letta-mobile-bglj6.1: the shared chat page's strings (Compose Multiplatform resources,
                // so Android and desktop read one copy instead of R.string and literals).
                // 1.13.0 parks the UI waiting for its own Unconfined cache loader during
                // forced composition (kobos). Keep the previous stable loader until the
                // UNDISPATCHED fix in 1.14.0-alpha01 ships in a stable release.
                implementation("org.jetbrains.compose.components:components-resources") {
                    version { strictly("1.12.2") }
                }
                // The shared chat page's paged canonical timeline (LazyPagingItems over
                // CanonicalTimelinePresentation.settled). KMP: android, jvm and wasm.
                implementation(libs.androidx.paging.compose)
                // letta-mobile-c3np7.3.11: the shared Home page's drag-to-reorder pinned grid - the
                // library both hosts already use for it. KMP: android, jvm and wasm.
                implementation(libs.reorderable)
                // Inline chat audio and video on every target behind the sharedLogic MediaEngine SPI
                // (NucleusMediaEngine): Media3 on Android, Media Foundation, AVFoundation or system
                // GStreamer 1.20+ on desktop (the video surface needs the Nucleus window runtime), an
                // HTML media element on the web.
                implementation(libs.nucleus.media.player)

                // The OS share sheet behind OutgoingShareSheet (NucleusShareSheet): Android's chooser,
                // Windows' Share UI, macOS' picker, the Linux portal, the Web Share API.
                implementation(libs.nucleus.share)
                // DrawBoxController inherits from androidx.lifecycle.ViewModel; exposed as api so consumers resolve ViewModel hierarchy.
                api(libs.androidx.lifecycle.viewmodel)
            }
        }

        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }

        // Skia-backed actuals shared by desktop and web (letta-mobile-o4ygk.4): both render with
        // Skiko, so the SkSL glow shader and the Skia image decode compile once for both.
        val skikoMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                // letta-mobile-ckmub.17.6: the mascot's frame pipeline (FrameMascotHost) drives the
                // shared Rive runtime and contract; desktop and web bind it with their own renderer.
                // api: RiveFrameScene exposes the contract's RiveInputSink to the renderers.
                api(project(":avatar:renderer-rive"))
            }
        }

        // Android and the web hand inline media bytes to their engines as `data:` URIs; desktop
        // engines read files instead (jvmMain stages them).
        val mediaDataUriMain by creating {
            dependsOn(commonMain.get())
        }

        jvmMain {
            dependsOn(skikoMain)
            dependencies {
                implementation(libs.nucleus.webview)
                implementation(libs.jna.platform)
                implementation(libs.nucleus.core.runtime)
                implementation(libs.nucleus.energy.manager)
                implementation(libs.nucleus.launcher.linux)
                implementation(libs.nucleus.launcher.macos)
                implementation(libs.nucleus.launcher.windows)
                implementation(libs.nucleus.notification.common)
                implementation(libs.nucleus.notification.macos)
                implementation(libs.nucleus.notification.windows)
                implementation(libs.nucleus.system.color)
                // Native Tao cursors (TaoPointerIcons): the Nucleus window maps only a handful of AWT
                // cursors, so grab, not-allowed and the resize cursors come from its own icon set.
                implementation(libs.nucleus.window.runtime)
                implementation(libs.nucleus.application)
                implementation(libs.filekit.dialogs)
                implementation(libs.dbus.java.core)
                implementation(libs.nucleus.menu.macos)
                implementation(libs.nucleus.screen.capture)
            }
        }

        wasmJsMain {
            dependsOn(skikoMain)
            dependsOn(mediaDataUriMain)
        }

        getByName("androidHostTest") {
            dependencies {
                implementation(libs.junit4)
            }
        }

        androidMain {
            dependsOn(mediaDataUriMain)
            dependencies {
                implementation("androidx.webkit:webkit:1.14.0")
                // Turning picked photos upright before they go on a canvas.
                implementation(libs.androidx.exifinterface)
                // letta-mobile-bglj6.1: the shared chat page collects its port with the Android lifecycle.
                implementation(libs.androidx.lifecycle.runtime.compose)
                // letta-mobile-y5q9z: Back folds the canvas bubble's open card.
                implementation(libs.androidx.activity.compose)
            }
        }

        jvmTest {
            dependencies {
                // Model-control UI tests and their light/dark render snapshots (letta-mobile-w4q4p.6.1).
                implementation(libs.compose.desktop.ui.test)
                implementation(libs.junit4)
                implementation(compose.desktop.currentOs)
                // letta-mobile-bglj6.1: Compose UI tests for the shared chat page (runComposeUiTest).
                implementation(libs.compose.desktop.ui.test)
                implementation(kotlin("test"))
                // Property tests that drive generated touch gestures through the shared UI.
                implementation(libs.kotest.property)
                // The phone fixtures (conversation, ports, stand-in mascot) the desktop phone playground shows too.
                implementation(project(":sharedUI-devfixtures"))
                // Stands in for Nucleus types that only a live window can construct.
                implementation(libs.mockk)
            }
        }
    }
}

// Run the real forced remeasure in a fresh process: any previous string lookup
// can hide the regression, and a blocked UI thread cannot cancel itself.
val coldResourceTest by tasks.registering(Test::class) {
    val suite = tasks.named<Test>("jvmTest").get()
    testClassesDirs = suite.testClassesDirs
    classpath = suite.classpath
    javaLauncher.set(suite.javaLauncher)
    filter.includeTestsMatching("*ChatSurfaceRecompositionTest.streamingTokensDoNotRecomposeThePageLayersOrSettledRows")
    timeout.set(Duration.ofSeconds(60))
}
tasks.named("check") { dependsOn(coldResourceTest) }

providers.gradleProperty("touchpadRuns").orNull?.let { runs ->
    tasks.withType<Test>().matching { it.name == "jvmTest" }.configureEach {
        systemProperty("touchpadRuns", runs)
        systemProperty("baken.touchpad.debug", true)
    }
}
