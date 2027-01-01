package ca.oculair.baken.macrobenchmark

import android.content.Intent
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMacrobenchmarkApi
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.Metric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.TraceMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.benchmark.traceprocessor.TraceProcessor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import java.util.UUID

/** Opt-in measurements against a dedicated seeded host. See :macrobenchmark/README.md. */
@OptIn(ExperimentalMetricApi::class, ExperimentalMacrobenchmarkApi::class)
@RunWith(AndroidJUnit4::class)
class InteractiveLatencyBenchmark {
    @get:Rule
    val benchmark = MacrobenchmarkRule()

    @get:Rule
    val trace: TestRule = InteractiveTraceRule()

    @Test
    fun configuredColdStartup() = configuredStartup(StartupMode.COLD)

    @Test
    fun configuredWarmStartup() = configuredStartup(StartupMode.WARM)

    @Test
    fun textSendAndStream() = send(SendScenario.Text)

    @Test
    fun imageSendAndStream() = send(SendScenario.Image)

    @Test
    fun sendWithApproval() = send(SendScenario.Approval)

    private fun configuredStartup(mode: StartupMode) {
        val marker = benchmarkArgument("shellMarker")
        benchmark.measureRepeated(
            packageName = interactiveTargetPackage(),
            metrics = listOf(StartupTimingMetric(), ConfiguredContentMetric()),
            iterations = interactiveIterations(),
            startupMode = mode,
            compilationMode = CompilationMode.Partial(),
            setupBlock = { pressHome() },
        ) {
            startActivityAndWait(Intent().setClassName(interactiveTargetPackage(), MAIN_ACTIVITY))
            device.await(By.text(marker), "configured shell fixture")
        }
    }

    private fun send(scenario: SendScenario) {
        var prompt = ""
        benchmark.measureRepeated(
            packageName = interactiveTargetPackage(),
            metrics = listOf(SendStagesMetric { prompt.substringAfterLast('-') }, FrameTimingMetric()),
            iterations = interactiveIterations(),
            compilationMode = CompilationMode.Partial(),
            setupBlock = {
                val editor = launchSeededConversation(
                    targetPackage = interactiveTargetPackage(),
                    marker = if (prompt.isEmpty()) benchmarkArgument("conversationMarker") else "Perf finished $prompt",
                )
                check(!device.hasObject(By.desc("Stop"))) { "Use an idle, dedicated fixture conversation" }
                editor.click()
                prompt = "baken-perf-${scenario.wireName}-${UUID.randomUUID().toString().take(8)}"
                editor.text = prompt
                if (scenario == SendScenario.Image) attachFixtureImage()
                device.await(By.desc("Send message"), "enabled composer")
            },
        ) {
            device.await(By.desc("Send message"), "send action").click()
            device.await(By.text(prompt), "new user bubble")
            device.await(By.textContains("Perf reply $prompt"), "first scripted reply")
            if (scenario == SendScenario.Approval) {
                device.await(By.text(benchmarkArgument("approveLabel")), "tool approval").click()
            }
            device.await(By.textContains("Perf finished $prompt"), "scripted reply terminal text")
            check(device.wait(Until.gone(By.desc("Stop")), WAIT_MS)) { "Scripted turn did not settle" }
        }
    }

    private fun MacrobenchmarkScope.attachFixtureImage() {
        device.await(By.desc(benchmarkArgument("attachmentMenuLabel")), "attachment menu").click()
        device.await(By.text(benchmarkArgument("attachImageLabel")), "image picker action").click()
        device.await(By.desc(benchmarkArgument("fixtureImageDescription")), "fixed fixture image").click()
        device.await(By.desc(benchmarkArgument("removeAttachmentLabel")), "staged attachment")
    }

    private enum class SendScenario(val wireName: String) { Text("text"), Image("image"), Approval("approval") }

    private class SendStagesMetric(private val fixtureId: () -> String) : TraceMetric() {
        override fun getMeasurements(
            captureInfo: Metric.CaptureInfo,
            traceSession: TraceProcessor.Session,
        ): List<Metric.Measurement> {
            val id = fixtureId()
            val echo = "InteractiveSend/echoDrawn.$id"
            val accepted = "InteractiveSend/acknowledged"
            val reply = "InteractiveSend/replyDrawn.$id"
            val submitted = "InteractiveSend/submitted"
            val slices = traceSession.querySlices(submitted, echo, accepted, reply, packageName = captureInfo.targetPackageName)
            val start = checkNotNull(slices.singleOrNull { it.name == submitted }) {
                "Expected exactly one composer submit in this iteration"
            }.ts
            val stages = listOf("sendEchoDrawMs" to echo, "sendRemoteAcceptanceMs" to accepted, "sendFirstReplyDrawMs" to reply)
            return stages.map { (metric, section) ->
                val matching = slices.filter { it.name == section && it.ts >= start }
                val end = checkNotNull(if (section == accepted) matching.singleOrNull() else matching.minByOrNull { it.ts }) {
                    "Missing or ambiguous $section. Verify isolation, reduced motion, and correlated input_accepted."
                }.ts
                Metric.Measurement(metric, (end - start) / NANOS_PER_MILLI)
            }
        }
    }

    /** The shell also reports fully drawn on a ten-second timeout. Never accept that as usable. */
    private class ConfiguredContentMetric : TraceMetric() {
        override fun getMeasurements(
            captureInfo: Metric.CaptureInfo,
            traceSession: TraceProcessor.Session,
        ): List<Metric.Measurement> {
            val ready = traceSession.querySlices(
                "FirstUsable/Content", "FirstUsable/Timeout", packageName = captureInfo.targetPackageName,
            )
            check(ready.singleOrNull()?.name == "FirstUsable/Content") {
                "The configured shell must report usable content once, without a timeout"
            }
            return emptyList()
        }
    }
}

private fun UiDevice.await(selector: BySelector, stage: String) =
    checkNotNull(wait(Until.findObject(selector), WAIT_MS)) { "Missing $stage after ${WAIT_MS / 1_000}s" }

internal fun interactiveTargetPackage(): String =
    InstrumentationArguments.optional("targetPackage") ?: "ca.oculair.baken.benchmark"

internal fun interactiveIterations(): Int {
    val iterations = InstrumentationArguments.optional("iterations")?.toInt() ?: 30
    require(iterations >= 1) { "iterations must be positive" }
    return iterations
}

/** Restores the prior device tracing setting even after a failing or incomplete sample. */
internal class InteractiveTraceRule : TestRule {
    override fun apply(base: Statement, description: org.junit.runner.Description): Statement = object : Statement() {
        override fun evaluate() {
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            val property = "log.tag.LettaTimelineOpenTrace"
            val previous = device.executeShellCommand("getprop $property").trim()
            try {
                device.executeShellCommand("setprop $property VERBOSE")
                base.evaluate()
            } finally {
                // getprop is a device property, but quote the empty case and any shell metacharacters.
                device.executeShellCommand("setprop $property '${previous.replace("'", "'\\''")}'")
            }
        }
    }
}

internal const val MAIN_ACTIVITY = "ca.oculair.baken.MainActivity"
private const val WAIT_MS = 30_000L
private const val NANOS_PER_MILLI = 1_000_000.0
