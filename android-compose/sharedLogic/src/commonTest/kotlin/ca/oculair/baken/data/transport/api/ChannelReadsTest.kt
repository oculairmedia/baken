package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame.AdminRpcResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class ChannelReadsTest {
    @Test
    fun sharesOnlyOutstandingIdenticalReads() = runTest {
        val reads = ChannelReads()
        val release = CompletableDeferred<Unit>()
        var sent = 0
        fun request(method: String, offset: Int = 0) = async(start = CoroutineStart.UNDISPATCHED) {
            reads.request(method, JsonObject(mapOf("offset" to JsonPrimitive(offset)))) {
                val id = (++sent).toString()
                release.await()
                AdminRpcResponse(requestId = id, success = true)
            }
        }
        val first = request("agent.list")
        val second = request("agent.list")
        assertEquals(1, sent)
        request("agent.list", 20)
        request("model.update")
        request("model.update")
        assertEquals(4, sent)
        release.complete(Unit)
        assertEquals(first.await(), second.await())
        request("agent.list").await()
        assertEquals(5, sent)
    }
}
