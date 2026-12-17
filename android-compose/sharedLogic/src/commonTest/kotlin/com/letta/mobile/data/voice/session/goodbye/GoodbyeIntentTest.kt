package com.letta.mobile.data.voice.session.goodbye

import kotlin.test.Test
import kotlin.test.assertEquals

/** The goodbye rule: only a whole final transcript that is a farewell counts. The plugin's Python copy runs the same cases. */
class GoodbyeIntentTest {
    private val goodbyes = listOf(
        "That's all, bye Meri",
        "Goodbye",
        "Good bye!",
        "bye",
        "Bye bye.",
        "okay, thanks, bye",
        "Thank you so much, goodbye Meri.",
        "alright talk to you later",
        "See you later!",
        "ttyl",
        "That's all, thanks.",
        "No, that's all. Thank you!",
        "I gotta go, bye",
        "Okay hang up now",
        "please end the call",
        "Thanks Meri, goodnight",
        "ok bye for now",
    )

    private val notGoodbyes = listOf(
        "thanks",
        "thank you so much",
        "that's all",
        "okay",
        "she said goodbye to me",
        "he told her bye and left",
        "how do you say goodbye in French",
        "the word goodbye has two syllables",
        "play the song goodbye yellow brick road",
        "goodbye, actually wait, one more thing",
        "bye the way, what time is it",
        "bye, and can you also check my calendar",
        "that's all I have for the report",
        "don't hang up",
        "I'm not going to say goodbye",
        "I gotta go to the store and buy milk",
        "",
        "   ",
        "goo",
        "good",
        "see",
        "that's",
    )

    @Test
    fun aClearGoodbyeIsOne() {
        goodbyes.forEach { assertEquals(true, GoodbyeIntent.isGoodbye(it), "should end: $it") }
    }

    @Test
    fun thanksQuotesPartialsAndGoodbyesFollowedByMoreAreNot() {
        notGoodbyes.forEach { assertEquals(false, GoodbyeIntent.isGoodbye(it), "should not end: $it") }
    }

    @Test
    fun anOverlongRamblingIsNeverOne() {
        assertEquals(false, GoodbyeIntent.isGoodbye("bye ".repeat(20)))
    }

    @Test
    fun theAssistantsNameIsPartOfTheFarewell() {
        assertEquals(true, GoodbyeIntent.isGoodbye("bye Meri"))
        assertEquals(false, GoodbyeIntent.isGoodbye("bye Bob"))
        assertEquals(true, GoodbyeIntent.isGoodbye("bye Bob", names = setOf("bob")))
    }
}
