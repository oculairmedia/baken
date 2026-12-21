package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.node.IncomingPathHistory
import ca.oculair.baken.data.node.carrier.iroh.LinkPathTimeline
import kotlin.time.TestTimeSource
import kotlin.time.Duration.Companion.seconds
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TelemetryRecorder
import ca.oculair.baken.util.attr
import kotlin.test.Test
import kotlin.test.assertEquals

class IrohDiagnosticsTest {
    @Test
    fun timelineTimesSelectedSegmentsWithoutExposingRemoteAddresses() {
        val clock = TestTimeSource()
        val recorder = TelemetryRecorder()
        val timeline = LinkPathTimeline("IrohNode", clock)
        val direct = path("private-direct", true, false, true, 12, 0)
        val relay = path("private-relay", true, true, false, 80, 2)
        val ipv6 = direct.copy(remoteAddr = "[2001:db8::1]:443")
        Telemetry.installRecorder(recorder).use {
            timeline.observe(listOf(direct))
            clock += 2.seconds
            timeline.observe(listOf(direct))
            clock += 1.seconds
            timeline.observe(listOf(relay))
            clock += 5.seconds
            timeline.observe(listOf(ipv6))
        }
        val rows = recorder.snapshot().asReversed().filter { it.name == "path.timeline" }
        fun column(key: String) = rows.map { it.attrs.getValue(key).toString() }
        assertEquals(listOf("ipv4", "relay", "ipv6"), column("addressType"))
        assertEquals(listOf("0", "3000", "5000"), column("previousDurationMs"))
        assertEquals(listOf("0", "3000", "8000"), column("elapsedMs"))
        assertEquals(1, column("linkNumber").distinct().size)
        assertEquals(false, rows.any { "private" in it.attrs.toString() || "2001:db8" in it.attrs.toString() })
    }

    @Test
    fun hostTracksOnlySelectedKindsThroughUpgradeAndTeardown() = kotlinx.coroutines.test.runTest {
        val history = IncomingPathHistory()
        val relay = path("private-relay", true, true, false, 80, 2)
        val direct = path("private-direct", true, false, true, 12, 3)
        history.onChange(listOf(path("available", false, false, true, 12, 0)))
        history.onChange(listOf(relay))
        history.onChange(listOf(direct))
        history.onChange(listOf(direct))
        history.onChange(emptyList())
        assertEquals(
            mapOf(
                "initialPathKind" attr "relay",
                "lastSelectedPathKind" attr "direct",
                "pathKindChanges" attr 1,
                "pathWatcherAttached" attr true,
            ),
            history.attributes(watching = true).toMap(),
        )
    }

    @Test
    fun endpointBytesNormalizeToLowercaseHex() {
        assertEquals(
            "00010f10ff",
            IrohDiagnostics.endpointIdHex(byteArrayOf(0x00, 0x01, 0x0f, 0x10, -1)),
        )
    }

    @Test
    fun selectedPathKindPrefersSelectedPathAndCountsDirectAndRelay() {
        val summary = IrohDiagnostics.summarizePaths(
            listOf(
                path(id = "relay-1", selected = false, isRelay = true, isIp = false, rttMs = 80, lostPackets = 2),
                path(id = "direct-1", selected = true, isRelay = false, isIp = true, rttMs = 12, lostPackets = 3),
            ),
        )

        assertEquals("direct", summary.selectedKind)
        assertEquals("direct-1", summary.selectedPathId)
        assertEquals(2, summary.pathCount)
        assertEquals(1, summary.relayPathCount)
        assertEquals(1, summary.directPathCount)
        assertEquals(12L, summary.selectedRttMs)
        assertEquals(5L, summary.lostPackets)
    }

