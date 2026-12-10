package com.letta.mobile.data.node.core

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** `docs/reference/contracts/node/runtime-host-v1.json`, which core-node's fixture test reads too. */
internal object RuntimeHostFixture {
    private val fixture: JsonObject by lazy {
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "scripts/ci/check-wire-contracts.py").isFile }
        Json.parseToJsonElement(File(root, "docs/reference/contracts/node/runtime-host-v1.json").readText()).jsonObject
    }

    /** The rows of [section]. */
    fun rows(section: String): List<JsonObject> = fixture.getValue(section).jsonArray.map { it.jsonObject }

    /** [field] as text, or null when it is JSON null. */
    fun JsonObject.textOrNull(field: String): String? =
        getValue(field).takeUnless { it is JsonNull }?.jsonPrimitive?.content

    /** [field] as a list of texts. */
    fun JsonObject.texts(field: String): List<String> = getValue(field).jsonArray.map { it.jsonPrimitive.content }

    /** [field] as a non-negative count, or null when it is JSON null. */
    fun JsonObject.countOrNull(field: String): UInt? = textOrNull(field)?.toUInt()

    /** The row's name. */
    val JsonObject.name: String get() = getValue("name").jsonPrimitive.content
}
