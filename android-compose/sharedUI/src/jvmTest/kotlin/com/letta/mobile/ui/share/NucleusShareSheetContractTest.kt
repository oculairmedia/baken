package com.letta.mobile.ui.share

import com.letta.mobile.ui.text.TextClipboard
import dev.nucleusframework.share.ShareError
import dev.nucleusframework.share.ShareException
import dev.nucleusframework.share.ShareItem
import dev.nucleusframework.share.ShareRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The Nucleus adapter against the shared contract, over a recording presenter in place of the native
 * sheet, plus its translation: requests built from our shares and Nucleus errors mapped to results.
 */
class NucleusShareSheetContractTest : OutgoingShareSheetContract() {
    private val shown = mutableMapOf<OutgoingShareSheet, MutableList<ShareRequest>>()

    override fun newSheet(): OutgoingShareSheet = recording(supported = true)

    override fun unsupportedSheet(): OutgoingShareSheet = recording(supported = false)

    override fun shownCount(sheet: OutgoingShareSheet): Int = shown.getValue(sheet).size

    private fun recording(supported: Boolean, failWith: ShareError? = null): NucleusShareSheet {
        val requests = mutableListOf<ShareRequest>()
        val sheet = NucleusShareSheet(supported = { supported }) { request ->
            failWith?.let { throw ShareException(it, "scripted") }
            requests += request
        }
        shown[sheet] = requests
        return sheet
    }

    @Test
    fun titleSubjectTextAndFileReachTheRequest() = runTest {
        val sheet = newSheet()
        sheet.share(
            OutgoingShare(
                title = "Share transcript",
                subject = "chat.md",
                text = "# Chat",
                file = OutgoingShareFile("content://app.provider/a.png", "image/png"),
            ),
        )
        val request = shown.getValue(sheet).single()
        assertEquals("Share transcript", request.title)
        assertEquals("chat.md", request.subject)
        assertEquals(listOf(ShareItem.Text("# Chat"), ShareItem.FileUri("content://app.provider/a.png", "image/png")), request.items)
    }

    @Test
    fun localPathsShareAsFilesAndUrisAsFileUris() {
        val windows = NucleusShareSheet.requestOf(OutgoingShare(file = OutgoingShareFile("C:\\tmp\\a.png", "image/png")))
        assertEquals(listOf(ShareItem.File("C:\\tmp\\a.png", "image/png")), windows?.items)
        val posix = NucleusShareSheet.requestOf(OutgoingShare(file = OutgoingShareFile("/tmp/a.png", "image/png")))
        assertEquals(listOf(ShareItem.File("/tmp/a.png", "image/png")), posix?.items)
        val uri = NucleusShareSheet.requestOf(OutgoingShare(file = OutgoingShareFile("file:///tmp/a.png", "image/png")))
        assertEquals(listOf(ShareItem.FileUri("file:///tmp/a.png", "image/png")), uri?.items)
        assertNull(NucleusShareSheet.requestOf(OutgoingShare(url = " ")))
    }

    @Test
    fun nucleusErrorsBecomeResults() = runTest {
        val expected = mapOf(
            ShareError.NoHandler to OutgoingShareResult.NoHandler,
            ShareError.Unsupported to OutgoingShareResult.Unsupported,
            ShareError.UnsupportedItem to OutgoingShareResult.Unsupported,
            ShareError.NoWindow to OutgoingShareResult.Unsupported,
            ShareError.InvalidItem to OutgoingShareResult.Invalid,
            ShareError.Empty to OutgoingShareResult.Invalid,
            ShareError.AlreadyOpen to OutgoingShareResult.Shown,
            ShareError.Io to OutgoingShareResult.Failed,
            ShareError.Platform to OutgoingShareResult.Failed,
        )
        assertEquals(ShareError.entries.toSet(), expected.keys)
        for ((error, result) in expected) {
            assertEquals(result, recording(supported = true, failWith = error).share(OutgoingShare(text = "x")), "$error")
        }
    }

    @Test
    fun pairingWritesTheInviteThroughTheWindowClipboardWhenSharingIsUnsupported() = runTest {
        val clipboard = TextClipboard()
        val link = "https://pair/invite"
        desktopInviteShareLauncher(recording(supported = true), this, "Invite", clipboard).share(link)
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList(), clipboard.writes)

        desktopInviteShareLauncher(recording(supported = false), this, "Invite", clipboard).share(link)
        testScheduler.advanceUntilIdle()
        assertEquals(link, clipboard.writes.single())
    }

    @Test
    fun aLinkFallsBackToTheClipboardOnlyWhenNoSheetTookIt() {
        val scope = TestScope(StandardTestDispatcher())
        val copied = mutableListOf<String>()
        LinkShareLauncher(recording(supported = true), scope as CoroutineScope, "Invite", copied::add).share("https://pair/1")
        LinkShareLauncher(recording(supported = false), scope, "Invite", copied::add).share("https://pair/2")
        val noHandler = recording(supported = true, failWith = ShareError.NoHandler)
        LinkShareLauncher(noHandler, scope, "Invite", copied::add).share("https://pair/3")
        scope.runCurrent()
        assertEquals(listOf("https://pair/2", "https://pair/3"), copied)
    }
}
