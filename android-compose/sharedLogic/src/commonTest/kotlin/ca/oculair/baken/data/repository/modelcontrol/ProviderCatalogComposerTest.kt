package ca.oculair.baken.data.repository.modelcontrol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProviderCatalogComposerTest {
    private val providers = ModelControlWire.providers(ProviderCatalogFixtures.providerList)
    private val models = ModelControlWire.catalog(ProviderCatalogFixtures.modelList)
    private val sections = ProviderCatalogComposer.compose(providers, models)

    private fun section(key: String) = sections.first { it.key == key }

    @Test
    fun connectedSectionsComeFirstLargestFirstThenTheRestByName() {
        assertEquals(listOf("lmstudio", "openai", "anthropic", "amazon-bedrock", "anthropic-oauth"), sections.map { it.key })
    }

    @Test
    fun aConnectedAliasMatchesTheRouteKey() {
        // Models route as `lmstudio/...`; the row is connected under the alias `lc-lmstudio`.
        val lmstudio = section("lmstudio")
        assertEquals("LM Studio (local)", lmstudio.displayName)
        assertTrue(lmstudio.isConnected)
        assertEquals(3, lmstudio.models.size)
    }

    @Test
    fun anExactIdWinsWhenTwoRowsShareAnAlias() {
        // `anthropic` and `anthropic-oauth` both answer to "anthropic"; the row whose id IS the key serves the models.
        assertEquals("anthropic", section("anthropic").provider?.id)
        // The OAuth row stays connectable as its own, model-less section under its own id.
        val oauth = section("anthropic-oauth")
        assertEquals("anthropic-oauth", oauth.provider?.id)
        assertTrue(oauth.models.isEmpty())
    }

    @Test
    fun aProviderWithoutModelsStillGetsASection() {
        val bedrock = section("amazon-bedrock")
        assertNotNull(bedrock.provider)
        assertTrue(bedrock.models.isEmpty())
        assertEquals(false, bedrock.isConnected)
    }

    @Test
    fun alsoViaNamesTheOtherRoutesOfTheSameModel() {
        val viaLmStudio = section("lmstudio").models.first { it.identity == "claude-fable-5-1" }
        assertEquals(listOf("anthropic"), viaLmStudio.alsoVia)
        val viaOpenAi = section("openai").models.single()
        assertEquals(listOf("lmstudio"), viaOpenAi.alsoVia)
        val onlyHere = section("lmstudio").models.first { it.identity == "minimax-m3" }
        assertTrue(onlyHere.alsoVia.isEmpty())
    }

    @Test
    fun countsFollowExposure() {
        val lmstudio = section("lmstudio")
        assertEquals(2, lmstudio.exposedCount)
        assertEquals(1, lmstudio.hiddenCount)
        assertEquals(false, lmstudio.allExposed)
        assertEquals(false, lmstudio.noneExposed)
        assertTrue(section("openai").allExposed)
    }

    @Test
    fun rowsAreSortedByDisplayName() {
        assertEquals(listOf("claude-fable-5-1", "gpt-5.6-sol", "minimax-m3"), section("lmstudio").models.map { it.identity })
    }

    @Test
    fun aRouteNoProviderRowDescribesStillLists() {
        val orphanOnly = ProviderCatalogComposer.compose(emptyList(), models)
        val anthropic = orphanOnly.first { it.key == "anthropic" }
        assertNull(anthropic.provider)
        assertEquals("anthropic", anthropic.displayName)
        assertTrue(anthropic.isConnected, "serving models counts as connected when no row says otherwise")
    }

    /** The rows as the pinned letta-code 0.34.98 lists them: both subscription logins next to the Anthropic key row. */
    private fun accounts(anthropicKey: Boolean = false) = ModelControlWire.providers(
        kotlinx.serialization.json.Json.parseToJsonElement(
            """
            [
              {"id":"anthropic-oauth","display_name":"Anthropic (Claude Pro/Max)","provider_type":"anthropic","provider_name":"anthropic",
               "is_oauth":true,"oauth_provider_id":"anthropic",
               "connected_providers":[{"is_connected":true,"provider_name":"anthropic","provider_type":"anthropic","auth_type":"oauth"}]},
              {"id":"openai-codex-oauth","display_name":"OpenAI (ChatGPT Plus/Pro)",
                "provider_type":"chatgpt_oauth","provider_name":"chatgpt-plus-pro",
               "is_oauth":true,"oauth_provider_id":"openai-codex",
               "connected_providers":[{"is_connected":true,"provider_name":"chatgpt-plus-pro",
                "provider_type":"chatgpt_oauth","auth_type":"oauth"}]},
              {"id":"anthropic","display_name":"Anthropic","provider_type":"anthropic","provider_name":"anthropic","connected_providers":
               ${if (anthropicKey) """[{"is_connected":true,"provider_name":"lc-anthropic",
                "provider_type":"anthropic","auth_type":"api"}]""" else "[]"}}
            ]
            """,
        ),
    )

    private val accountModels = ModelControlWire.catalog(
        kotlinx.serialization.json.Json.parseToJsonElement(
            """
            [
              {"id":"gpt-6.2-sol","handle":"openai-codex/gpt-6.2-sol","label":"GPT-6.2 Sol",
                "selection_handle":"openai-codex/gpt-6.2-sol","exposed":true},
              {"id":"claude-opus-5-5","handle":"anthropic/claude-opus-5-5","label":"Claude Opus 5.5",
                "selection_handle":"anthropic/claude-opus-5-5","exposed":true}
            ]
            """,
        ),
    )

    @Test
    fun aSubscriptionLoginFindsItsModels() {
        val rows = accounts()
        fun served(id: String) = ProviderCatalogComposer.modelsOf(rows.first { it.id == id }, accountModels).map { it.handle.value }
        assertEquals(listOf("openai-codex/gpt-6.2-sol"), served("openai-codex-oauth"))
        assertEquals(listOf("anthropic/claude-opus-5-5"), served("anthropic-oauth"))
        val composed = ProviderCatalogComposer.compose(rows, accountModels).associate { it.provider?.id to it.models.size }
        assertEquals(mapOf<String?, Int>("anthropic-oauth" to 1, "openai-codex-oauth" to 1, "anthropic" to 0), composed)
    }

    @Test
    fun aKeyAndAnAccountOfOneProviderBothOfferItsModels() {
        val rows = accounts(anthropicKey = true)
        for (id in listOf("anthropic", "anthropic-oauth")) {
            assertEquals(1, ProviderCatalogComposer.modelsOf(rows.first { it.id == id }, accountModels).size, id)
        }
    }
}
