package ca.oculair.baken.cli.commands.runtime

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LegacyCutoverGuardTest {
    @TempDir
    lateinit var root: File

    @Test
    fun legacyWrapperRefusesReservedBackendBeforeStartup() {
        val fixture = generateSequence(File(".").canonicalFile, File::getParentFile)
            .map { it.resolve("docs/reference/contracts/node/runtime-host-v3.json") }.first(File::isFile)
        val cases = Json.parseToJsonElement(fixture.readText()).jsonObject.getValue("legacy_guard").jsonArray
        val actual = cases.mapIndexed { index, row ->
            val entry = row.jsonObject
            val parent = root.resolve("launch-$index").apply { check(mkdir()) }
            if (entry.flag("reserved")) check(parent.resolve("writer-v2").createNewFile())
            val arguments = if (entry.flag("core")) listOf("--core-node") else emptyList()
            val command = object : CliktCommand(name = "wrapper-options") {
                val core by WrapperCoreOptions(defaultEnabled = false)
                override fun run() = Unit
            }
            command.parse(arguments)
            val allowed = runCatching {
                command.core.validateLegacyLaunch(entry.flag("owned"), parent.resolve("backend"))
            }.isSuccess
            entry.getValue("name").jsonPrimitive.content to allowed
        }
        val expected = cases.map { row ->
            val entry = row.jsonObject
            entry.getValue("name").jsonPrimitive.content to entry.flag("allowed")
        }
        assertEquals(expected, actual)
    }

    private fun JsonObject.flag(name: String) = getValue(name).jsonPrimitive.boolean
}
