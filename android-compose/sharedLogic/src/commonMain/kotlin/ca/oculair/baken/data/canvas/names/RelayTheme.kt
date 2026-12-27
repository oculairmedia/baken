package ca.oculair.baken.data.canvas.names

/** Metadata accompanies the original write through store decorators and the open/closed delivery gate. */
internal class RelayTheme(val enabled: Boolean) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<RelayTheme>
}
