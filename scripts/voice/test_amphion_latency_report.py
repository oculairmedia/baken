"""The latency report reads the wrapper log's real line shapes and attributes only what the lines carry."""

import io
import contextlib
import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

import amphion_latency_report as report

# A call with every telemetry line this report knows: the anchor makes its plugin stages
# comparable with its host ones. Plugin offset: atMs 310 - tMs 300 = 10.
FULLY_INSTRUMENTED = [
    "[INFO] Telemetry/VoiceLive: live.seed callId=call-a turnId=null state=absent seedChars=null",
    "[INFO] Telemetry/VoiceLive: live.attached callId=call-a ageMs=120",
    "[INFO] Telemetry/VoiceLiveRoutes: live.context.prepared callId=call-a revision=r1 digest=d1 tokens=1000 named=true summary=true prepareMs=45",
    "[INFO] Telemetry/VoiceBackend: live.clock backend=amphionlive callId=call-a event=session.ready atMs=310 tMs=300",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-a stage=reply_started tMs=2500 itemId=item-a1",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-a stage=first_audio_out tMs=3100 itemId=item-a1",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-a stage=speech_start tMs=4000 itemId=item-u1",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-a stage=speech_end tMs=5000 itemId=item-u1",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-a stage=final_transcript tMs=5700 itemId=item-u1",
    "[INFO] Telemetry/VoiceLive: live.firstResponse callId=call-a seeded=false atMs=6100 itemId=item-u1",
    "[INFO] Telemetry/VoiceLive: live.jevGate callId=call-a outcome=delegate latencyMs=200 needsLookup=0.9 needsAgent=0.1",
    "[INFO] Telemetry/VoiceLive: live.delegation callId=call-a toolCallId=host_1 origin=host phase=started atMs=6200",
    "[INFO] Telemetry/VoiceLive: live.delegation callId=call-a toolCallId=host_1 origin=host phase=done outcome=ready latencyMs=4000 atMs=10200",
    "[INFO] Telemetry/VoiceLive: live.greetingSuppressed callId=call-a droppedFrames=115",
]

# A seeded call exactly as the logs look today: no anchor line, seedSent only.
SEEDED_TODAY = [
    "[INFO] Telemetry/VoiceLive: live.seed callId=call-b turnId=voice-1 state=accepted seedChars=40",
    "[INFO] Telemetry/VoiceLiveRoutes: live.context.prepared callId=call-b revision=r2 digest=d2 tokens=900 named=true summary=true",
    "[INFO] Telemetry/VoiceLive: live.seedSent callId=call-b atMs=50 seedChars=40",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-b stage=reply_started tMs=2000 itemId=item-a1",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-b stage=first_audio_out tMs=2600 itemId=item-a1",
    "[INFO] Telemetry/VoiceLive: live.firstResponse callId=call-b seeded=true atMs=2100",
]

# An unseeded call exactly as the logs look today: stages on the plugin clock, firstResponse
# on the host clock, and nothing that relates the two.
UNSEEDED_TODAY = [
    "[INFO] Telemetry/VoiceLive: live.seed callId=call-c turnId=null state=absent seedChars=null",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-c stage=speech_start tMs=3000 itemId=item-u1",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-c stage=speech_end tMs=4000 itemId=item-u1",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-c stage=final_transcript tMs=4700 itemId=item-u1",
    "[INFO] Telemetry/VoiceLive: live.firstResponse callId=call-c seeded=false atMs=9000",
    "[INFO] Telemetry/VoiceLive: live.jevGate callId=call-c outcome=delegate latencyMs=150 needsLookup=0.8 needsAgent=0.1",
]

NOISE = [
    "[INFO] Telemetry/SubagentPush: published conversationId=local-conv-x entries=2 delivered=3",
    "[INFO] Telemetry/VoiceLive: live.seed state=unknown_turn turnId=voice-404",
    "[INFO] Telemetry/VoiceLive: live.journal callId=call-a lines=4 state=filed",
    "not telemetry at all",
]

ALL_LINES = FULLY_INSTRUMENTED + SEEDED_TODAY + UNSEEDED_TODAY + NOISE


