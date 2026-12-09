package com.letta.mobile.ui.chat.surface.composer

import kotlin.time.TimeSource

/**
 * How long after an accepted Stop a further press is ignored. Matches the reference desktop client;
 * a double-tap lands well inside it, a deliberate second press (the local force-clear) after it.
 */
internal const val INTERRUPT_COOLDOWN_MS: Long = 1_000L

/**
 * Admits a Stop press unless one was admitted less than [cooldownMs] ago, so a double-tap cannot
 * abort twice or turn into the force-clear meant for a deliberate second press. Each admitted press
 * starts a new window.
 */
internal class InterruptCooldown(
    private val cooldownMs: Long = INTERRUPT_COOLDOWN_MS,
    private val nowMs: () -> Long = ::cooldownClockMs,
) {
    private var admittedAtMs: Long? = null

    /** True (and the window restarts) when this press may interrupt; false inside the window. */
    fun admit(): Boolean {
        val now = nowMs()
        val last = admittedAtMs
        if (last != null && now - last < cooldownMs) return false
        admittedAtMs = now
        return true
    }
}

private val CooldownClockOrigin = TimeSource.Monotonic.markNow()

private fun cooldownClockMs(): Long = CooldownClockOrigin.elapsedNow().inWholeMilliseconds
