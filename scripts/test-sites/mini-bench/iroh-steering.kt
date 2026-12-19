import ca.oculair.baken.data.transport.appserver.*
import ca.oculair.baken.data.transport.iroh.IrohAppServerTransport
import ca.oculair.baken.data.transport.iroh.IrohAppServerTransportAdapter
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.RelayMode
import kotlinx.coroutines.*

fun main(args: Array<String>) = runBlocking {
    val endpoint = Endpoint.bind(EndpointOptions(relayMode = RelayMode.disabled()))
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    try {
        val transport = IrohAppServerTransportAdapter(endpoint).createTransport(
            AppServerEndpoint(scheme = "iroh", address = args.single()), scope,
        ) as IrohAppServerTransport
        transport.awaitConnectionReady()
        val reader = launch(start = CoroutineStart.UNDISPATCHED) {
            transport.controlFrames.collect { println("FRAME ${it.raw}") }
        }
        println("READY")
        while (true) {
            val line = withContext(Dispatchers.IO) { readlnOrNull() } ?: break
            val command = AppServerProtocol.json.decodeFromString(AppServerCommand.serializer(), line)
            require(command is AppServerCommand.Input)
            transport.sendControl(command)
        }
        reader.cancel()
        transport.close()
    } finally {
        scope.cancel()
        endpoint.close()
    }
    Unit
}
