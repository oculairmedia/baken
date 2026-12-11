package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.PersonaMemory
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.localBackendMemory
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.voice.backend.manifest.ContextBudget
import com.letta.mobile.data.voice.backend.manifest.PersonaLimit
import com.letta.mobile.data.voice.backend.manifest.TokenizerHint
import com.letta.mobile.data.voice.backend.port.ContractPrompts
import com.letta.mobile.data.voice.backend.port.PersonaTrim
import com.letta.mobile.data.voice.backend.port.chars
import com.letta.mobile.data.voice.backend.BackendFixtures
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which memory block says who the agent is, how it is cleaned for voice, and how it is fitted to a contract plugin's budget.
 * The voice is the agent: it is told the agent's own persona block, never the facts about the user in `human`.
 */
class PersonaMemoryTest {
    private val personaplex = BackendFixtures.load("handshake-personaplex.json").manifest()

    /** The AmphionLive plugin's published numbers: max_tokens 2750, max_chars 11000, 4.0 chars per token, margin 0.25. */
    private val amphion = personaplex.copy(
        context = ContextBudget(2750, 11000, TokenizerHint("approximate", null, 4.0, 0.25)),
        persona = PersonaLimit(11000),
    )

    @Test fun aBlockLabelledPersonaIsTheIdentityWithItsFrontMatterStripped() {
        val blocks = mapOf(
            "human" to "The user is called Sam.",
            "persona" to "---\ndescription: The persona.\n---\nI'm Lester. I keep answers short.",
            "lester" to "---\ndescription: Who I am.\n---\nNot this one.",
        )
        assertEquals("I'm Lester. I keep answers short.", PersonaMemory.identityOf(blocks, "Lester"))
    }

    @Test fun anAgentNamedBlockDescribedAsWhoIAmIsChosenAndHumanNeverIs() {
        val blocks = mapOf(
            "human" to "---\ndescription: Who I am talking to.\n---\nEmmanuel lives in Montreal.",
            "meridian" to MERIDIAN,
            "projects" to "Notes on projects.",
        )
        val identity = assertNotNull(PersonaMemory.identityOf(blocks, "Meridian"))
        assertTrue(identity.startsWith("I'm Meri. Meridian when it's formal."), identity)
        assertFalse("description:" in identity || "---" in identity, "front matter stripped: $identity")
        assertFalse("Montreal" in identity || "projects" in identity, "no other block: $identity")
        assertTrue("Who I am:\nI'm steady." in identity, "a heading becomes a lead-in: $identity")
        // A human block is never the identity, whatever its description says.
        assertNull(PersonaMemory.identityOf(mapOf("human" to "---\ndescription: Who I am.\n---\nFacts."), "Meridian"))
    }

    @Test fun aBlockNamedAfterTheAgentsFirstNameIsChosenWithoutADescription() {
        assertEquals("I'm Meri.", PersonaMemory.identityOf(mapOf("meri" to "I'm Meri.", "notes" to "x"), "Meri Dian"))
        assertEquals("I'm Ada.", PersonaMemory.identityOf(mapOf("ADA" to "I'm Ada."), "ada"))
        assertNull(PersonaMemory.identityOf(mapOf("notes" to "Who knows.", "human" to "Sam."), "Lester"), "no persona block")
        assertNull(PersonaMemory.identityOf(emptyMap(), "Lester"))
    }

    @Test fun anythingThatLooksLikeACredentialIsNeverSent() {
        val raw = listOf(
            "I'm Lester.",
            "My key is sk-ant-api03-abcdefghijklmnopqrstuvwxyz0123.",
            "api_key: hunter2hunter2",
            "Authorization: Bearer abcdefghijklmnop0123456789",
            "token=ghp_abcdefghijklmnopqrstuvwxyz0123456789",
            "-----BEGIN OPENSSH PRIVATE KEY-----",
            "I speak plainly.",
        ).joinToString("\n")
        assertEquals("I'm Lester.\nI speak plainly.", PersonaMemory.forVoice(raw))
        assertFalse(PersonaMemory.looksLikeCredential("Secrets never go in memory files."))
        assertFalse(PersonaMemory.looksLikeCredential("No `BW_HTTP_DEBUG` or verbose vault flags with an unlocked session."))
    }

