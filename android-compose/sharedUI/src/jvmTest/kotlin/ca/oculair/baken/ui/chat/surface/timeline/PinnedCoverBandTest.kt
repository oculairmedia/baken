package ca.oculair.baken.ui.chat.surface.timeline

import kotlin.test.Test
import kotlin.test.assertEquals

class PinnedCoverBandTest {
    @Test
    fun pushedTallCopyKeepsItsTintWhenOnlyACompactSliceRemains() {
        // Both copies end at 140 after push-out; the approaching prompt clips them at 128.
        val held = pinnedCoverBand(heightPx = 160, bottomPx = 256, guardPx = 300f, gradePx = 16f)
        val pushed = pinnedCoverBand(heightPx = 160, bottomPx = 140, guardPx = 128f, gradePx = 16f)
        val compact = pinnedCoverBand(heightPx = 48, bottomPx = 140, guardPx = 128f, gradePx = 16f)
        assertEquals(0.45f, held.strength)
        assertEquals(PinnedCoverBand(112f, held.strength), pushed)
        assertEquals(PinnedCoverBand(128f, 1f), compact)
    }
}
