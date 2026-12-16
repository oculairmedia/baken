package com.letta.mobile.ui.shell.pages.home

import androidx.compose.ui.unit.Dp
import com.letta.mobile.ui.shell.tokens.ShellDimens

/** One member offered to the greeting's cast: an agent, or the Baken mark ([mark]), and whether it is busy now. */
internal data class LineupMember(val id: String, val busy: Boolean = false, val mark: Boolean = false)

/**
 * The band under the greeting's lines that the cast stands in on a narrow page: the largest tile,
 * with room for its tilt. A wider page also lends the cast the room beside the lines.
 */
internal val GreetingStageHeight: Dp = ShellDimens.homeLineupLarge + ShellDimens.homeLineupLift * 2

/** Make room for two staggered rows on busy Homes without stretching a tiny crew. */
internal fun plazaHeight(count: Int): Dp = GreetingStageHeight +
    ShellDimens.homeLineupMedium * ((count - 3) / 9f).coerceIn(0f, 1f)

/**
 * A member's look in the cast, read from a stable hash of its id so the crew looks the same way every
 * visit: its tile [size] and its [tilt] in degrees, independent of transient activity.
 */
internal class LineupTrait private constructor(val size: Dp, val tilt: Float) {
    companion object {
        fun of(member: LineupMember): LineupTrait {
            val hash = stableHash(member.id)
            val step = hash % SIZE_STEPS
            val size = if (member.mark) ShellDimens.homeLineupMark else SIZES[step]
            val tilt = signedStep(hash / SIZE_STEPS, TILT_STEPS) * ShellDimens.homeLineupTiltStep
            return LineupTrait(size, tilt)
        }

        /** A step from -(steps / 2) to +(steps / 2), [steps] odd. */
        private fun signedStep(value: Int, steps: Int): Int = value % steps - steps / 2

        /**
         * FNV-1a over the id's characters, then a mixing finalizer so ids that differ in one character
         * still land far apart: the same on every platform and every launch.
         */
        private fun stableHash(id: String): Int {
            var hash = FNV_OFFSET
            for (char in id) hash = (hash xor char.code) * FNV_PRIME
            hash = (hash xor (hash ushr MIX_SHIFT_A)) * MIX_A
            hash = (hash xor (hash ushr MIX_SHIFT_B)) * MIX_B
            return (hash xor (hash ushr MIX_SHIFT_A)) and Int.MAX_VALUE
        }

        private val SIZES = listOf(ShellDimens.homeLineupSmall, ShellDimens.homeLineupMedium, ShellDimens.homeLineupLarge)
        private const val SIZE_STEPS = 3
        private const val TILT_STEPS = 5
        private const val FNV_OFFSET = -0x7ee3623b
        private const val FNV_PRIME = 16777619
        private const val MIX_A = 0x7feb352d
        private const val MIX_B = -0x7b935975
        private const val MIX_SHIFT_A = 16
        private const val MIX_SHIFT_B = 15
    }
}
