package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.transport.identity.TransportPeerId
import computer.iroh.Endpoint

/** Capture identity before publishing the endpoint. A retained route may outlive the native handle. */
internal class BoundEndpoint(val endpoint: Endpoint) {
    val signer = TransportPeerId(IrohDiagnostics.endpointIdHex(endpoint.id()))
}