    @Test
    fun selectionChangesKeepTheIdentityLocalAndEmitOnlyTheKindAndTrigger() {
        val recorder = TelemetryRecorder()
        val telemetry = IrohSelectedPathTelemetry()
        val direct = path("private-direct", false, false, true, 12, 3)
        val relay = path("private-relay", true, true, false, 80, 2)
        val renamed = path("private-other", true, true, false, 80, 2)
        val moved = computer.iroh.PathSnapshot(
            renamed.id, true, "relay://private-host", false, true, renamed.rttMs, renamed.stats,
        )
        Telemetry.installRecorder(recorder).use {
            telemetry.onConnect(listOf(direct, relay))
            telemetry.onPathsChanged(listOf(relay))
            telemetry.onPathsChanged(listOf(renamed))
            telemetry.onPathsChanged(listOf(moved))
            telemetry.onPathsChanged(listOf(direct))
            telemetry.onPathsChanged(emptyList())
            telemetry.onPathsChanged(emptyList())
            telemetry.onConnect(emptyList())
        }
        val events = recorder.snapshot().asReversed().filter { it.tag == "IrohSupervisor" && it.name == "path.selected" }
        assertEquals(
            listOf("relay", "relay", "relay", "direct", "unknown", "unknown"),
            events.map { it.attrs.getValue("pathKind").toString() },
        )
        for ((index, event) in events.withIndex()) {
            assertEquals(setOf("trigger", "pathKind"), event.attrs.keys)
            val trigger = if (index == 0 || index == events.lastIndex) "connect" else "path_change"
            assertEquals(trigger, event.attrs.getValue("trigger").toString())
        }
    }

    @Test
    fun connectionAndPathUpdatesShareAnIdentifierFreeFieldList() {
        val summary = IrohDiagnostics.summarizePaths(listOf(path("private-id", true, false, true, 15, 3)))
        val attributes = summary.pathTelemetryAttributes().toMap()
        assertEquals(
            setOf("rttMs", "selectedPathKind", "pathCount", "relayPathCount", "directPathCount", "lostPackets", "lostBytes"),
            attributes.keys,
        )
        assertEquals("direct", attributes.getValue("selectedPathKind").toString())
        assertEquals("15", attributes.getValue("rttMs").toString())
        val unexpected = summary.copy(selectedKind = "relay://private-host")
        assertEquals("unknown", unexpected.pathTelemetryAttributes().toMap().getValue("selectedPathKind").toString())
    }

    @Test
    fun recordedCloseReasonsOnlyUseFixedCategories() {
        assertEquals(listOf("closeReason" attr "timeout"), irohCloseAttributes("timed out"))
        assertEquals(listOf("closeReason" attr "closed"), irohCloseAttributes("normal shutdown"))
        assertEquals(listOf("closeReason" attr "reset"), irohCloseAttributes("connection reset by peer"))
        assertEquals(listOf("closeReason" attr "unknown"), irohCloseAttributes("private-host:443 timed out"))
    }

    @Test
    fun pathKindFallsBackToRelayDirectOrUnknownFromRemoteAddress() {
        assertEquals("relay", IrohDiagnostics.pathKind("https://relay.example"))
        assertEquals("relay", IrohDiagnostics.pathKind("derp://region"))
        assertEquals("direct", IrohDiagnostics.pathKind("192.0.2.10:443"))
        assertEquals("unknown", IrohDiagnostics.pathKind("opaque"))
    }

    @Test
    fun closeReasonsRedactSecretsTokensAndKeyPaths() {
        assertEquals("normal shutdown", IrohDiagnostics.closeReason("normal shutdown"))
        assertEquals("<redacted>", IrohDiagnostics.closeReason("invalid bearer token abc"))
        assertEquals("<redacted>", IrohDiagnostics.closeReason("secret key path /home/user/.iroh/key"))
    }

    @Test
    fun frameAttributesExcludeBodySnippets() {
        assertEquals(
            listOf("type" attr "stream_delta", "bytes" attr 42),
            IrohDiagnostics.redactedFrameAttributes("stream_delta", 42),
        )
    }

    private fun path(
        id: String,
        selected: Boolean,
        isRelay: Boolean,
        isIp: Boolean,
        rttMs: Long,
        lostPackets: Long,
    ): computer.iroh.PathSnapshot {
        val stats = computer.iroh.PathStatsRecord(
            rttMs.toULong(),
            10u,
            100u,
            11u,
            110u,
            0u,
            0u,
            lostPackets.toULong(),
            (lostPackets * 100).toULong(),
            1280u,
        )
        return computer.iroh.PathSnapshot(
            id,
            selected,
            if (isRelay) "relay://example" else "127.0.0.1:443",
            isIp,
            isRelay,
            rttMs.toULong(),
            stats,
        )
    }
}
