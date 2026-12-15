package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.milliseconds

/**
 * The agent that owns the record a request's params name (a memory block, a scheduled task), from the host's own
 * records, or null when the host cannot say.
 */
internal typealias RecordOwnerLookup = suspend (JsonObject?) -> String?

/**
 * Registers a handler for a method that addresses one agent's record by the record's own id, with [ownerOf]: the
 * agent the host's records name as that record's owner, or null when it cannot say. An agent-scoped peer reaches
 * the handler only when its scope holds that agent; an unknown owner, a lookup that fails and one that takes too
 * long all deny it, with the same answer as a record of another agent. Unscoped peers never pay for the lookup.
 */
internal fun AdminRpcRouter.registerOwned(
    method: String,
    ownerOf: RecordOwnerLookup,
    handler: suspend (JsonObject?) -> JsonElement,
) {
    registerOwnedScoped(method, ownerOf) { params, _ -> handler(params) }
}

/** A record handler that also needs the connection context after its own suspending checks. */
internal fun AdminRpcRouter.registerOwnedScoped(
    method: String,
    ownerOf: RecordOwnerLookup,
    handler: suspend (JsonObject?, AdminRpcRequestContext) -> JsonElement,
) {
    recordOwners[method] = ownerOf
    registerScoped(method, handler)
}

/**
 * Whether the record [invocation] names is owned by an agent in its peer's scope, by [ownerOf] (the owner lookup its
 * method registered with [registerOwned]). Unscoped peers and methods registered without one pass with
 * no lookup; an owner the lookup cannot name, a lookup that throws and one slower than [OWNER_LOOKUP_TIMEOUT_MS] deny.
 */
internal suspend fun recordOwnedInScope(ownerOf: RecordOwnerLookup?, invocation: AdminRpcInvocation): Boolean {
    val scope = invocation.context.authorizedAgentIds ?: return true
    if (ownerOf == null) return true
    val owner = boundedRecordOwner(ownerOf, invocation.params)
    if (owner == null) Telemetry.event("AdminRpc", "authz.record_owner_unresolved", "method" attr invocation.method)
    return owner != null && owner.value in scope
}

/** Authorizing a record and checking its placement share the same lookup budget and cancellation semantics. */
internal suspend fun boundedRecordOwner(ownerOf: RecordOwnerLookup, params: JsonObject?): AgentId? =
    try {
        withTimeoutOrNull(OWNER_LOOKUP_TIMEOUT_MS.milliseconds) { ownerOf(params)?.let(::AgentId) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

/** Re-read the same connection before separately checking its old and current grants. */
internal fun AdminRpcRequestContext.requireSamePairedPeer(): AdminRpcRequestContext {
    val refresh = refreshFromConnection ?: return this
    val live = refresh() ?: adminError(AgentScopeGuard.DENIED)
    if (live.authenticatedEndpointId != authenticatedEndpointId || live.pairedDevice != pairedDevice) {
        adminError(AgentScopeGuard.DENIED)
    }
    return live
}
