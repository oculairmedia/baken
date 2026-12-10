package com.letta.mobile.data.voice.backend.registry

import com.letta.mobile.data.voice.backend.port.BackendName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Backends are chosen by name from configuration; the default is the PersonaPlex adapter this host always used. */
class VoiceBackendConfigTest {
    private fun config(vararg env: Pair<String, String>) = VoiceBackendConfig.from(mapOf(*env)::get)

    @Test
    fun aHostWithNoVoiceConfigurationHasNoLiveVoice() {
        assertNull(config())
    }

    @Test
    fun theLegacyUrlStillPointsTheDefaultBackend() {
        val active = config("LETTA_VOICE_LIVE_URL" to "ws://127.0.0.1:8999/v1/realtime")!!.active()!!
        assertEquals(BackendName("personaplex"), active.backend)
        assertEquals(BackendKind.LEGACY_REALTIME, active.kind)
        assertEquals("ws://127.0.0.1:8999/v1/realtime", active.endpoint)
    }

    @Test
    fun selectingByNameSwapsTheBackendWithNoCodeChange() {
        val backends = """[{"name":"amphionlive","endpoint":"ws://127.0.0.1:9100/voice-backend/v1","contract_version":1}]"""
        val config = config("BAKEN_VOICE_BACKEND" to "amphionlive", "BAKEN_VOICE_BACKENDS" to backends)!!
        assertEquals(BackendKind.CONTRACT, config.active()!!.kind)
        assertEquals(setOf("personaplex", "amphionlive"), config.backends.map { it.name }.toSet())
    }

    @Test
    fun anUnconfiguredSelectionAndAnUnusableEntryAreRefused() {
        assertNull(config("BAKEN_VOICE_BACKEND" to "nope"))
        val remote = """[{"name":"cloud","endpoint":"ws://203.0.113.9:1/x"}]"""
        assertNull(config("BAKEN_VOICE_BACKEND" to "cloud", "BAKEN_VOICE_BACKENDS" to remote))
        val future = """[{"name":"next","endpoint":"ws://127.0.0.1:1/x","contract_version":2}]"""
        assertNull(config("BAKEN_VOICE_BACKEND" to "next", "BAKEN_VOICE_BACKENDS" to future))
        assertNull(config("BAKEN_VOICE_BACKEND" to "personaplex", "BAKEN_VOICE_BACKENDS" to "not json"))
        val unknownKind = """[{"name":"odd","endpoint":"ws://127.0.0.1:1/x","kind":"quantum"}]"""
        assertNull(config("BAKEN_VOICE_BACKEND" to "odd", "BAKEN_VOICE_BACKENDS" to unknownKind))
    }

    @Test
    fun aConfiguredEntryReplacesTheBuiltInOneOfTheSameName() {
        val replaced = """[{"name":"personaplex","endpoint":"ws://127.0.0.1:9000/voice-backend/v1"}]"""
        val config = config("BAKEN_VOICE_BACKEND" to "personaplex", "BAKEN_VOICE_BACKENDS" to replaced)!!
        assertEquals(BackendKind.CONTRACT, config.active()!!.kind)
        assertTrue(config.backends.size == 1)
    }
}
