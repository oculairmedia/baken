// Vendored DrawBox (akshay2211/DrawBox v2.1.0, Apache-2.0). See VENDORED.md for what came from
// where and every change made here, so fixes can be offered back upstream.
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    // jvmTarget 17 + catalog compileSdk/minSdk for the KMP targets (build-logic).
    id("com.letta.mobile.kmp.library")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    // Upstream also targets iOS and JS; Letta ships Android, the JVM desktop and wasm (the web
    // client renders :sharedUI, which draws canvases with this module; letta-mobile-o4ygk.4).
    android {
        namespace = "io.ak1.drawbox"
    }

    jvm()

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
    }

    sourceSets {
        commonMain {
            dependencies {
                // The Compose the rest of the repo builds against (upstream io.ak1:drawbox:2.1.0
                // declared 1.11.1; the shared UI and the desktop shell are on 1.13).
                implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                implementation("org.jetbrains.compose.foundation:foundation:1.13.0")
                implementation("org.jetbrains.compose.ui:ui:1.13.0")
                implementation("org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0-rc01")
                implementation(libs.kotlinx.serialization.json)
                // DrawBoxController is a ViewModel; exposed so hosts resolve the hierarchy.
                api(libs.androidx.lifecycle.viewmodel)
            }
        }

        jvmMain {
            dependencies {
                implementation(libs.nucleus.window.runtime)
            }
        }

        jvmTest {
            dependencies {
                implementation(libs.compose.desktop.ui.test)
                implementation(compose.desktop.currentOs)
            }
        }

        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
