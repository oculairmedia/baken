package ca.oculair.baken.data.voice.plugin

import java.io.File
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Match compiled registrations to staged libraries and native-image JNI signatures in both directions. */
class SpeechPackagingTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { it.resolve("scripts/speech").isDirectory }
    private val metadata = "android-compose/desktop/src/main/graalvm/reachability-metadata.json"

    @Test fun speechCacheIncludesRunnerImage() {
        val action = root.resolve(".github/actions/baken-core/action.yml").readLines()
        val key = action.single { it.trim().startsWith("key: speech-") }
        assertTrue("steps.target.outputs.cache-key" in key)
        assertTrue(action.any { "cache-key=ffi-" in it && "ImageOS" in it })
    }

    @Test fun packagedEngines() {
        val folders = root.resolve("scripts").listFiles().orEmpty().filter { it.resolve("speech-engine.sh").isFile }
        val actual = folders.flatMap { folder ->
            val file = folder.resolve("speech.properties")
            check(file.isFile) { "Add $file beside speech-engine.sh" }
            val data = Properties().apply { file.inputStream().use { load(it) } }
            listOf("android", "desktop").map { "${data.getProperty("id")} $it=${data.getProperty(it)}" }
        }
        val expected = builtInEngines.flatMap { engine ->
            val common = engine.native.libraries
            val android = common - engine.packaging.suppliedByAndroid
            val desktop = engine.packaging.desktopOnly + common
            listOf("${engine.manifest.id} android=${android.joinToString(" ")}",
                "${engine.manifest.id} desktop=${desktop.joinToString(" ")}")
        }
        compare("scripts/<engine>/speech.properties", expected, actual)
    }

    @Test fun jniMatchesDefinitions() {
        val registered = Json.parseToJsonElement(root.resolve(metadata).readText()).jsonObject.getValue("reflection").jsonArray
        val actual = registered.flatMap { signatures(it.jsonObject) }
        val expected = builtInEngines.flatMap { it.packaging.bindings }.flatMap { type ->
            type.declaredMethods.filter { java.lang.reflect.Modifier.isNative(it.modifiers) || type.isInterface }.map { method ->
                "${type.name}.${method.name}(${method.parameterTypes.joinToString { it.typeName }})"
            }
        }
        compare(metadata, expected, actual)
    }

    private fun signatures(entry: JsonObject): List<String> {
        val type = entry["type"].toString().trim('"')
        if (!type.startsWith("ca.oculair.baken.data.voice.plugin.") || entry["jniAccessible"].toString() != "true") return emptyList()
        return entry.getValue("methods").jsonArray.map {
            val method = it.jsonObject
            val args = method.getValue("parameterTypes").jsonArray.joinToString { arg -> arg.toString().trim('"') }
            "$type.${method.getValue("name").toString().trim('"')}($args)"
        }
    }

    @Test fun missingBindingNamesTheFix() {
        val failure = assertFailsWith<IllegalStateException> { compare(metadata, listOf("Missing.open()"), emptyList()) }
        assertTrue(failure.message.orEmpty().contains("Add [Missing.open()] to $metadata"))
    }

    private fun compare(path: String, expected: List<String>, actual: List<String>) {
        check(expected.sorted() == actual.sorted()) {
            "Add ${expected - actual.toSet()} to $path; remove stale entries ${actual - expected.toSet()} and duplicates"
        }
    }
}
