package com.letta.mobile.data.teleport

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File

/** A fixture file of the teleport-v1 contract (docs/reference/contracts/teleport-v1/fixtures). */
internal enum class TeleportFixture(val fileName: String) {
    PROBE("teleport_probe"),
    REQUEST("teleport_request"),
    FAILED("teleport_failed"),
    CONTINUE("teleport_continue"),
    PROBE_RESPONSE("teleport_probe_response"),
    READY("teleport_ready"),
    FAILED_ACK("teleport_failed_ack"),
    BUNDLE("bundle-manifest"),
    HANDOFF("teleport-handoff"),
    ;

    companion object {
        /** One file per upstream discriminant; each file is named after its discriminant. */
        val UPSTREAM: List<TeleportFixture> = listOf(PROBE, REQUEST, FAILED, CONTINUE, PROBE_RESPONSE, READY, FAILED_ACK)
    }
}

/** The fixture cases tests name directly. */
internal enum class TeleportCase(val fixture: TeleportFixture, val caseName: String) {
    PROBE_MINIMAL(TeleportFixture.PROBE, "minimal"),
    PROBE_UNSUPPORTED(TeleportFixture.PROBE_RESPONSE, "baken-unsupported"),
    REQUEST_TO_NODE(TeleportFixture.REQUEST, "to-node"),
    READY_BUSY(TeleportFixture.READY, "baken-busy-sibling"),
    READY_REFUSED(TeleportFixture.READY, "baken-refused-unsupported"),
    READY_ACTIVE_TURN(TeleportFixture.READY, "active-turn-with-continuation"),
    FAILED_WITH_REQUEST_ID(TeleportFixture.FAILED, "with-request-id"),
    CONTINUE_WITH_CONTINUATION(TeleportFixture.CONTINUE, "with-continuation"),
    BUNDLE_SUBAGENT_TREE(TeleportFixture.BUNDLE, "conversation-with-subagent-tree"),
    HANDOFF_COMMITTED(TeleportFixture.HANDOFF, "committed"),
    HANDOFF_ABORTED(TeleportFixture.HANDOFF, "aborted"),
}

/** The teleport-v1 contract directory, found from the test's working directory upwards. */
internal object TeleportContract {
    private const val PATH = "docs/reference/contracts/teleport-v1"

    val dir: File = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .first { File(it, PATH).isDirectory }
        .resolve(PATH)

    val spec: String by lazy { dir.resolve("teleport-v1.md").readText() }

    fun document(fixture: TeleportFixture): JsonObject =
        Json.parseToJsonElement(dir.resolve("fixtures/${fixture.fileName}.json").readText()).jsonObject

    fun cases(fixture: TeleportFixture): List<JsonObject> = document(fixture).getValue("cases").jsonArray.map { it.jsonObject }

    fun case(ref: TeleportCase): JsonObject = cases(ref.fixture).single { it.text("name") == ref.caseName }

    fun frame(ref: TeleportCase): JsonObject = case(ref).getValue("frame").jsonObject

    /** The frame a case's `answers` field names as `<fixture file>/<case>`. */
    fun answered(case: JsonObject): JsonObject {
        val (file, name) = requireNotNull(case.text("answers")).split("/")
        val fixture = TeleportFixture.entries.single { it.fileName == file }
        return cases(fixture).single { it.text("name") == name }.getValue("frame").jsonObject
    }
}

/** A string or literal field of a fixture object, as text; null when absent or JSON null. */
internal fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
