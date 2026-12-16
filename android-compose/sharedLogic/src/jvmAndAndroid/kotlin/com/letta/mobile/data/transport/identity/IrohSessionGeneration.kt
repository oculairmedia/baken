package com.letta.mobile.data.transport.identity

/** A dial generation, valid only for the lifetime of its channel transport. */
@JvmInline
internal value class IrohSessionGeneration(val value: Long) {
    override fun toString(): String = value.toString()
}
