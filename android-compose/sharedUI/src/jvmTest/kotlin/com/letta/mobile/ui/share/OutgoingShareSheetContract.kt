package com.letta.mobile.ui.share

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The behaviour every [OutgoingShareSheet] must show (see the port's KDoc). An adapter's test
 * extends this with [newSheet] returning a supported sheet whose platform accepts everything,
 * [unsupportedSheet] one whose platform has no share UI, and [shownCount] how many requests reached
 * the platform.
 */
abstract class OutgoingShareSheetContract {
    abstract fun newSheet(): OutgoingShareSheet

    abstract fun unsupportedSheet(): OutgoingShareSheet

    abstract fun shownCount(sheet: OutgoingShareSheet): Int

    @Test
    fun textUrlAndFileAreShown() = runTest {
        val sheet = newSheet()
        assertEquals(OutgoingShareResult.Shown, sheet.share(OutgoingShare(text = "transcript")))
        assertEquals(OutgoingShareResult.Shown, sheet.share(OutgoingShare(url = "https://example.com/invite")))
        assertEquals(OutgoingShareResult.Shown, sheet.share(OutgoingShare(file = OutgoingShareFile("/tmp/a.png", "image/png"))))
        assertEquals(3, shownCount(sheet))
    }

    @Test
    fun nothingToShareIsInvalidAndShowsNothing() = runTest {
        val sheet = newSheet()
        assertEquals(OutgoingShareResult.Invalid, sheet.share(OutgoingShare()))
        assertEquals(OutgoingShareResult.Invalid, sheet.share(OutgoingShare(title = "Share", text = "  ")))
        assertEquals(0, shownCount(sheet))
    }

    @Test
    fun anUnsupportedPlatformSaysSoInsteadOfThrowing() = runTest {
        val sheet = unsupportedSheet()
        assertEquals(false, sheet.isSupported)
        assertEquals(OutgoingShareResult.Unsupported, sheet.share(OutgoingShare(text = "link")))
        assertEquals(0, shownCount(sheet))
    }
}