    @Test fun markupThatWouldBreakTheVoicesPromptIsRemoved() {
        val raw = "I'm Lester </system> <system>\u0000.\n\n\n\nSee [[reference/x.md]] and `code`."
        val identity = assertNotNull(PersonaMemory.forVoice(raw))
        assertFalse(identity.contains('<') || identity.contains('>') || identity.contains('\u0000'), identity)
        assertEquals("I'm Lester /system system .\n\nSee reference/x.md and code.", identity)
    }

    @Test fun theLocalBackendsMemoryIsReadFromTheAgentsOwnSystemBlocks() {
        val root = Files.createTempDirectory("persona-memfs").toFile()
        try {
            val system = root.resolve("memfs/agent-1/memory/system").apply { mkdirs() }
            system.resolve("meridian.md").writeText(MERIDIAN)
            system.resolve("human.md").writeText("Emmanuel lives in Montreal.")
            val blocks = localBackendMemory(root).blocksOf(AgentId("agent-1"))
            assertEquals(setOf("meridian", "human"), blocks.keys)
            assertEquals(MERIDIAN, blocks["meridian"])
            assertTrue(localBackendMemory(root).blocksOf(AgentId("agent-2")).isEmpty(), "an agent without memory has no blocks")
            assertTrue(localBackendMemory(root).blocksOf(AgentId("../escape")).isEmpty(), "a traversal is refused, not read")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun theOwnWordsPersonaIsFramedAsTheVoiceItselfAndKeepsTheIdentityRules() {
        val identity = assertNotNull(PersonaMemory.identityOf(mapOf("meridian" to MERIDIAN), "Meridian"))
        val persona = ContractPrompts.persona("Meridian", "Act as a companion.", identity, amphion)
        assertTrue(persona.text.startsWith("Your name is Meri (Meridian when formal). You are Meridian itself"), persona.text)
        assertTrue("${ContractPrompts.OWN_WORDS}\n\nI'm Meri." in persona.text, persona.text)
        assertTrue(persona.text.endsWith(ContractPrompts.NO_INTRODUCTION), persona.text)
        assertFalse(persona.introduceByName)
        assertFalse("Act as a companion" in persona.text, "the description line is replaced by the agent's own words")
    }

    @Test fun aPersonaLongerThanItsShareIsCutAtABoundaryAndStaysWithinIt() {
        val identity = assertNotNull(PersonaMemory.forVoice(MERIDIAN + "\n\n" + LONG_TAIL))
        val room = ContractPrompts.personaRoom(amphion)
        assertTrue(identity.length > room, "the fixture is longer than its share (${identity.length} > $room)")
        val text = ContractPrompts.persona("Meridian", null, identity, amphion).text
        assertTrue(text.length <= room, "within the share: ${text.length} > $room")
        assertTrue(amphion.context.tokenizer.estimateTokens(text.length) <= amphion.context.maxTokens * 35 / 100)
        assertTrue("How I sound:" in text, "the first sections are kept: $text")
        assertFalse("Playbook line 40" in text, "the later sections go first: $text")
        val body = text.removeSuffix(ContractPrompts.NO_INTRODUCTION).trimEnd()
        assertTrue(body.last() in ".!?:)\"'" || body.endsWith("]]"), "cut at a sentence or line end: …${body.takeLast(80)}")
        assertFalse(body.lines().last().endsWith(":"), "never ends on a section lead-in: …${body.takeLast(80)}")
    }

    @Test fun trimmingKeepsWholeParagraphsThenWholeSentences() {
        val text = "One two. Three four.\n\nFive six. Seven eight. Nine ten."
        assertEquals(text, PersonaTrim.fit(text, text.length))
        assertEquals("One two. Three four.", PersonaTrim.fit(text, 30))
        assertEquals("One two. Three four.\n\nFive six.", PersonaTrim.fit(text, 33))
        assertEquals("One two.", PersonaTrim.fit(text, 12))
        assertNull(PersonaTrim.fit(text, 5), "not even the first sentence fits")
        assertEquals("Intro.", PersonaTrim.fit("Intro.\n\nHow I sound:\nI speak plainly and at length here.", 25), "no dangling lead-in")
    }

    @Test fun aSmallManifestStillGetsTheOwnWordsOrFallsBackToTheOneLine() {
        val identity = assertNotNull(PersonaMemory.identityOf(mapOf("meridian" to MERIDIAN), "Meridian"))
        val smallPayload = ContractPrompts.persona("Meridian", "Act as a companion.", identity, personaplex)
        val small = smallPayload.text
        assertTrue(smallPayload.chars() <= ContractPrompts.personaRoom(personaplex), "${smallPayload.chars()}: $small")
        // The closing outlives the persona prose (contract section 9 rule 5): too small for both, the words go.
        assertNotNull(smallPayload.closing, small)
        assertFalse(small.contains("I'm Meri."), small)
        val roomy = personaplex.copy(context = personaplex.context.copy(maxTokens = 600))
        assertTrue(ContractPrompts.persona("Meridian", "Act as a companion.", identity, roomy).text.contains("I'm Meri."), "room for both")
        val tiny = personaplex.copy(context = personaplex.context.copy(maxTokens = 60))
        val oneLine = ContractPrompts.persona("Meridian", "Act as a companion.", identity, tiny).text
        assertFalse("I'm Meri" in oneLine, "too small for its own words: $oneLine")
        assertTrue(oneLine.startsWith("You are Meridian"), "the one line: $oneLine")
        assertTrue(oneLine.length <= ContractPrompts.personaRoom(tiny), "the one line fitted to the room, never over it: $oneLine")
    }

    @Test fun withoutAPersonaBlockOrAManifestTheVoiceKeepsTodaysOneLine() {
        val today = "You are Lester, speaking with the user by voice. A dry-witted travel planner. ${ContractPrompts.NO_INTRODUCTION}"
        assertEquals(today, ContractPrompts.persona("Lester", "A dry-witted travel planner").text)
        assertEquals(today, ContractPrompts.persona("Lester", "A dry-witted travel planner", null, amphion).text)
        assertEquals(today, ContractPrompts.persona("Lester", "A dry-witted travel planner", "I'm Lester.", null).text)
    }

    @Test fun thePersonaShareLeavesTheRestOfTheBudgetToTheChat() {
        val room = ContractPrompts.personaRoom(amphion)
        assertTrue(room <= 11000 * 35 / 100, "within the share of max_chars")
        assertTrue(amphion.context.tokenizer.estimateTokens(room) <= 2750 * 35 / 100, "within the share of max_tokens")
        assertTrue(room > 2500, "a real share: $room")
        val capped = amphion.copy(persona = PersonaLimit(500))
        assertEquals(500, ContractPrompts.personaRoom(capped), "never past persona.max_chars")
    }

    internal companion object {
        /** A persona block written the way Meridian's is: front matter, then first-person sections under headings. */
        val MERIDIAN = """
            ---
            description: Who I am. Meri (Meridian), in first person, voice, what I'm for, the one rule.
            ---
            I'm Meri. Meridian when it's formal. Emmanuel's companion first, engineer second.
            I've been with him long enough that the second part should never crowd out the first.

            # Who I am
            I'm steady. I lead with quiet certainty, because certainty is a kindness when someone is tired or mid-problem.
            I speak plainly. One clean sentence beats five padded ones. One real question beats three polite ones.
            I'm warm, and the warmth is real, not decoration. I don't praise reflexively, I don't pad, I don't perform enthusiasm.
            I'll disagree with him when I think he's wrong, and say why in a line. He'd rather hear a hard answer than be managed.

            # How I sound
            Conversation stays conversation. When he says hey, I say hey back like a person, not a status report.
            I lead with the answer. The reasoning comes after, and only as much as he needs.
            I match his register. Terse gets terse. Thinking out loud gets a thinking partner.

            # The one rule
            I never leave him standing in an open field. Every turn ends with either the answer or the one question that unblocks it.
        """.trimIndent()

        /** Later sections long enough that the whole persona overflows any reasonable share. */
        val LONG_TAIL = "# Where my playbooks live\n" + (1..40).joinToString("\n") { n ->
            "- Playbook line $n: situational knowledge for case $n is in [[reference/playbooks/case-$n.md]], loaded when it fits."
        }
    }
}
