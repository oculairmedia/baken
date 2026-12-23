package ca.oculair.baken.data.transport.appserver.turn

import kotlin.jvm.JvmInline
import kotlinx.serialization.Serializable

/** Opaque identity assigned by the App Server, independent of its run IDs. */
@JvmInline
@Serializable
value class AppServerTurnId(val value: String)
