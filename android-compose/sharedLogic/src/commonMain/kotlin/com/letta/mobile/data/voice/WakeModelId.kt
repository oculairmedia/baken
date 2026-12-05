package com.letta.mobile.data.voice

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/** The stable id of a fixed-set wake model, independent of its display text. */
@Serializable
@JvmInline
value class WakeModelId(
    /** The id. */
    val value: String,
)
