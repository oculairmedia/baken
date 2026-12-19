package ca.oculair.baken.channel

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * letta-mobile-j7trt: WorkManager stores each request's worker class name. Scheduling re-applies the
 * periodic heartbeat with UPDATE so a name stored by an older build (before the package rename) is
 * rewritten to the current worker class, instead of being kept, as KEEP would, and failing to load.
 */
class ChannelHeartbeatSchedulerTest {
    private val context = mockk<Context>(relaxed = true)
    private val workManager = mockk<WorkManager>(relaxed = true)

    @Before
    fun bindWorkManager() {
        mockkObject(WorkManager.Companion)
        every { WorkManager.getInstance(any()) } returns workManager
    }

    @After
    fun unbind() {
        unmockkObject(WorkManager.Companion)
    }

    @Test
    fun periodicHeartbeatIsReappliedSoAStoredWorkerClassNameIsRewritten() {
        val periodic = slot<PeriodicWorkRequest>()
        val immediate = slot<OneTimeWorkRequest>()

        ChannelHeartbeatScheduler(context).schedule()

        verify {
            workManager.enqueueUniquePeriodicWork(
                ChannelHeartbeatScheduler.PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                capture(periodic),
            )
            workManager.enqueueUniqueWork(
                ChannelHeartbeatScheduler.IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                capture(immediate),
            )
        }
        assertEquals(ChannelHeartbeatWorker::class.java.name, periodic.captured.workSpec.workerClassName)
        assertEquals(ChannelHeartbeatWorker::class.java.name, immediate.captured.workSpec.workerClassName)
    }
}
