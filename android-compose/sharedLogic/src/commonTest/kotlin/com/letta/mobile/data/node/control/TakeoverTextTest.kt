package com.letta.mobile.data.node.control

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TakeoverTextTest {
    private val mail = UncertainToolCall("k-mail", "toolu_send_mail", "conv-1")
    private val deploy = UncertainToolCall("k-deploy", "toolu_deploy", "conv-2")

    @Test
    fun theSettingIsStatedInPlainWords() {
        assertEquals(
            "Another device takes over by itself after this one has been out of reach for 5 minutes.",
            TakeoverText.setting(FailoverChoice.Automatic(afterMs = 300_000L)),
        )
        assertEquals(
            "Another device only takes over when you tell it to.",
            TakeoverText.setting(FailoverChoice.Manual),
        )
    }

    @Test
    fun theWindowReadsInTheLargestWholeUnit() {
        assertEquals("30 seconds", TakeoverText.window(30_000L))
        assertEquals("1 second", TakeoverText.window(1_000L))
        assertEquals("1 minute", TakeoverText.window(60_000L))
        assertEquals("90 seconds", TakeoverText.window(90_000L))
        assertEquals("2 hours", TakeoverText.window(7_200_000L))
        assertEquals("1 second", TakeoverText.window(500L))
    }

    @Test
    fun aTakeoverNamesWhatItDoesAndWhatMayRepeat() {
        val none = TakeoverText.confirm("Laptop", emptyList())
        assertEquals("Take over on Laptop?", none.title)
        assertTrue("start where the last device left off" in none.body)
        assertNull(none.mayRepeat)

        val some = TakeoverText.confirm("Laptop", listOf(mail, deploy))
        val repeat = checkNotNull(some.mayRepeat)
        assertTrue("2 actions may run a second time" in repeat)
        assertTrue("toolu_send_mail" in repeat && "toolu_deploy" in repeat)
    }

    @Test
    fun oneActionIsSingular() {
        val one = checkNotNull(TakeoverText.confirm("Laptop", listOf(mail)).mayRepeat)
        assertTrue("1 action may run a second time" in one)
    }

    @Test
    fun theSameListIsShownOnEveryDevice() {
        val shown = TakeoverText.uncertainList(listOf(deploy, mail))
        assertEquals(
            listOf("toolu_deploy in conv-2", "toolu_send_mail in conv-1"),
            shown,
        )
        assertEquals(emptyList(), TakeoverText.uncertainList(emptyList()))
    }

    @Test
    fun everyRefusalTheHostNamesHasPlainText() {
        val codes = listOf(
            "unknown_agent", "already_holder", "no_takeover", "no_execute", "not_active", "busy", "quorum_unsupported",
        )
        val texts = codes.map { TakeoverText.refusal(it) }
        assertEquals(codes.size, texts.toSet().size)
        assertTrue(texts.all { it.isNotBlank() && "_" !in it })
        assertEquals("This device isn't allowed to take over agents.", TakeoverText.refusal("no_takeover"))
    }

    @Test
    fun anUnknownRefusalNeverShowsItsCode() {
        val text = TakeoverText.refusal("brand_new_code")
        assertEquals("Couldn't take over. Try again.", text)
    }
}
