package com.letta.mobile.data.voice.host.v2

import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

/**
 * The identity of one paired device as the host knows it: the Iroh endpoint id the serving connection
 * authenticated, never a request parameter.
 */
@JvmInline
@Serializable
value class PairedPeerId(
    /** The authenticated endpoint id. */
    val value: String,
) {
    override fun toString(): String = "peer:${value.take(PREFIX)}"

    private companion object {
        const val PREFIX = 6
    }
}