class ParseTest(unittest.TestCase):
    def setUp(self) -> None:
        self.calls = {call.call_id: call for call in report.parse_log(ALL_LINES)}

    def testThreeCallsAreParsedAndNoiseIsSkipped(self) -> None:
        self.assertEqual({"call-a", "call-b", "call-c"}, set(self.calls))
        self.assertEqual("amphionlive", self.calls["call-a"].backend)

    def testStagesKeepTheFirstStampPerStage(self) -> None:
        lines = list(UNSEEDED_TODAY)
        lines.append("[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-c stage=final_transcript tMs=9500 itemId=item-u2")
        call = {c.call_id: c for c in report.parse_log(lines)}["call-c"]
        self.assertEqual({"speech_start": 3000, "speech_end": 4000, "final_transcript": 4700}, call.stages)

    def testTheClockAnchorPutsPluginStagesOnTheHostClock(self) -> None:
        call = self.calls["call-a"]
        self.assertEqual(10, call.plugin_offset_ms())
        self.assertEqual(5710, call.host_ms_of(5700))

    def testASeededCallFallsBackToSeedSentAsItsAnchor(self) -> None:
        call = self.calls["call-b"]
        self.assertEqual(50, call.plugin_offset_ms())
        self.assertEqual(2050, call.host_ms_of(2000))

    def testACallWithoutAnAnchorCannotPlaceItsStagesOnTheHostClock(self) -> None:
        self.assertIsNone(self.calls["call-c"].plugin_offset_ms())
        self.assertIsNone(self.calls["call-c"].host_ms_of(4700))

    def testDelegationRowsMergeIntoOneDelegationById(self) -> None:
        delegation = self.calls["call-a"].delegations
        self.assertEqual(1, len(delegation))
        self.assertEqual(("host_1", "host", 6200, "ready", 4000), (
            delegation[0].tool_call_id, delegation[0].origin, delegation[0].started_at_ms,
            delegation[0].outcome, delegation[0].latency_ms,
        ))


SEEDED_NO_SEED_LINE = [
    # The excerpt starts after live.seed: the seed line is gone, firstResponse still says seeded=true.
    "[INFO] Telemetry/VoiceLive: live.seedSent callId=call-d atMs=40 seedChars=30",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-d stage=reply_started tMs=1500 itemId=item-a1",
    "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-d stage=first_audio_out tMs=2300 itemId=item-a1",
    "[INFO] Telemetry/VoiceLive: live.firstResponse callId=call-d seeded=true atMs=1600",
]


