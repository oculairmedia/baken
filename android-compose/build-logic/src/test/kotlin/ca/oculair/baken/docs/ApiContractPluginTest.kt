package ca.oculair.baken.docs

import ca.oculair.baken.testkit.FixtureRunner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiContractPluginTest {
    @TempDir
    lateinit var projectDir: File

    @Test
    fun `API check rejects signature drift until dump is explicitly reviewed`() {
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"api-contract-fixture\"")
        projectDir.resolve("build.gradle.kts").writeText("""
            plugins {
                id("org.jetbrains.kotlin.jvm")
                id("ca.oculair.baken.api-documentation")
            }
            repositories { mavenCentral() }
        """.trimIndent())
        val source = projectDir.resolve("src/main/kotlin/example/Contract.kt")
        source.parentFile.mkdirs()
        source.writeText("package example; class Contract { fun value(): Int = 1 }")
        runner("apiDump").build()
        runner("apiCheck").build()
        source.writeText("package example; class Contract { fun value(): String = \"one\" }")
        val failure = runner("apiCheck").buildAndFail()
        assertTrue(failure.output.contains("ABI", ignoreCase = true))
        runner("apiDump").build()
        runner("apiCheck").build()
    }

    @Test
    fun `Android-only signature drift is checked with AGP KMP target`() {
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"android-api-contract-fixture\"")
        projectDir.resolve("build.gradle.kts").writeText("""
            plugins {
                id("org.jetbrains.kotlin.multiplatform")
                id("com.android.kotlin.multiplatform.library")
                id("ca.oculair.baken.api-documentation")
            }
            repositories { google(); mavenCentral() }
            kotlin {
                jvm()
                android {
                    namespace = "example.contract"
                    compileSdk = 37
                    minSdk = 26
                }
            }
        """.trimIndent())
        val common = projectDir.resolve("src/commonMain/kotlin/example/Common.kt")
        common.parentFile.mkdirs()
        common.writeText("package example; class Common")
        val android = projectDir.resolve("src/androidMain/kotlin/example/AndroidOnly.kt")
        android.parentFile.mkdirs()
        android.writeText("package example; class AndroidOnly { fun value(): Int = 1 }")
        runner("apiDump").build()
        runner("apiCheck").build()
        // Kotlin's built-in validator owns the AGP KMP Android target: its reference dump sits
        // beside the JVM one, and only the Android dump may carry the Android-only declaration.
        val snapshot = projectDir.resolve("api/android/android-api-contract-fixture.api")
        assertTrue(snapshot.readText().contains("AndroidOnly"))
        assertTrue(!projectDir.resolve("api/jvm/android-api-contract-fixture.api").readText().contains("AndroidOnly"))
        assertTrue(!projectDir.resolve("api-android").exists())
        android.writeText("package example; class AndroidOnly { fun value(): String = \"one\" }")
        val failure = runner("apiCheck").buildAndFail()
        assertTrue(failure.output.contains("ABI", ignoreCase = true))
        assertTrue(failure.output.contains("AndroidOnly"), failure.output)
        runner("apiDump").build()
        runner("apiCheck").build()
    }

    @Test
    fun `host native contract uses the shared reference and rejects native drift`() {
        projectDir.resolve("settings.gradle.kts").writeText("rootProject.name = \"native-api-contract-fixture\"")
        projectDir.resolve("build.gradle.kts").writeText("""
            plugins {
                id("org.jetbrains.kotlin.multiplatform")
                id("ca.oculair.baken.api-documentation")
            }
            repositories { mavenCentral() }
            kotlin {
                when {
                    System.getProperty("os.name").startsWith("Windows") -> mingwX64("hostNative")
                    System.getProperty("os.name") == "Mac OS X" && System.getProperty("os.arch") == "aarch64" -> macosArm64("hostNative")
                    else -> linuxX64("hostNative")
                }
            }
        """.trimIndent())
        val source = projectDir.resolve("src/hostNativeMain/kotlin/example/NativeOnly.kt")
        source.parentFile.mkdirs()
        source.writeText("package example; class NativeOnly { fun value(): Int = 1 }")
        runner("apiDump").build()
        val snapshot = projectDir.resolve("api/native-api-contract-fixture.klib.api")
        val dumped = snapshot.readText()
        assertTrue(dumped.contains("// Targets: [linuxX64.hostNative]"), dumped)
        assertTrue(dumped.contains("NativeOnly"), dumped)
        runner("apiCheck").build()
        source.writeText("package example; class NativeOnly { fun value(): String = \"one\" }")
        assertTrue(runner("apiCheck").buildAndFail().output.contains("ABI", ignoreCase = true))
        runner("apiDump").build()
        runner("apiCheck").build()
    }

    @Test
    fun `normalization changes only the host target label in target headers`() {
        val windows = "// Targets: [mingwX64.hostNative, wasmJs]\r\n" +
            "// Targets: [mingwX64.anotherTarget]\r\n" +
            "final fun mingwX64.hostNative()\r\n"
        val expected = windows.replaceFirst("mingwX64.hostNative", "linuxX64.hostNative")
        assertEquals(expected, normalizeHostNativeLabels(windows))
        assertEquals(expected, normalizeHostNativeLabels(expected))
    }

    private fun runner(task: String) = FixtureRunner.create(
        projectDir,
        listOf(task, "--max-workers=1", "-Dorg.gradle.daemon=false", "-Pkotlin.compiler.execution.strategy=in-process"),
    )
}
