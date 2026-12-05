package com.letta.mobile.data.canvas.compose

import com.letta.mobile.data.hash.Sha256
import com.letta.mobile.data.model.CanvasArtifactId
import com.letta.mobile.runtime.ToolCallId
import kotlin.random.Random

/**
 * The ids a compose artifact is known by (plan section 2, "Ids"): the artifact's own id, and the
 * board id of every piece made from it. Never minted by the model: an `artifact_id` it sends is an
 * idempotency key, and everything else is derived.
 */
object CanvasComposeIds {
    const val PREFIX = "cmp"
    const val DERIVED_PREFIX = "a-"

    /** Hex digits of the tool call's digest kept in a derived artifact id. */
    const val DERIVED_HEX = 12

    const val LABEL_SUFFIX = "-label"

    /**
     * The artifact id of a request that named none: `a-` and the first [DERIVED_HEX] hex digits of
     * sha256([toolCallId]), so a tool call the runtime retries lands on the same artifact; a random
     * one when the caller has no tool call id.
     */
    fun derived(toolCallId: ToolCallId?): CanvasArtifactId {
        val hex = if (toolCallId == null) {
            Random.nextBytes(DERIVED_HEX / 2).toHex()
        } else {
            Sha256.digest(toolCallId.value.encodeToByteArray()).toHex()
        }
        return CanvasArtifactId(DERIVED_PREFIX + hex.take(DERIVED_HEX))
    }

    /** The board id of the piece [key] of [artifactId]: `cmp-<artifactId>-<key>`. */
    fun piece(artifactId: CanvasArtifactId, key: String): String = "$PREFIX-${artifactId.value}-$key"

    /**
     * Separates a drawn item's board id from one of its parts (`cmp-<artifactId>-<key>.bar0`). Keys
     * and artifact ids cannot hold it, so a part's id never equals another item's.
     */
    const val PART_SEPARATOR = "."

    /** The board id of the element [part] of the drawn item [key] (a STAT, PROGRESS or CHART). */
    fun part(artifactId: CanvasArtifactId, key: String, part: String): String = piece(artifactId, key) + PART_SEPARATOR + part

    /** The board id of a GROUP's label text. */
    fun label(artifactId: CanvasArtifactId, key: String): String = piece(artifactId, key) + LABEL_SUFFIX

    /** The key an item without one gets: its index in `items`, and in its group's `children`. */
    fun defaultKey(index: Int, childIndex: Int? = null): String = if (childIndex == null) "i$index" else "i$index-c$childIndex"

    private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
