package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.PersonaMemoryTest
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.PersonaMemory
import com.letta.mobile.data.voice.backend.BackendFixtures
import com.letta.mobile.data.voice.backend.manifest.ContextBudget
import com.letta.mobile.data.voice.backend.manifest.PersonaLimit
import com.letta.mobile.data.voice.backend.manifest.TokenizerHint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The voice persona opens with short, explicit identity rules built from the agent being called: a small voice model skims long
 * persona prose and answers "I don't have a name, I'm just the agent". The rules name the agent, answer its name only when asked,
 * and are never trimmed: the agent's own words are cut instead.
 */
class ContractPromptsIdentityRulesTest {
    private val personaplex = BackendFixtures.load("handshake-personaplex.json").manifest()

    /** The AmphionLive plugin's published numbers: max_tokens 2750, max_chars 11000, 4.0 chars per token, margin 0.25. */
    private val amphion = personaplex.copy(
        context = ContextBudget(2750, 11000, TokenizerHint("approximate", null, 4.0, 0.25)),
        persona = PersonaLimit(11000),
    )

    private val never = "Never say you have no name, that you are just the agent, an AI, a model, a voice agent or a voice assistant"

    @Test
    fun meridiansPersonaOpensWithRulesNamingMeriThenItsOwnWords() {
        val identity = assertNotNull(PersonaMemory.identityOf(mapOf("meridian" to PersonaMemoryTest.MERIDIAN), "Meridian"))
        val text = ContractPrompts.persona("Meridian", "Act as a companion.", identity, amphion).text
        val rules = text.substringBefore("\n\n")
        assertTrue(rules.startsWith("Your name is Meri (Meridian when formal)."), "the rules come first: $text")
        assertTrue("say \"Meri\"" in rules, rules)
        assertTrue(never in rules, rules)
        assertTrue("You are Meridian itself" in rules, rules)
        assertFalse("This is you" in rules || "I'm Meri." in rules, "the rules are their own paragraph: $rules")
        val rest = text.removePrefix(rules + "\n\n")
        assertTrue(rest.startsWith(ContractPrompts.OWN_WORDS + "\n\nI'm Meri. Meridian when it's formal."), rest)
        assertTrue(text.endsWith(ContractPrompts.NO_INTRODUCTION), text)
        assertFalse(ContractPrompts.persona("Meridian", null, identity, amphion).introduceByName)
        // Answer the name when asked; never volunteer it.
        assertFalse(Regex("(?i)introduce yourself as|start by saying|greet .* with your name").containsMatchIn(rules), rules)
    }

    @Test
    fun anotherAgentGetsItsOwnNameAndNeverMeri() {
        val identity = "I am Atlas. I map routes and keep answers short.\n\nHow I sound:\nDry."
        val text = ContractPrompts.persona("Atlas", null, identity, amphion).text
        assertTrue(text.startsWith("Your name is Atlas. You are Atlas itself"), text)
        assertTrue("say \"Atlas\"" in text && never in text, text)
        assertFalse("Meri" in text, "no hard-coded name: $text")
        assertFalse("when formal" in text, "no parenthetical when the short name is the name: $text")
    }

    @Test
    fun withoutASelfNameTheShortNameIsTheFullName() {
        val identity = "A steady companion who speaks plainly. I am here for the long haul."
        val text = ContractPrompts.persona("Juniper Vale", null, identity, amphion).text
        assertTrue(text.startsWith("Your name is Juniper Vale. You are Juniper Vale itself"), text)
        assertTrue("say \"Juniper Vale\"" in text, text)
        assertFalse("when formal" in text, text)
        assertEquals("Ada", ContractPrompts.shortName("Ada Lovelace", "Call me Ada. I compute."))
        assertEquals("Meri", ContractPrompts.shortName("Meridian", "I\u2019m Meri. Meridian when it's formal."))
        assertEquals("Lester", ContractPrompts.shortName("Lester", "I'm Lester. I'm Emmanuel's planner."))
    }

    @Test
    fun theNeutralPersonaHasNoRules() {
        assertEquals(null, ContractPrompts.identityRules(null, "I'm Meri."))
        val text = ContractPrompts.persona(null, null, "I'm someone. I help.", amphion).text
        assertTrue(text.startsWith(ContractPrompts.OWN_WORDS), text)
        assertFalse("Your name is" in text, text)
        val neutral = ContractPrompts.assemble(VoiceIdentity(null, null, null), null, amphion).persona.text
        assertFalse("Your name is" in neutral, neutral)
    }

    @Test
    fun aTinyBudgetCutsTheOwnWordsAndKeepsTheRulesWhole() {
        val identity = assertNotNull(
            PersonaMemory.forVoice(PersonaMemoryTest.MERIDIAN + "\n\n" + PersonaMemoryTest.LONG_TAIL),
        )
        val rules = assertNotNull(ContractPrompts.identityRules("Meridian", identity))
        val room = rules.length + ContractPrompts.OWN_WORDS.length + ContractPrompts.NO_INTRODUCTION.length + 300
        val small = amphion.copy(persona = PersonaLimit(room))
        val text = ContractPrompts.persona("Meridian", null, identity, small).text
        assertTrue(text.startsWith(rules + "\n\n" + ContractPrompts.OWN_WORDS), "the rules survive whole: $text")
        assertTrue(text.length <= room, "${text.length} > $room")
        assertTrue("I'm Meri." in text, text)
        assertFalse("The one rule:" in text, "the agent's own words are what is cut: $text")
        val prompt = ContractPrompts.assemble(VoiceIdentity("Meridian", null, identity), null, small)
        assertEquals(text, prompt.persona.text)
    }

