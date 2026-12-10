package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.NoHandle
import com.letta.mobile.core.ffi.PlatformEvents
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** ffi-v1 F-20a's fixture, `platform-signals-v1.json`: each platform's cases, step by step. */
internal object PlatformSignalsFixture {
    private val fixture: JsonObject = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .map { File(it, "docs/reference/contracts/ffi/platform-signals-v1.json") }
        .first { it.isFile }
        .readText()
        .let { Json.parseToJsonElement(it).jsonObject }

    /** The cases the fixture lists for [platform] (`desktop` or `android`). */
    fun cases(platform: String): List<JsonObject> =
        fixture.getValue(platform).jsonObject.getValue("cases").jsonArray.map { it.jsonObject }

    /** A case's name. */
    fun JsonObject.name(): String = getValue("name").jsonPrimitive.content

    /** A case's steps. */
    fun JsonObject.steps(): List<JsonObject> = getValue("steps").jsonArray.map { it.jsonObject }

    /** The events a step says the node hears after it, in order. */
    fun JsonObject.hears(): List<String> = getValue("hears").jsonArray.map { it.jsonPrimitive.content }

    /** A reading that may be unknown or absent: null in the fixture. */
    fun JsonElement.orNull(): JsonElement? = takeUnless { it is JsonNull }
}

/** A node's hooks over these signals, attached from [scope]: what the node hears, in order. */
internal fun PlatformSignals.hear(scope: CoroutineScope): RecordingEvents =
    RecordingEvents().also { CorePlatformHooks(FixedIrohSecretKeyStore(ByteArray(NODE_KEY_BYTES)), this, scope).attach(it) }

private const val NODE_KEY_BYTES = 32

/** The node's side of [CorePlatformHooks]: every report, in order, as the fixture spells it. */
internal class RecordingEvents : PlatformEvents(NoHandle) {
    val events = mutableListOf<String>()

    override fun foregroundChanged(foreground: Boolean) {
        events += "foreground $foreground"
    }

    override fun networkChanged() {
        events += "network"
    }
}
