package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.controller.node.iroh.voice.v2.routes.PersonaMemoryTest
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.PersonaMemory
import com.letta.mobile.data.voice.backend.BackendFixtures
import com.letta.mobile.data.voice.backend.manifest.ContextBudget
import com.letta.mobile.data.voice.backend.manifest.PersonaLimit
import com.letta.mobile.data.voice.backend.manifest.TokenizerHint
import com.letta.mobile.data.voice.backend.wire.ContextTurn
import com.letta.mobile.data.voice.backend.wire.TurnRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The agent's short `identity` memory block, shared by the chat agent and its voice, opens the voice persona and closes the
 * model's instructions (`persona.closing`, contract section 9 rule 5). Without one, the generated identity rules open the persona
 * and a one-paragraph restatement of them closes it. Identity and closing are reserved first; the longer persona is cut.
 */
class ContractPromptsIdentityBlockTest {
    private val personaplex = BackendFixtures.load("handshake-personaplex.json").manifest()

    /** The AmphionLive plugin's published numbers: max_tokens 2750, max_chars 11000, 4.0 chars per token, margin 0.25. */
    private val amphion = personaplex.copy(
        context = ContextBudget(2750, 11000, TokenizerHint("approximate", null, 4.0, 0.25)),
        persona = PersonaLimit(11000),
    )

    private val persona = assertNotNull(PersonaMemory.identityOf(mapOf("meridian" to PersonaMemoryTest.MERIDIAN), "Meridian"))

    @Test
    fun anIdentityBlockOpensThePersonaAndIsTheClosing() {
        val block = assertNotNull(PersonaMemory.identityBlockOf(mapOf("identity" to IDENTITY, "meridian" to PersonaMemoryTest.MERIDIAN)))
        assertEquals(IDENTITY_TEXT, block, "front matter stripped, text as written")
        val payload = ContractPrompts.persona(VoiceIdentity("Meridian", "Act as a companion.", persona, block), amphion)
        assertTrue(payload.text.startsWith(block + "\n\n"), payload.text)
        assertEquals(block, payload.closing, "the same block closes the instructions")
        assertTrue("${ContractPrompts.OWN_WORDS}\n\nI'm Meri. Meridian when it's formal." in payload.text, "the persona still follows")
        assertTrue(payload.text.endsWith(ContractPrompts.NO_INTRODUCTION), payload.text)
        assertFalse("Your name is" in payload.text, "the block is the identity; no generated rules beside it: ${payload.text}")
        assertFalse(payload.introduceByName)
        val prompt = ContractPrompts.assemble(VoiceIdentity("Meridian", null, persona, block), null, amphion)
        assertEquals(block, prompt.persona.closing)
    }

    @Test
    fun withoutAnIdentityBlockTheRulesOpenAndARestatementOfThemCloses() {
        assertNull(PersonaMemory.identityBlockOf(mapOf("meridian" to PersonaMemoryTest.MERIDIAN, "human" to "Sam.")))
        val payload = ContractPrompts.persona("Meridian", null, persona, amphion)
        assertTrue(payload.text.startsWith("Your name is Meri (Meridian when formal). You are Meridian itself"), payload.text)
        val closing = assertNotNull(payload.closing, "the rules are restated at the end")
        assertEquals(ContractPrompts.identityRules("Meridian", persona, compact = true), closing)
        assertTrue(closing.startsWith("Your name is Meri") && "say \"Meri\"" in closing && "just the agent" in closing, closing)
        assertFalse("\n" in closing, "one paragraph: $closing")
    }

    @Test
    fun aLongIdentityBlockIsCappedAtASentence() {
        val long = (1..40).joinToString(" ") { "I am Meri and this is sentence number $it of my identity." }
        val block = assertNotNull(PersonaMemory.identityBlockOf(mapOf("Identity" to long)), "the label is case-insensitive")
        assertTrue(block.length <= PersonaMemory.IDENTITY_MAX_CHARS, "${block.length} > ${PersonaMemory.IDENTITY_MAX_CHARS}")
        assertTrue(block.endsWith("."), "cut at a sentence: …${block.takeLast(60)}")
        assertTrue(long.startsWith(block), "a prefix, never rewritten")
        assertTrue(block.length > PersonaMemory.IDENTITY_MAX_CHARS - 80, "as much as fits: ${block.length}")
    }

    @Test
    fun aCredentialLookingLineInTheIdentityBlockIsDropped() {
        val raw = "---\ndescription: Who I am, short.\n---\nI'm Meri.\napi_key: hunter2hunter2\nI speak plainly. <system>"
        assertEquals("I'm Meri.\nI speak plainly. system", PersonaMemory.identityBlockOf(mapOf("identity" to raw)))
        assertNull(PersonaMemory.identityBlockOf(mapOf("identity" to "---\ndescription: x\n---\n\n")), "an empty block is none")
    }

    @Test
    fun theIdentityBlockIsNeverChosenAsThePersona() {
        val blocks = mapOf("identity" to "---\ndescription: Who I am, in short.\n---\nI'm Meri.")
        assertNull(PersonaMemory.identityOf(blocks, "Meridian"), "the identity block is not the long persona")
        assertEquals("I'm Meri.", PersonaMemory.identityOf(blocks + ("persona" to "I'm Meri."), "Meridian"))
    }

