package ca.oculair.baken.data.transport.appserver.connection

/** No connection accepted the request; nothing was sent. */
internal class AppServerNotConnectedException(message: String) : IllegalStateException(message)
