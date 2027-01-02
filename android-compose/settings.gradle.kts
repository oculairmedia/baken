pluginManagement {
    includeBuild("build-logic")
    repositories {
        // The Nucleus Gradle plugin (marker and implementation, both group dev.nucleusframework) is
        // published to the Plugin Portal only. Routed there exclusively, so a 429 from Maven Central
        // cannot end resolution before the portal is asked. Its runtime libraries come from Central
        // through dependencyResolutionManagement below.
        exclusiveContent {
            forRepository { gradlePluginPortal() }
            filter { includeGroup("dev.nucleusframework") }
        }
        google()
        // Google's read-only mirror of Maven Central comes FIRST, Central second. Gradle only
        // falls through to the next repository on a 404; a 429 or 5xx is a hard failure that
        // ends resolution, so a mirror placed after Central never rescued a rate-limited
        // build (Central kept answering 429 in CI; letta-mobile-gh3gm). Central stays as the
        // fallback for anything not mirrored yet. gradlePluginPortal() is no alternative: it
        // 303-redirects every Central coordinate back to repo.maven.apache.org.
        maven("https://maven-central.storage-download.googleapis.com/maven2") { name = "MavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        maven {
            // Patched automerge-java (0.0.9-letta1): network sends dispatched in order per connection.
            // Regenerate the jar with: android-compose/third_party/automerge/build-patched.sh
            url = uri("third_party/maven")
            content { includeVersion("org.automerge", "automerge", "0.0.9-letta1") }
        }
        // google() only serves Google/AndroidX/AGP coordinates. Filtering it keeps
        // third-party artifacts (leakcanary, ...) from being probed there, so a
        // negative-cache entry from Google's mirror cannot shadow Maven Central.
        google {
            content {
                includeGroupByRegex("com[.]android.*")
                includeGroupByRegex("com[.]google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Google's read-only mirror of Maven Central comes FIRST, Central second. Gradle only
        // falls through to the next repository on a 404; a 429 or 5xx is a hard failure that
        // ends resolution, so a mirror placed after Central never rescued a rate-limited
        // build (Central kept answering 429 in CI; letta-mobile-gh3gm). Central stays as the
        // fallback for anything not mirrored yet. gradlePluginPortal() is no alternative: it
        // 303-redirects every Central coordinate back to repo.maven.apache.org.
        maven("https://maven-central.storage-download.googleapis.com/maven2") { name = "MavenCentralMirror" }
        mavenCentral()
        // Kotzilla SDK artifacts (e.g. kotzilla-sdk-compose-jvm) are published
        // to the Gradle Plugin Portal, not Maven Central. The plugin itself
        // resolves via pluginManagement above; runtime SDK deps need this
        // fallback to find their per-platform variants.
        gradlePluginPortal()
        // Jewel 0.43 and the IntelliJ icon libraries it uses ship from the IntelliJ artifact
        // repository only (Maven Central stops at Jewel 0.42). Scoped to those groups so nothing
        // else is probed there.
        maven("https://www.jetbrains.com/intellij-repository/snapshots") {
            name = "IntelliJ snapshots (Jewel)"
            content {
                includeGroup("org.jetbrains.jewel")
                includeGroup("com.jetbrains.intellij.platform")
            }
        }
        // The speaker-verification model the voice tests run (3D-Speaker CAM++, Apache-2.0), from the
        // sherpa-onnx release that publishes its ONNX export. The tests check it against the app's pin.
        ivy("https://github.com/k2-fsa/sherpa-onnx/releases/download") {
            name = "sherpa-onnx speaker models"
            content {
                includeModule("com.k2fsa.sherpa-onnx", "3dspeaker_speech_campplus_sv_en_voxceleb_16k")
            }
            patternLayout {
                artifact("speaker-recongition-models/[module].[ext]")
            }
            metadataSources {
                artifact()
            }
        }
        ivy("https://nodejs.org/dist/") {
            name = "Node.js distributions"
            content {
                includeModule("org.nodejs", "node")
            }
            patternLayout {
                artifact("v[revision]/[artifact](-v[revision]-[classifier]).[ext]")
            }
            metadataSources {
                artifact()
            }
        }
        ivy("https://github.com/yarnpkg/yarn/releases/download") {
            name = "Yarn distributions"
            content {
                includeModule("com.yarnpkg", "yarn")
            }
            patternLayout {
                artifact("v[revision]/[artifact](-v[revision]).[ext]")
            }
            metadataSources {
                artifact()
            }
        }
        ivy("https://github.com/WebAssembly/binaryen/releases/download") {
            name = "Binaryen distributions"
            content {
                includeModule("com.github.webassembly", "binaryen")
            }
            patternLayout {
                artifact("version_[revision]/binaryen-version_[revision]-[classifier].[ext]")
            }
            metadataSources {
                artifact()
            }
        }
    }
}

rootProject.name = "LettaMobile"
include(":app")
// Debug-only scripted microphone for on-device live voice-call checks.
include(":voice-test-harness")
include(":core:ffi")
include(":core:ids")
include(":core:runtime")
include(":core:android-data")
include(":core:data")
include(":core:testutil")
include(":avatar:core")
include(":avatar:renderer-rive")
include(":sharedLogic")
// The Kotlin SPI jvm canvas plugins compile against, and its conformance kit (letta-mobile-s416w.26).
include(":plugin-api")
include(":plugin-api-testkit")
include(":sharedUI")
// Phone fixtures for the shared chat page: sharedUI's snapshot tests and desktop's phone playground.
include(":sharedUI-devfixtures")
// DrawBox, vendored from upstream v2.1.0 so the canvas can be fixed at the source (drawbox/VENDORED.md).
include(":drawbox")
// Live plugin pages on the canvas (letta-mobile-s416w.13): the platform hosts (Android WebView; desktop Nucleus WebView).
include(":plugin-view")
include(":designsystem")
include(":feature-chat")
include(":desktop")
include(":web")
include(":cli")
include(":appserver-cli")
include(":appserver-testkit")
include(":iroh-wrapper-cli")
include(":macrobenchmark")
include(":baselineprofile")
include(":architecture-tests")
include(":quality:detekt-rules")
