package ca.oculair.baken.data.transport.appserver.turn

import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

/** Opaque identity assigned by the App Server, independent of its run IDs; [value] is sent back unchanged. */
@JvmInline
@Serializable
value class AppServerTurnId(
    /** The id exactly as the App Server sent it. */
    val value: String,
)
