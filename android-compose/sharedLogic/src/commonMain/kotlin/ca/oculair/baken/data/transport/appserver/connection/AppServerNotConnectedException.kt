package ca.oculair.baken.data.transport.appserver.connection

/** No connection accepted the request; nothing was sent. */
class AppServerNotConnectedException(message: String) : IllegalStateException(message)
