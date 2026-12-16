package com.letta.mobile.data.voice.alba.handsfree

import com.letta.mobile.data.voice.alba.lease.LeaseCadence
import kotlin.random.Random

/** The optional pieces of the hands-free driver; the defaults are inert or the prototype's. */
data class HandsFreeOptions(
    /** The tuning. Change it live with `HandsFreeDriver.updateSettings`. */
    val settings: AlbaHandsFreeSettings = AlbaHandsFreeSettings.Defaults,
    /** Runs timers, alarms and reminders natively. */
    val quickActions: AlbaQuickActions = AlbaQuickActions.None,
    /** The persona sent with each call. */
    val persona: AlbaPersona = AlbaPersona.Default,
    /** The tones; played only when the chime setting is on. */
    val chime: AlbaChime = AlbaChime.None,
    /** Who answers the server's delegated turns; null keeps the server's own worker. */
    val delegation: AlbaDelegation? = null,
    /** The lease renew cadence (1 s in a turn, 5 s armed). */
    val leaseCadence: LeaseCadence = LeaseCadence(),
    /** Source of the triage request ids' uniqueness. */
    val random: Random = Random,
)
