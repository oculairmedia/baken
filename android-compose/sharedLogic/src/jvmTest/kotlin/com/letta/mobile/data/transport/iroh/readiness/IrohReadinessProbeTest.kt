package com.letta.mobile.data.transport.iroh.readiness

import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class IrohReadinessProbeTest {
    @Test
    fun aBoundEndpointWritesReadyWithItsId() = runBlocking {
        val dir = createTempDirectory("iroh-ready").toFile()
        try {
            val marker = dir.resolve("nested/ready.txt")
            IrohReadinessProbe.report(marker, 30.seconds)

            val text = marker.readText().trim()
            assertTrue(text.startsWith("ready "), text)
            assertEquals(64, text.removePrefix("ready ").length)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun theProbeIsOffWithoutAMarkerPath() {
        assertNull(IrohReadinessProbe.requestedMarker(null))
        assertNull(IrohReadinessProbe.requestedMarker(" "))
    }
}