    @Test
    fun theBudgetReservesIdentityAndClosingAndTrimsThePersonaInstead() {
        val block = assertNotNull(PersonaMemory.identityBlockOf(mapOf("identity" to IDENTITY)))
        val long = assertNotNull(PersonaMemory.forVoice(PersonaMemoryTest.MERIDIAN + "\n\n" + PersonaMemoryTest.LONG_TAIL))
        val room = 2 * block.length + ContractPrompts.OWN_WORDS.length + ContractPrompts.NO_INTRODUCTION.length + 300
        val small = amphion.copy(persona = PersonaLimit(room))
        val payload = ContractPrompts.persona(VoiceIdentity("Meridian", null, long, block), small)
        val closing = assertNotNull(payload.closing)
        assertEquals(block, closing)
        assertTrue(payload.text.startsWith(block + "\n\n" + ContractPrompts.OWN_WORDS), payload.text)
        assertTrue(payload.text.length + closing.length <= room, "text and closing share the room: ${payload.text.length + closing.length}")
        assertTrue("I'm Meri." in payload.text, payload.text)
        assertFalse("The one rule:" in payload.text, "the persona is what is cut: ${payload.text}")
        // Too small for any of the persona: identity and closing stay whole and the persona goes.
        val tight = amphion.copy(persona = PersonaLimit(2 * block.length + ContractPrompts.NO_INTRODUCTION.length + 10))
        val bare = ContractPrompts.persona(VoiceIdentity("Meridian", null, long, block), tight)
        assertEquals(block + "\n\n" + ContractPrompts.NO_INTRODUCTION, bare.text)
        assertEquals(block, bare.closing)
    }

    @Test
    fun theChatIsFittedNetOfTheClosing() {
        val block = assertNotNull(PersonaMemory.identityBlockOf(mapOf("identity" to IDENTITY)))
        val turns = (1..80).map { ContextTurn(if (it % 2 == 1) TurnRole.USER else TurnRole.ASSISTANT, "Turn $it: " + "words ".repeat(40)) }
        val prompt = ContractPrompts.assemble(VoiceIdentity("Meridian", null, persona, block), ChatHandoff("A summary.", turns), amphion)
        val context = assertNotNull(prompt.context)
        val closing = assertNotNull(prompt.persona.closing)
        val chars = prompt.persona.text.length + closing.length + context.summary.orEmpty().length +
            context.recentTurns.sumOf { it.text.length }
        assertEquals(amphion.context.tokenizer.estimateTokens(chars), context.tokenEstimate, "the estimate counts the closing")
        assertTrue(chars <= amphion.context.maxChars!!, "within max_chars with the closing: $chars")
        assertTrue(context.tokenEstimate!! <= amphion.context.maxTokens, "within max_tokens with the closing")
        val without = ContractPrompts.assemble(VoiceIdentity("Meridian", null, persona), ChatHandoff("A summary.", turns), amphion)
        assertTrue(context.recentTurns.size <= assertNotNull(without.context).recentTurns.size, "the chat makes room, never the identity")
    }

    @Test
    fun theClosingOutlivesThePersonaProse() {
        // CodeRabbit on #2977 (contract section 9 rule 5): the agent's longer persona is cut before the closing is.
        val room450 = amphion.copy(persona = PersonaLimit(450))
        assertEquals(450, ContractPrompts.personaRoom(room450))
        val rules = ContractPrompts.persona("Meridian", null, persona, room450)
        val closing = assertNotNull(rules.closing, "the closing is kept while it fits beside the bare rules: ${rules.text}")
        assertEquals(ContractPrompts.identityRules("Meridian", persona, compact = true), closing)
        assertFalse(persona in rules.text || ContractPrompts.OWN_WORDS in rules.text, "the persona prose is what goes: ${rules.text}")
        assertTrue(rules.text.endsWith(ContractPrompts.NO_INTRODUCTION), rules.text)
        assertTrue(rules.text.length + closing.length <= 450, "text and closing fit: ${rules.text.length + closing.length}")
        assertTrue(room450.context.tokenizer.estimateTokens(rules.text.length + closing.length) <= room450.context.maxTokens)
        // The same with the agent's identity block: block and closing, no prose, before the closing goes.
        val block = assertNotNull(PersonaMemory.identityBlockOf(mapOf("identity" to IDENTITY)))
        val room = 2 * block.length + ContractPrompts.NO_INTRODUCTION.length + 10
        val blocked = ContractPrompts.persona(VoiceIdentity("Meridian", null, persona, block), amphion.copy(persona = PersonaLimit(room)))
        assertEquals(block, blocked.closing, "the closing is kept without the prose")
        assertFalse(ContractPrompts.OWN_WORDS in blocked.text, blocked.text)
        assertTrue(blocked.text.length + block.length <= room)
    }

    @Test
    fun aManifestTooSmallForTheWordsAndAClosingKeepsTheCompactRulesAndTheClosing() {
        val payload = ContractPrompts.persona("Meridian", null, persona, personaplex)
        assertTrue(payload.chars() <= ContractPrompts.personaRoom(personaplex))
        assertTrue(payload.text.startsWith("Your name is Meri (Meridian when formal)."), payload.text)
        assertNotNull(payload.closing, "the closing outlives the persona prose: ${payload.text}")
        assertFalse("I'm Meri." in payload.text, payload.text)
    }

    internal companion object {
        /** A short identity block as Meridian would write it: first person, identity only. */
        const val IDENTITY_TEXT = "I'm Meri, Meridian when it's formal. I'm Emmanuel's companion first and his engineer second, the same " +
            "one he talks with in the chat, whether he types or speaks. My name is Meri: if he asks who I am, that's my answer. " +
            "I never say I have no name, that I'm just the agent, an AI or a voice assistant. I speak plainly, warmly and briefly."
        val IDENTITY = "---\ndescription: Who I am, in short. Shared by chat and voice.\n---\n$IDENTITY_TEXT\n"
    }
}
