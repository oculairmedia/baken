package com.letta.mobile.nativebinding

import com.letta.mobile.testkit.FixtureRunner
import java.io.File
import kotlin.test.assertEquals
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WrapperCoreLibraryTest {
    @TempDir
    lateinit var projectDir: File

    @Test
    fun blankPropertyMasksEnvironmentAndNativeSelectionInvalidatesSkippedResults() {
        projectDir.resolve("settings.gradle").writeText("rootProject.name = 'wrapper-selection'")
        val script = File("../iroh-wrapper-cli/core-library.gradle.kts")
        script.copyTo(projectDir.resolve(script.name))
        // Capture the real Test worker's JVM property with its declared input as the cache key.
        // No test engine, Rust library or live endpoint is needed in this fixture.
        projectDir.resolve("build.gradle").writeText(
            """
            plugins { id 'application' }
            apply from: 'core-library.gradle.kts'
            def worker = tasks.getByName('test')
            def library = worker.systemProperties['bakenCoreLibrary']
            def declared = worker.inputs.properties['coreNetworkTest']
            def result = file('selected.txt')
            tasks.register('captureSelection') {
                inputs.property('coreNetworkTest', declared)
                outputs.file(result)
                doLast { result.text = library }
            }
            """.trimIndent(),
        )
        val fallback = projectDir.resolve("environment.so").apply { writeText("fallback") }
        val explicit = projectDir.resolve("override.so").apply { writeText("override") }
        assertSelection(null, null, "")
        assertSelection("", fallback, "", TaskOutcome.UP_TO_DATE)
        assertSelection(null, fallback, fallback.absolutePath)
        assertSelection(explicit.name, fallback, explicit.absolutePath)
        assertSelection("", fallback, "")
    }

    private fun assertSelection(
        property: String?,
        environment: File?,
        expected: String,
        outcome: TaskOutcome = TaskOutcome.SUCCESS,
    ) {
        val arguments = listOfNotNull("captureSelection", property?.let { "-PbakenCoreLibrary=$it" })
        val variables = System.getenv().toMutableMap()
        if (environment == null) variables.remove("BAKEN_CORE_LIBRARY") else variables["BAKEN_CORE_LIBRARY"] = environment.path
        val result = FixtureRunner.create(projectDir, arguments).withEnvironment(variables).build()
        assertEquals(outcome, result.task(":captureSelection")?.outcome)
        assertEquals(expected, projectDir.resolve("selected.txt").readText())
    }
}
