package ca.oculair.baken.performance

import android.app.Application
import android.content.Intent
import android.os.StrictMode
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import leakcanary.BackgroundThreadHeapAnalyzer
import leakcanary.EventListener.Event
import leakcanary.LeakCanary
import leakcanary.WorkManagerHeapAnalyzer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import shark.HeapAnalysisException
import shark.HeapAnalysisFailure
import shark.HeapAnalysisSuccess

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@Tag("integration")
class LeakCanarySingleFlightTest {
    private val original = LeakCanary.config
    private val observers = original.eventListeners - WorkManagerHeapAnalyzer
    private val requests = mutableListOf<String>()
    private val file = File("synthetic.hprof")

    @Before
    fun install() {
        // Stop at the analyzer boundary: count submissions without starting Shark or reading a dump.
        mockkObject(WorkManagerHeapAnalyzer, BackgroundThreadHeapAnalyzer)
        every { WorkManagerHeapAnalyzer.onEvent(any<Event.HeapDump>()) } answers {
            requests.add(firstArg<Event>().uniqueId)
        }
        every { BackgroundThreadHeapAnalyzer.onEvent(any<Event.HeapDump>()) } answers {
            requests.add(firstArg<Event>().uniqueId)
        }
    }

    @After
    fun reset() {
        StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
        LeakCanary.config = original
        unmockkObject(WorkManagerHeapAnalyzer, BackgroundThreadHeapAnalyzer)
    }

    @Test
    fun burstWhileAnalysisIsPendingStartsOnlyOneAnalysis() {
        DebugPerformanceMonitor.install(ApplicationProvider.getApplicationContext())
        repeat(20) { dump(it.toString()) }
        assertEquals(1, requests.size)
        assertEquals("0", requests.single())
        assertFalse(LeakCanary.config.computeRetainedHeapSize)
        assertEquals(observers, LeakCanary.config.eventListeners.filter { it in observers })
    }

    @Test
    fun autoDumpsPauseUntilMatchingSuccessAndResumeAfterFailureToo() {
        SingleFlightHeapAnalyzer.install()
        dump("first")
        assertFalse(LeakCanary.config.dumpHeap)
        dispatch(failure("unrelated"))
        assertFalse(LeakCanary.config.dumpHeap)
        val success = HeapAnalysisSuccess(file, 0L, 0L, 0L, emptyMap(), emptyList(), emptyList(), emptyList())
        dispatch(Event.HeapAnalysisDone.HeapAnalysisSucceeded("first", success, emptySet(), Intent()))
        assertTrue(LeakCanary.config.dumpHeap)
        dump("second")
        assertFalse(LeakCanary.config.dumpHeap)
        dispatch(failure("second"))
        assertTrue(LeakCanary.config.dumpHeap)
        dump("third")
        assertEquals(listOf("first", "second", "third"), requests)
    }

    @Test
    fun failedSubmissionReleasesGateAndPriorOptOutSurvivesCompletion() {
        SingleFlightHeapAnalyzer.install()
        every { BackgroundThreadHeapAnalyzer.onEvent(match { it.uniqueId == "rejected" }) } throws
            IllegalStateException("submission rejected")
        val rejected = runCatching { dump("rejected") }
        assertTrue(rejected.exceptionOrNull() is IllegalStateException)
        assertTrue(LeakCanary.config.dumpHeap)
        LeakCanary.config = LeakCanary.config.copy(dumpHeap = false)
        dump("manual")
        dispatch(failure("manual"))
        assertFalse(LeakCanary.config.dumpHeap)
        assertEquals(listOf("manual"), requests)
    }

    private fun dump(id: String) = dispatch(Event.HeapDump(id, file, 0L, "synthetic"))

    private fun failure(id: String): Event {
        val failure = HeapAnalysisFailure(file, 0L, 0L, 0L, HeapAnalysisException(IllegalStateException("analysis failed")))
        return Event.HeapAnalysisDone.HeapAnalysisFailed(id, failure, Intent())
    }

    private fun dispatch(event: Event) {
        (LeakCanary.config.eventListeners - observers.toSet()).forEach { it.onEvent(event) }
    }
}
