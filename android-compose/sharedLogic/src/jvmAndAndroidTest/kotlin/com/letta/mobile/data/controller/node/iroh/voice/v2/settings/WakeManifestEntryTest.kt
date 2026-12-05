package com.letta.mobile.data.controller.node.iroh.voice.v2.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WakeManifestEntryTest {
    private val entry = WakeManifestEntry(
        phrase = "alba",
        display = "Alba",
        file = "private-model.onnx",
        size = 42,
        sha256 = "a".repeat(64),
        defaultSensitivity = 0.5f,
        licence = "MIT",
    )

    @Test
    fun mapsPublicMetadata() {
        val wire = assertNotNull(entry.toWire())
        assertEquals("alba", wire.modelId.value)
        assertEquals(42L, wire.sizeBytes)
        assertEquals("MIT", wire.licence)
    }

    @Test
    fun rejectsInvalidModelIdAndMissingRequiredMetadata() {
        assertNull(entry.copy(phrase = "bad id").toWire())
        assertNull(entry.copy(licence = null).toWire())
        assertNull(entry.copy(defaultSensitivity = null).toWire())
    }
}
