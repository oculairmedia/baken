package com.letta.mobile.data.transport.iroh.readiness

import com.letta.mobile.data.transport.iroh.IrohDiagnostics
import computer.iroh.AddrChangeCallback
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import java.io.File
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/**
 * Proves the Iroh stack is up in this process, for smoke launches of a packaged build (the GraalVM
 * native image above all, where the UniFFI/JNA binding only works if its reachability metadata is
 * complete): binds a relay-free endpoint, waits for its address watcher to call back (a native-to-
 * Kotlin callback), and writes `ready <endpoint id>` to the file [PROPERTY] names. On failure it
 * writes `failed <reason>` instead, so the smoke run reports why rather than timing out.
 */
object IrohReadinessProbe {
    const val PROPERTY: String = "letta.desktop.readyFile"

    /** The marker file the launch asked for, or null when this is not a smoke launch. */
    fun requestedMarker(value: String? = System.getProperty(PROPERTY)): File? = value?.takeIf(String::isNotBlank)?.let(::File)

    suspend fun report(marker: File, timeout: Duration) {
        val outcome = runCatching { withTimeout(timeout) { boundEndpointId() } }
        marker.parentFile?.mkdirs()
        marker.writeText(outcome.fold({ "ready $it\n" }, { "failed ${it::class.simpleName}: ${it.message}\n" }))
    }

    private suspend fun boundEndpointId(): String {
        val endpoint = Endpoint.bind(EndpointOptions(relayMode = RelayMode.disabled()))
        try {
            val first = CompletableDeferred<EndpointAddr>()
            // The handle stays open until the first value arrives: closing it stops the watcher.
            val addr = endpoint.watchAddr(object : AddrChangeCallback {
                override suspend fun onChange(addr: EndpointAddr) {
                    first.complete(addr)
                }
            }).use { first.await() }
            return IrohDiagnostics.endpointIdHex(addr.id())
        } finally {
            runCatching { endpoint.shutdown() }
            runCatching { endpoint.close() }
        }
    }
}
