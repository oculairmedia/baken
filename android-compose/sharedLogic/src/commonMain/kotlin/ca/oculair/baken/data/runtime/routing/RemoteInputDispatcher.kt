package ca.oculair.baken.data.runtime.routing

/** Optional managed route, consulted before any local work is reserved. */
internal interface RemoteInputDispatcher<Input, Ack, Agent> {
    /** Whether local admission must defer to the remote route. */
    suspend fun handles(input: Input): Boolean

    /** Routes an admitted remote input or returns its refusal. */
    suspend fun send(input: Input): Ack?

    /** Whether the agent is held elsewhere and local stop must not run. */
    suspend fun refusesStop(agent: Agent): Boolean
}
