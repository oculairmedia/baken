package ca.oculair.baken.data.transport.appserver.observation

internal interface MoveActivity : AutoCloseable {
    fun busy(): Boolean
}
