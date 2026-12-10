package com.letta.mobile.data.voice.backend

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.backend.manifest.PluginManifest
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventCodec
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/** One step of a fixture: a JSON text frame, or the binary frame (only its length) that follows an audio header. */
internal class FixtureStep(val fromHost: Boolean, val frame: JsonObject?, val binaryBytes: Int?, val expect: JsonObject?) {
    val type: String? get() = (frame?.get("type") as? JsonPrimitive)?.contentOrNull
}

/** A fixture of `docs/reference/contracts/voice-backend-plugin-v1/`. */
internal class BackendFixture(val file: String, val root: JsonObject) {
    val scope: String = text("scope")
    val manifestFrom: String? = (root["manifest_from"] as? JsonPrimitive)?.contentOrNull

    val steps: List<FixtureStep> = (root.getValue("steps") as JsonArray).map { element ->
        val step = element.jsonObject
        val binary = step["binary"] as? JsonObject
        FixtureStep(
            fromHost = text(step, "from") == "host",
            frame = step["frame"] as? JsonObject,
            binaryBytes = (binary?.get("bytes") as? JsonPrimitive)?.intOrNull,
            expect = step["expect"] as? JsonObject,
        )
    }

    /** The text frames, in order, with their sender. */
    val frames: List<FixtureStep> get() = steps.filter { it.frame != null }

    /** The manifest this fixture runs against: its own `hello.ack`, or the one of [manifestFrom]. */
    fun manifest(): PluginManifest {
        val source = manifestFrom?.let { BackendFixtures.load(it) } ?: this
        val ack = source.frames.first { it.type == "hello.ack" }.frame!!
        return BackendFixtures.json.decodeFromJsonElement(PluginManifest.serializer(), ack.getValue("manifest"))
    }

    private fun text(name: String): String = text(root, name)

    private fun text(from: JsonObject, name: String): String = (from.getValue(name) as JsonPrimitive).content
}

/** Locates and loads the contract's fixtures from the repository, the way the live-context test does. */
internal object BackendFixtures {
    val json = LettaJson.wire

    /** The contract directory under `docs/reference/contracts`. */
    val directory: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .map { File(it, "docs/reference/contracts/voice-backend-plugin-v1") }.first { it.isDirectory }

    /** The spec with line breaks folded to single spaces, so a phrase can be matched wherever it wraps. */
    val specText: String get() = File(directory, "voice-backend-plugin-v1.md").readText().replace(Regex("\\s+"), " ")

    val names: List<String> = directory.listFiles().orEmpty().filter { it.extension == "json" }.map { it.name }.sorted()

    fun load(name: String): BackendFixture =
        BackendFixture(name, json.parseToJsonElement(File(directory, name).readText()).jsonObject)

    fun all(): List<BackendFixture> = names.map(::load)

    fun decode(frame: JsonElement): BackendEvent = BackendEventCodec.decode(json, frame)

    fun encode(event: BackendEvent): JsonElement = json.encodeToJsonElement(BackendEvent.serializer(), event)
}
