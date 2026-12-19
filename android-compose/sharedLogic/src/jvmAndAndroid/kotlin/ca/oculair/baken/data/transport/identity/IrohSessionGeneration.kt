package ca.oculair.baken.data.transport.identity

/** A dial generation, valid only for the lifetime of its channel transport. */
@JvmInline
internal value class IrohSessionGeneration(val value: Long) {
    override fun toString(): String = value.toString()
}
