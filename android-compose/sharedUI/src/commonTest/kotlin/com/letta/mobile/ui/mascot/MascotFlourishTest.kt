package com.letta.mobile.ui.mascot

import com.letta.mobile.ui.mascot.motion.MascotFlourish

import com.letta.mobile.avatar.core.model.AvatarReaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class MascotFlourishTest {
    @Test
    fun commandsStayQuietAndSuccessSettlesOnce() {
        val motion = MascotFlourish()
        motion.cue(AvatarReaction.TOOL_START)
        motion.cue(AvatarReaction.TOOL_DONE)
        assertFalse(motion.active)
        motion.cue(AvatarReaction.RUN_DONE)
        motion.advance(280.milliseconds)
        assertTrue(motion.lift in 0.08f..0.09f)
        motion.cue(AvatarReaction.RUN_DONE)
        motion.advance(280.milliseconds)
        assertFalse(motion.active)
        assertEquals(0f, motion.lift)
        assertEquals(0f, motion.tilt)
    }

    @Test
    fun pokesAlternateAndApprovalInterruptsImmediately() {
        val motion = MascotFlourish()
        motion.cue(AvatarReaction.POKE)
        motion.advance(210.milliseconds)
        val first = motion.tilt
        assertTrue(first > 0f)
        motion.advance(210.milliseconds)
        motion.cue(AvatarReaction.POKE)
        motion.advance(210.milliseconds)
        assertEquals(-first, motion.tilt)
        motion.cue(AvatarReaction.APPROVAL_ASK)
        assertEquals(0f, motion.tilt)
        assertFalse(motion.active)
    }
}