    @Test
    fun aManifestTooSmallForTheFullRulesKeepsTheCompactOnesAndTheClosing() {
        val identity = assertNotNull(PersonaMemory.identityOf(mapOf("meridian" to PersonaMemoryTest.MERIDIAN), "Meridian"))
        val payload = ContractPrompts.persona("Meridian", null, identity, personaplex)
        val text = payload.text
        // Contract section 9 rule 5: the closing outlives the persona prose, which is what goes when both do not fit.
        assertNotNull(payload.closing, "the closing is kept: $text")
        assertTrue(payload.chars() <= ContractPrompts.personaRoom(personaplex), "${payload.chars()}: $text")
        assertTrue(text.startsWith("Your name is Meri (Meridian when formal)."), text)
        assertTrue("say \"Meri\"" in text && "just the agent" in text, text)
        assertFalse("I'm Meri." in text, "the persona prose went before the closing: $text")
    }
}

/** CodeRabbit findings on #2976: an ambiguous self-name, and a fallback persona over the manifest's limit. */
class ContractPromptsIdentityReviewTest {
    private val personaplex = BackendFixtures.load("handshake-personaplex.json").manifest()

    @Test
    fun onlyTheFirstSelfNameClauseOfTheFirstSentenceIsTheShortName() {
        assertEquals("Lester", ContractPrompts.shortName("Lester", "I'm Lester. I'm Canadian and I keep answers short."))
        assertEquals("Lester", ContractPrompts.shortName("Lester", "I keep answers short. I'm Canadian."), "not the first sentence")
        assertEquals("Lester", ContractPrompts.shortName("Lester", "I'm Canadian and I keep answers short."), "not a bare name")
        assertEquals("Meri", ContractPrompts.shortName("Meridian", "I'm Meri. Meridian when it's formal."))
        assertEquals("Meri", ContractPrompts.shortName("Meridian", "I'm Meri, Meridian when it's formal. I'm Canadian."))
        assertEquals("Ada", ContractPrompts.shortName("Ada Lovelace", "Call me Ada. I compute."))
        val text = ContractPrompts.persona("Lester", null, "I'm Lester. I'm Canadian and I keep answers short.", personaplex).text
        assertFalse("Canadian\"" in text || "name is Canadian" in text, text)
    }

    @Test
    fun aMultiWordSelfNameIsTheFullNameAndALaterClauseIsNeverSearched() {
        assertEquals("Ada Lovelace", ContractPrompts.shortName("Ada Lovelace", "I'm Ada Lovelace, I'm Canadian."))
        assertEquals("Ada Lovelace", ContractPrompts.shortName("Ada Lovelace", "I am Ada Lovelace, I'm Canadian."))
        assertEquals("Ada", ContractPrompts.shortName("Ada Lovelace", "I'm Ada. I compute."))
        assertEquals("Meri", ContractPrompts.shortName("Meridian", "I'm Meri. Meridian when it's formal."))
        assertEquals("Lester", ContractPrompts.shortName("Lester", "I'm Lester. I'm Canadian and I keep answers short."))
        val rules = ContractPrompts.identityRules("Ada Lovelace", "I'm Ada Lovelace, I'm Canadian.")
        assertTrue(rules != null && rules.startsWith("Your name is Ada Lovelace.") && "Canadian" !in rules, rules)
    }

    @Test
    fun everyFallbackFitsTheManifestsLimit() {
        val description = "A dry-witted travel planner who keeps every answer short, plain and useful for the user's trips abroad"
        for (max in listOf(200, 120, 60, 30)) {
            val small = personaplex.copy(persona = PersonaLimit(max))
            val room = ContractPrompts.personaRoom(small)
            val payload = ContractPrompts.persona("Lester", description, "I'm Lester.", small)
            val spent = payload.text.length + payload.closing.orEmpty().length
            assertTrue(spent <= room, "max_chars $max: $spent > $room: ${payload.text} | ${payload.closing}")
            assertTrue(payload.text.isNotBlank(), "max_chars $max: never empty")
            assertTrue(small.context.tokenizer.estimateTokens(spent) <= small.context.maxTokens, "within max_tokens")
            val longBlock = "I'm Lester. " + "x".repeat(300)
            val blocked = ContractPrompts.persona(VoiceIdentity("Lester", description, "I'm Lester.", longBlock), small)
            val blockSpent = blocked.text.length + blocked.closing.orEmpty().length
            assertTrue(blockSpent <= room, "identity-block path, max_chars $max: $blockSpent > $room")
        }
        val tight = ContractPrompts.persona("Lester", description, "I'm Lester.", personaplex.copy(persona = PersonaLimit(200))).text
        assertTrue(tight.startsWith("You are Lester"), "the one line, the description dropped first: $tight")
    }
}
