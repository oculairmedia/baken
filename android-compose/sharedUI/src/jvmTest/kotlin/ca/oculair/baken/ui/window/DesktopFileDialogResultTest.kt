package ca.oculair.baken.ui.window

import io.github.vinceglb.filekit.dialogs.FileKitPickerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DesktopFileDialogResultTest {
    @Test
    fun reportsFailureButNotCancellationOrSelection() = runTest {
        var failures = 0
        val report: () -> Unit = { failures++ }
        assertEquals("image", fileDialogResult(report) { "image" })
        assertNull(fileDialogResult<String>(report) { null })
        assertEquals(0, failures)
        assertNull(fileDialogResult<String>(report) { throw FileKitPickerException("Unavailable") })
        assertEquals(1, failures)
    }

    @Test
    fun reportsPlatformFailures() = runTest {
        var failures = 0
        for (failure in listOf(IllegalArgumentException("Wayland parent"), IllegalStateException("No portal"))) {
            assertNull(fileDialogResult<String>({ failures++ }) { throw failure })
        }
        assertEquals(2, failures)
    }

    @Test
    fun propagatesCancellationAndErrors() = runTest {
        var failures = 0
        assertFailsWith<CancellationException> { fileDialogResult<Unit>({ failures++ }) { throw CancellationException() } }
        assertFailsWith<AssertionError> { fileDialogResult<Unit>({ failures++ }) { throw AssertionError() } }
        assertEquals(0, failures)
    }
}
