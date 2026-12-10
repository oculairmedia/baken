package com.letta.mobile.data.voice.host.client

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update

/**
 * Which voice session is running and whether it holds the host's voice device, as one value swapped whole.
 *
 * A [stamp] names the session (its generation) and, in its low bit, whether the host has accepted it as the device's holder. The
 * host's word that the device was lost carries the stamp read before the host was asked; [confirms] passes it only while the same
 * session still holds the device, so a push about an earlier holder, or one read before this session's takeover was accepted, never
 * ends a newer session. A session on a speech server of its own has no ownership and so never holds.
 */
internal class DeviceSession {
    private class Standing(val ownership: DeviceOwnership?, val generation: Long)

    private val standing = atomic(Standing(null, 0L))

    /** A new session starts with [ownership] (null: it takes no part in the host's device selection). */
    fun begin(ownership: DeviceOwnership?) {
        standing.update { Standing(ownership, it.generation + 1) }
    }

    /** The running session is asked again (a retry): the same standing, a new generation. */
    fun renew() {
        standing.update { Standing(it.ownership, it.generation + 1) }
    }

    /**
     * A witness for a refusal of the device that has just been seen, asked when the session is about to end for it: true only while
     * the refusal can still be about the session as it is. It is stale if a takeover is armed now (a host never refuses a takeover,
     * so a refusal seen then belongs to a turn the retry replaced) and once the session starts again, is retried or ends.
     */
    fun unchanged(): () -> Boolean {
        val now = standing.value
        val replaced = now.ownership?.armed == true
        return { !replaced && standing.value.generation == now.generation }
    }

    /** No session runs. */
    fun end() {
        standing.update { Standing(null, it.generation) }
    }

    /** Names the session and whether it holds the device: even when it does not, odd when it does. */
    fun stamp(): Long = standing.value.let { it.generation * 2 + if (it.ownership?.holds == true) 1 else 0 }

    /** Whether a displacement confirmed under [stamp] is about the session running now, and that session holds the device. */
    fun confirms(stamp: Long): Boolean = stamp % 2 == 1L && stamp == stamp()
}
