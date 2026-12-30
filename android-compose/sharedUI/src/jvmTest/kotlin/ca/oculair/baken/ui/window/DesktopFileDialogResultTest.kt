package ca.oculair.baken.ui.window

import io.github.vinceglb.filekit.dialogs.FileKitPickerException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
