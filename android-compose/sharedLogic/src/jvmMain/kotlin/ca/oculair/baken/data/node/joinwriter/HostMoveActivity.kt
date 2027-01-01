package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.observation.MoveActivity
import java.io.File
import java.net.URI
import java.net.http.HttpClient

internal object HostMoveActivity {
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    fun open(backend: File, url: String, token: String, agent: AgentId, alive: () -> Boolean): MoveActivity {
        val activity = JoinedActivity(backend.toPath(), client, URI(url).resolve("/ws"), token, alive)
        activity.start(forMove = agent.value)
        return object : MoveActivity {
            override fun busy() = activity.busy(agent.value)
            override fun close() = activity.close()
        }
    }
}
