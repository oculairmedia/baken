package com.letta.mobile.data.push

import com.letta.mobile.data.push.wire.WebPushConfigResponse
import com.letta.mobile.data.push.wire.WebPushSubscriptionRequest
import com.letta.mobile.data.push.wire.WebPushWire
import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import com.letta.mobile.data.repository.modelcontrol.ModelControlException
import com.letta.mobile.data.serialization.LettaJson
import kotlinx.serialization.json.JsonObject

/** Shared client calls for a single paired host's push registration. */
class IrohAdminRpcPushClient(private val rpc: AdminRpcInvoker) {
    suspend fun config(): WebPushConfigResponse {
        val result = rpc.invoke(WebPushWire.CONFIG_GET, EmptyParams)
            ?: throw ModelControlException("Host returned no Web Push configuration")
        return LettaJson.adminRpc.decodeFromJsonElement(WebPushConfigResponse.serializer(), result)
    }

    suspend fun set(request: WebPushSubscriptionRequest) {
        val params = LettaJson.adminRpc.encodeToJsonElement(WebPushSubscriptionRequest.serializer(), request) as JsonObject
        rpc.invoke(WebPushWire.SUBSCRIPTION_SET, params)
    }

    suspend fun delete() {
        rpc.invoke(WebPushWire.SUBSCRIPTION_DELETE, EmptyParams)
    }
}

private val EmptyParams = JsonObject(emptyMap())
