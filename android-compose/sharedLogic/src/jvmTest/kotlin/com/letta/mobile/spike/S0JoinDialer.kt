package com.letta.mobile.spike

import com.letta.mobile.data.transport.iroh.IrohDiagnostics
import com.letta.mobile.data.transport.iroh.IrohFrameCodec
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointBuilder
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.Preset
import computer.iroh.RelayMode
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/*
 * letta-mobile-wisqe S0 spike (NOT a test, never committed): dials a browser's join listener
 * (native/iroh-wasm/src/join.rs) from an iroh-ffi 1.1.0 endpoint bound the way the wrapper binds
 * (applyN0, ephemeral key), writes one framed welcome, waits for the browser's ack, then keeps
 * accepting `/letta/appserver/0` connections for --serve-sec seconds so the page can test a normal
 * App Server dial with the same browser key. No auth, no secrets, never contacts a real host.
 *
 * Usage: java -cp <cp> com.letta.mobile.spike.S0JoinDialerKt <browser node id hex> [relay url] [--serve-sec N]
 */

private val JOIN_ALPN = "meridian/join/1".encodeToByteArray()
private val APP_SERVER_ALPN = "/letta/appserver/0".encodeToByteArray()
private const val CONNECT_TIMEOUT_MS = 30_000L
private const val ACK_TIMEOUT_MS = 15_000L

private val t0 = System.nanoTime()

private fun log(message: String) = println("[%7.0f ms] %s".format((System.nanoTime() - t0) / 1e6, message))

private fun ms(since: Long): Long = (System.nanoTime() - since) / 1_000_000

fun main(args: Array<String>) {
    val positional = args.filterIndexed { i, a -> !a.startsWith("--") && (i == 0 || args[i - 1] != "--serve-sec") }
    val browserHex = positional.getOrNull(0)?.lowercase()
    if (browserHex == null || !Regex("^[0-9a-f]{64}$").matches(browserHex)) {
        System.err.println("usage: <browser node id hex> [relay url] [--serve-sec N]")
        exitProcess(2)
    }
    val relay = positional.getOrNull(1)
    val serveSec = args.indexOf("--serve-sec").takeIf { it >= 0 }?.let { args.getOrNull(it + 1)?.toLongOrNull() } ?: 120L
    val ok = runBlocking { run(browserHex, relay, serveSec) }
    exitProcess(if (ok) 0 else 1)
}

private suspend fun run(browserHex: String, relay: String?, serveSec: Long): Boolean = kotlinx.coroutines.coroutineScope {
    val bindStart = System.nanoTime()
    val endpoint = Endpoint.bind(
        EndpointOptions(
            preset = object : Preset {
                override fun apply(builder: EndpointBuilder) {
                    builder.applyN0()
                }
            },
            alpns = listOf(JOIN_ALPN, APP_SERVER_ALPN),
            relayMode = RelayMode.defaultMode(),
        ),
    )
    endpoint.online()
    log("bound+online in ${ms(bindStart)} ms; dialler node id ${IrohDiagnostics.endpointIdHex(endpoint.id())}")
    log("dialler home relay: ${endpoint.addr().relayUrl()}")
    val acceptor = launch { acceptAppServer(endpoint) }

    val attempts = buildList {
        add("lookup (node id only)" to null)
        if (relay != null) add("relay hint $relay" to relay)
    }
    var joined = false
    for ((label, hint) in attempts) {
        joined = attempt(endpoint, browserHex, label, hint)
        if (joined) break
    }
    if (joined && serveSec > 0) {
        log("serving /letta/appserver/0 for $serveSec s (page may now test an App Server dial with the same key)")
        withTimeoutOrNull(serveSec.seconds) { acceptor.join() }
    }
    acceptor.cancel()
    runCatching { endpoint.shutdown() }
    log(if (joined) "RESULT: OK" else "RESULT: FAILED")
    joined
}

private suspend fun attempt(endpoint: Endpoint, browserHex: String, label: String, relay: String?): Boolean {
    log("dialling $browserHex on meridian/join/1 via $label")
    val start = System.nanoTime()
    return try {
        val id = EndpointId.fromBytes(browserHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        val connection = withTimeout(CONNECT_TIMEOUT_MS.milliseconds) { endpoint.connect(EndpointAddr(id, relay, emptyList()), JOIN_ALPN) }
        log("connected in ${ms(start)} ms (lookup + relay + QUIC handshake; the FFI does not split them); proven remote ${IrohDiagnostics.endpointIdHex(connection.remoteId())}")
        exchange(connection, start)
    } catch (error: Exception) {
        log("FAILED via $label after ${ms(start)} ms: ${error::class.qualifiedName}: $error; cause=${error.cause}")
        false
    }
}

private suspend fun exchange(connection: Connection, start: Long): Boolean {
    val nonce = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    val welcome = """{"v":1,"hello":"s0","nonce":"$nonce"}"""
    val stream = connection.openBi()
    IrohFrameCodec.write(stream.send(), welcome, 4 * 1024)
    log("welcome written at ${ms(start)} ms: $welcome")
    val ack = withTimeoutOrNull(ACK_TIMEOUT_MS.milliseconds) { IrohFrameCodec.readOne(stream.recv(), 4 * 1024) }
    log(if (ack == null) "no ack within $ACK_TIMEOUT_MS ms" else "first ack byte by ${ms(start)} ms: $ack")
    return ack == "ack:$nonce"
}

/** Accepted connections are kept referenced so they stay open while the page uses them. */
private val held = mutableListOf<Connection>()

private suspend fun acceptAppServer(endpoint: Endpoint) {
    while (true) {
        val incoming = endpoint.acceptNext() ?: return
        runCatching {
            val accepting = incoming.accept()
            val alpn = accepting.alpn().decodeToString()
            val connection = accepting.connect()
            held += connection
            log("INCOMING $alpn connection from proven ${IrohDiagnostics.endpointIdHex(connection.remoteId())}")
        }.onFailure { log("incoming failed: ${it::class.simpleName}: ${it.message}") }
    }
}
