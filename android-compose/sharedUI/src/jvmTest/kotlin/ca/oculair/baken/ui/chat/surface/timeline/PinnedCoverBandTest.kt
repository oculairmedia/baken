package ca.oculair.baken.ui.chat.surface.timeline

import kotlin.test.Test
import kotlin.test.assertEquals

class PinnedCoverBandTest {
    @Test
    fun pushedTallCopyKeepsItsTintWhenOnlyACompactSliceRemains() {
        // Both copies end at 140 after push-out; the approaching prompt clips them at 128.
        val held = withPinnedCoverBand(heightPx = 160, bottomPx = 256, guardPx = 300f, gradePx = 16f, band = ::Pair)
        val pushed = withPinnedCoverBand(heightPx = 160, bottomPx = 140, guardPx = 128f, gradePx = 16f, band = ::Pair)
        val compact = withPinnedCoverBand(heightPx = 48, bottomPx = 140, guardPx = 128f, gradePx = 16f, band = ::Pair)
        assertEquals(0.45f, held.second)
        assertEquals(112f to held.second, pushed)
        assertEquals(128f to 1f, compact)
    }
}