class FindingsTest(unittest.TestCase):
    def one(self, lines: list[str]) -> "report.Call":
        return report.parse_log(lines)[0]

    def testASeededFlagOnFirstResponseSurvivesAMissingSeedLine(self) -> None:
        call = self.one(["[INFO] Telemetry/VoiceLive: live.firstResponse callId=call-e seeded=true atMs=900"])
        self.assertTrue(call.seeded)

    def testASeedSentLineInfersSeededWhenTheSeedLineIsMissing(self) -> None:
        self.assertTrue(self.one(SEEDED_NO_SEED_LINE).seeded)
        self.assertIn("call-d  seeded", report.report(report.parse_log(SEEDED_NO_SEED_LINE)))

    def testAnExplicitUnseededFlagAndNoSeedEvidenceStaysUnseeded(self) -> None:
        call = self.one(UNSEEDED_TODAY)
        self.assertFalse(call.seeded)

    def testOnlyVoiceTelemetryFamiliesCreateCalls(self) -> None:
        lines = [
            "[INFO] Telemetry/TimelineToolReturn: inbound.truncated callId=tool-1 chars=90000",
            "[INFO] Telemetry/VoiceHost: request.answered callId=call-x method=voice.setup.get",
            "[INFO] Telemetry/VoiceTurn: reply callId=call-y",
        ]
        self.assertEqual([], report.parse_log(lines))
        self.assertEqual(["call-b"], [c.call_id for c in report.parse_log(lines + SEEDED_TODAY)])

    def testAStageDeltaAcrossTwoItemsIsUnattributableNotComputed(self) -> None:
        lines = [
            "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-n stage=speech_start tMs=1000 itemId=item-noise",
            "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-n stage=first_partial tMs=9000 itemId=item-u2",
            "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-n stage=speech_end tMs=9800 itemId=item-u2",
        ]
        call = self.one(lines)
        self.assertIsNone(call.delta("speech_start", "first_partial"))
        self.assertIsNone(call.delta("speech_start", "speech_end"))
        self.assertEqual(800, call.delta("first_partial", "speech_end"))
        text = report.report([call])
        self.assertIn("utterance unattributable (stages on different items)", text)
        self.assertIn("stage intervals for 1 calls", text)
        self.assertIn("- (n=0, never logged)", next(l for l in text.splitlines() if l.strip().startswith("user: first partial")))

    def testCrossClockIntervalsAreLabelledEstimatesWithTheirUncertainty(self) -> None:
        text = report.report(report.parse_log(FULLY_INSTRUMENTED))
        self.assertIn("(estimate, anchor=live.clock", text)
        self.assertIn("the offset is an estimate: atMs is when the host collected the event", text)
        self.assertIn("cross-clock intervals for 1 calls are ESTIMATES, not measurements", text)
        self.assertIn("transport and collection delay is folded in", text)

    def testFirstResponseIsNeverCalledUsefulWordsAndAudioIsReportedSeparately(self) -> None:
        text = report.report(report.parse_log(SEEDED_NO_SEED_LINE + FULLY_INSTRUMENTED))
        self.assertNotIn("useful words", text)
        self.assertIn("open->first visible response marker 1560ms", text)
        self.assertIn("open->first audio 2300ms (plugin clock from session.open; separate from the marker)", text)

    def testNoFirstAudioLatencyWhenAudioIsOnADifferentItemThanTheFirstToken(self) -> None:
        lines = [l.replace("itemId=item-a1", "itemId=item-a2") if "first_audio_out" in l else l for l in SEEDED_NO_SEED_LINE]
        self.assertIsNone(self.one(lines).first_audio_after_seed_ms())


class PercentileTest(unittest.TestCase):
    def testLinearInterpolationBetweenTheTwoSamples(self) -> None:
        self.assertEqual(7550, report.percentile([6100, 9000], 0.5))
        self.assertEqual(8710, report.percentile([6100, 9000], 0.9))

    def testSingleAndEmptyBuckets(self) -> None:
        self.assertEqual(120, report.percentile([120], 0.9))
        self.assertIsNone(report.percentile([], 0.5))


