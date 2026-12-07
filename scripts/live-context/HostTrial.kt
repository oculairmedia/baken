import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.prepareLiveContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

fun main(args: Array<String>) = runBlocking {
    val rows = Json.parseToJsonElement(java.io.File(args[1]).readText()).jsonArray
    val context = checkNotNull(prepareLiveContext("call-fixture", "agent-fixture", "chat-fixture") { rows })
    context.observe("prepared")
    val ws = HttpClient.newHttpClient().newWebSocketBuilder()
        .header("X-Baken-Live-Context", context.binding)
        .buildAsync(URI(args[0]), object : WebSocket.Listener {}).join()
    check(context.fresh())
    ws.sendText(context.frame(), true).join()
    context.observe("sent")
    Thread.sleep(500)
    ws.sendClose(1000, "done").join()
    Unit
}
