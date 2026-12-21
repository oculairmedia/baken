package ca.oculair.baken.performance

import leakcanary.BackgroundThreadHeapAnalyzer
import leakcanary.EventListener
import leakcanary.EventListener.Event
import leakcanary.LeakCanary
import leakcanary.WorkManagerHeapAnalyzer

/**
 * Keep the analysis and its admission gate in the same process lifetime. WorkManager can
 * replay pending analyses after process death, when the in-memory gate would be open again.
 * A handler thread alone would still queue every dump and include live Shark indexes in the next one.
 */
internal class SingleFlightHeapAnalyzer private constructor() : EventListener {
    private var activeId: String? = null
    private var restoreDumpHeap = false

    // Dumps and analysis results arrive on different threads. Never let an old result release a newer dump.
    @Synchronized
    override fun onEvent(event: Event) {
        when (event) {
            is Event.HeapDump -> if (activeId == null) start(event)
            is Event.HeapAnalysisDone<*> -> if (event.uniqueId == activeId) finish()
            else -> Unit
        }
    }

    private fun start(dump: Event.HeapDump) {
        activeId = dump.uniqueId
        restoreDumpHeap = LeakCanary.config.dumpHeap
        runCatching {
            LeakCanary.config = LeakCanary.config.copy(dumpHeap = false)
            BackgroundThreadHeapAnalyzer.onEvent(dump)
        }.onFailure { finish() }.getOrThrow()
    }

    private fun finish() {
        activeId = null
        LeakCanary.config = LeakCanary.config.copy(dumpHeap = restoreDumpHeap)
    }

    companion object {
        fun install() {
            val config = LeakCanary.config
            val gate = SingleFlightHeapAnalyzer()
            LeakCanary.config = config.copy(
                computeRetainedHeapSize = false,
                eventListeners = config.eventListeners.map { listener ->
                    when (listener) {
                        WorkManagerHeapAnalyzer, BackgroundThreadHeapAnalyzer -> gate
                        else -> listener
                    }
                },
            )
        }
    }
}