class ReportTest(unittest.TestCase):
    def setUp(self) -> None:
        self.calls = report.parse_log(ALL_LINES)
        self.text = report.report(self.calls)

    def testTheHeaderSplitsSeededFromUnseededCalls(self) -> None:
        self.assertIn("3 calls (1 seeded, 2 unseeded), backend(s): amphionlive", self.text)

    def testAnAnchoredCallShowsUserFinishedToTheFirstVisibleResponseMarkerAsAnEstimate(self) -> None:
        self.assertIn("first logged final(host 5710, est.) -> first visible response marker ~390ms", self.text)
        self.assertIn("not tied to the answered turn", self.text)

    def testASeededCallTimesTheReplyToItsSeedNotTheUsersLine(self) -> None:
        self.assertIn("open->first visible response marker 2050ms (the reply to the seed)", self.text)

    def testAggregatesCarryTheComputedMediansAndCounts(self) -> None:
        def row(name: str) -> str:
            return next(line for line in self.text.splitlines() if line.strip().startswith(name))

        self.assertIn("120 / 120 / 1", row("connect: live.start -> attach (live.attached ageMs)"))
        self.assertIn("310 / 310 / 1", row("connect: attach -> first plugin stamp (live.clock atMs)"))
        self.assertIn("300 / 300 / 1", row("connect: plugin setup (live.clock tMs, session.ready)"))
        self.assertIn("45 / 45 / 1", row("context: preparation duration (live.context.prepared prepareMs)"))
        self.assertIn("50 / 50 / 1", row("seed sent: attach -> session.open written (seedSent atMs)"))
        self.assertIn("1000 / 1000 / 2", row("user: utterance (speech_start -> speech_end)"))
        self.assertIn("700 / 700 / 2", row("user: asr finalize (speech_end -> final_transcript)"))
        self.assertIn("- (n=0, never logged)", row("user: first partial (speech_start -> first_partial)"))
        self.assertIn("600 / 600 / 2", row("reply: first token -> first audio (reply_started -> first_audio_out)"))
        self.assertIn("2000 / 2000 / 1", row("reply: model ttfb for the opening (seedSent -> reply_started)"))
        self.assertIn("2050 / 2050 / 1", row("seeded: open -> first visible response marker (seedSent -> firstResponse)"))
        self.assertIn("390 / 390 / 1", row("unseeded: first logged final -> first visible response marker, ESTIMATE (may span unrelated turns)"))
        self.assertIn("(1 of 2 unseeded calls anchored)", self.text)
        self.assertIn("7550 / 8710 / 2", row("unseeded: attach -> first visible response marker (firstResponse atMs)"))
        self.assertIn("175 / 195 / 2", row("jevGate per judged line (latencyMs)"))
        self.assertIn("4000 / 4000 / 1", row("delegation: started -> result (host)"))

    def testTheUnattributableSectionNamesTheMissingLines(self) -> None:
        self.assertIn("first logged final -> first visible response marker for 1 unseeded calls", self.text)
        self.assertIn("which user turn a visible response answers", self.text)
        self.assertIn("live.clock backend=<b> callId=<c> event=session.ready atMs=<host> tMs=<plugin>", self.text)
        self.assertIn("live.start -> attach for 2 calls", self.text)
        self.assertIn("context preparation duration for 1 calls", self.text)
        self.assertIn("delegated-line time for 1 calls", self.text)
        self.assertIn("live.delegation callId=<c> toolCallId=<id> origin=<host|model>", self.text)

    def testAResponseMeasuredFromAnUnrelatedNoiseFinalIsFlagged(self) -> None:
        lines = [
            "[INFO] Telemetry/VoiceBackend: live.stage backend=amphionlive callId=call-n stage=final_transcript tMs=1000 itemId=item-noise",
            "[INFO] Telemetry/VoiceLive: live.firstResponse callId=call-n seeded=false atMs=9500 itemId=item-u2",
        ]
        call = next(c for c in report.parse_log(lines) if c.call_id == "call-n")
        self.assertTrue(call.has_final_transcript(), "a response answering another item is not attributed to the noise final")
        self.assertIn("which user turn a visible response answers, for 1 calls", report.report(report.parse_log(lines)))

    def testAFullyLoggedLogHasNothingUnattributable(self) -> None:
        calls = report.parse_log(FULLY_INSTRUMENTED)
        text = report.report(calls)
        self.assertIn("none: every segment in scope is attributed", text)


class MainTest(unittest.TestCase):
    def testMainReadsALogPathAndPrintsTheReport(self) -> None:
        with tempfile.NamedTemporaryFile("w", suffix=".log", delete=False) as handle:
            handle.write("\n".join(ALL_LINES))
            path = handle.name
        self.addCleanup(os.unlink, path)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = report.main(["--log", path])
        self.assertEqual(0, code)
        self.assertIn("3 calls (1 seeded, 2 unseeded)", out.getvalue())

    def testMainRefusesALogThatDoesNotExist(self) -> None:
        with contextlib.redirect_stdout(io.StringIO()):
            code = report.main(["--log", "/nonexistent/voice.log"])
        self.assertEqual(2, code)

    def testMainRefusesALogWithoutVoiceCalls(self) -> None:
        with tempfile.NamedTemporaryFile("w", suffix=".log", delete=False) as handle:
            handle.write("nothing here\n")
            path = handle.name
        self.addCleanup(os.unlink, path)
        with contextlib.redirect_stdout(io.StringIO()):
            code = report.main(["--log", path])
        self.assertEqual(1, code)


if __name__ == "__main__":
    unittest.main()
