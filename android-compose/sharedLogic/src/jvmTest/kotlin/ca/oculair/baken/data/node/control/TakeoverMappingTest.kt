package ca.oculair.baken.data.node.control

import ca.oculair.baken.core.ffi.FailoverSetting
import ca.oculair.baken.core.ffi.TakeoverOutcome
import ca.oculair.baken.core.ffi.UncertainAction
import kotlin.test.Test
import kotlin.test.assertEquals

class TakeoverMappingTest {
    @Test
    fun theCoresSettingReadsAsTheSharedChoice() {
        assertEquals(FailoverChoice.Manual, FailoverSetting.Manual.toChoice())
        assertEquals(FailoverChoice.Automatic(300_000L), FailoverSetting.Automatic(300_000uL).toChoice())
    }

    @Test
    fun theCoresUncertainActionsKeepTheirOrderAndFields() {
        val outcome = TakeoverOutcome(
            3uL,
            "01".repeat(32),
            listOf(UncertainAction("k-a", "call-a", "conv-1"), UncertainAction("k-b", "call-b", "conv-2")),
        )
        assertEquals(
            listOf(UncertainToolCall("k-a", "call-a", "conv-1"), UncertainToolCall("k-b", "call-b", "conv-2")),
            outcome.uncertainCalls(),
        )
        assertEquals(
            "Another device only takes over when you tell it to.",
            TakeoverText.setting(FailoverSetting.Manual.toChoice()),
        )
    }
}
