@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.pairing

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import com.letta.mobile.data.pairing.join.machine.ApproveFailure
import com.letta.mobile.data.pairing.join.machine.BrowserJoinState
import com.letta.mobile.data.pairing.join.ComparisonCode
import com.letta.mobile.data.pairing.join.HostNonce
import com.letta.mobile.data.pairing.join.JoinAccess
import com.letta.mobile.data.pairing.join.JoinNodeId
import com.letta.mobile.data.pairing.join.JoinNonce
import com.letta.mobile.data.pairing.join.machine.JoinRefusal
import com.letta.mobile.data.pairing.join.JoinRequest
import com.letta.mobile.data.pairing.join.JoinRequestCodec
import com.letta.mobile.data.pairing.join.machine.PhoneApproveState
import com.letta.mobile.qr.PortableQrEncoder
import com.letta.mobile.ui.theme.LettaDimens
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The browser's sign-in card and the approver's card: what each state shows and does, and their geometry at
 * the four checked widths (360, 700, 760, 1200 dp) inside the web sign-in page's padding: nothing spills
 * out of the card, the QR stays scannable, and Approve sits beside Cancel inside the card.
 */
class JoinSurfacesUiTest {
    private val host = checkNotNull(JoinNodeId.parse("11".repeat(32)))
    private val request = JoinRequest(
        checkNotNull(JoinNodeId.parse("22".repeat(32))),
        "Chrome on Windows",
        checkNotNull(JoinNonce.of(ByteArray(16) { it.toByte() })),
        1_800_000_000L,
    )
    private val code = ComparisonCode.of(host, request, checkNotNull(HostNonce.of(ByteArray(16) { (it + 100).toByte() })))
    private val link = JoinRequestCodec.encode(request)
    private val qr = PortableQrEncoder.encode(link)

    private class Recorder {
        val events = mutableListOf<String>()

        fun browser() = BrowserJoinActions(onCodesDiffer = { events += "differ" }, onNewCode = { events += "new" })

        fun approver() = ApproveJoinActions(
            onApprove = { events += "approve:${it.wire}" },
            onCancel = { events += "cancel" },
            onDismiss = { events += "dismiss" },
        )
    }

    @Test
    fun theBrowserShowsItsQrAndTheLinkToPaste() = runComposeUiTest {
        setContent { MaterialTheme { BrowserJoinCard(BrowserJoinState.ShowingCode(request), link, qr, Recorder().browser()) } }
        onNodeWithTag(JoinTags.BROWSER_QR).assertExists()
        onNodeWithTag(JoinTags.BROWSER_LINK).assertTextContains(link)
        onNodeWithTag(JoinTags.BROWSER_CODE).assertDoesNotExist()
    }

    @Test
    fun theBrowserComparesTheCodeAndCanSayTheyDiffer() = runComposeUiTest {
        val r = Recorder()
        setContent { MaterialTheme { BrowserJoinCard(BrowserJoinState.Waiting(request, host, code), link, qr, r.browser()) } }
        onNodeWithTag(JoinTags.BROWSER_CODE).assertTextContains(JoinStrings.spaced(code))
        onNodeWithContentDescription(JoinStrings.spoken(code)).assertExists()
        onNodeWithTag(JoinTags.BROWSER_QR).assertDoesNotExist()
        onNodeWithTag(JoinTags.CODES_DIFFER).performClick()
        assertEquals(listOf("differ"), r.events)
    }

    @Test
    fun aRefusedOrExpiredBrowserOffersANewCode() = runComposeUiTest {
        val r = Recorder()
        setContent {
            MaterialTheme { BrowserJoinCard(BrowserJoinState.Refused(request, JoinRefusal.CODE_MISMATCH), link, qr, r.browser()) }
        }
        onNodeWithTag(JoinTags.BROWSER_RESULT).assertTextContains(JoinStrings.BROWSER_MISMATCH)
        onNodeWithTag(JoinTags.NEW_CODE).performClick()
        assertEquals(listOf("new"), r.events)
    }

    @Test
    fun aProblemReplacesTheCodeWithAWayToTryAgain() = runComposeUiTest {
        val r = Recorder()
        setContent { MaterialTheme { BrowserJoinCard(null, null, null, r.browser(), problem = JoinStrings.BROWSER_NO_IDENTITY) } }
        onNodeWithTag(JoinTags.BROWSER_RESULT).assertTextContains(JoinStrings.BROWSER_NO_IDENTITY)
        onNodeWithTag(JoinTags.NEW_CODE).performClick()
        assertEquals(listOf("new"), r.events)
    }

    @Test
    fun theApproverSeesTheCodeAndApprovesWithTheChosenAccess() = runComposeUiTest {
        val r = Recorder()
        setContent { MaterialTheme { ApproveJoinCard(PhoneApproveState.Confirming(request, host, code, "p1"), r.approver()) } }
        onNodeWithTag(JoinTags.APPROVE_CODE).assertTextContains(JoinStrings.spaced(code))
        onNodeWithTag(JoinTags.ACCESS_DESKTOP).performClick()
        onNodeWithTag(JoinTags.APPROVE).performClick()
        assertEquals(listOf("approve:${JoinAccess.DESKTOP.wire}"), r.events)
    }

    @Test
    fun theApproverCannotApproveBeforeTheCodeIsShown() = runComposeUiTest {
        val r = Recorder()
        setContent { MaterialTheme { ApproveJoinCard(PhoneApproveState.Scanned(request), r.approver()) } }
        onNodeWithTag(JoinTags.APPROVE).assertDoesNotExist()
        onNodeWithTag(JoinTags.APPROVE_CANCEL).performClick()
        assertEquals(listOf("cancel"), r.events)
    }

    @Test
    fun aFailedApprovalSaysWhyInOneLine() = runComposeUiTest {
        setContent { MaterialTheme { ApproveJoinCard(PhoneApproveState.Failed(ApproveFailure.NOT_ALLOWED), Recorder().approver()) } }
        onNodeWithTag(JoinTags.APPROVE_RESULT).assertTextContains(JoinStrings.failure(ApproveFailure.NOT_ALLOWED))
    }

    @Test
    fun theBrowserCardFitsAndItsQrStaysScannableAtEveryWidth() = atEveryWidth { width ->
        show(width) { BrowserJoinCard(BrowserJoinState.ShowingCode(request), link, qr, Recorder().browser()) }
        val frame = bounds(FRAME)
        val card = bounds(JoinTags.BROWSER_CARD)
        assertInside(frame, card, "card at $width")
        assertInside(card, bounds(JoinTags.BROWSER_LINK), "link at $width")
        val qrBox = bounds(JoinTags.BROWSER_QR)
        assertInside(card, qrBox, "QR at $width")
        assertTrue(qrBox.right - qrBox.left >= LettaDimens.Pane.qrCodeMinWidth, "QR narrower than scannable at $width: $qrBox")
        assertTrue(card.right - card.left <= LettaDimens.Pane.modalWidth + TOLERANCE, "card wider than a modal at $width")
    }

    @Test
    fun theComparisonFitsOnBothScreensAtEveryWidth() = atEveryWidth { width ->
        show(width) { BrowserJoinCard(BrowserJoinState.Waiting(request, host, code), link, qr, Recorder().browser()) }
        val card = bounds(JoinTags.BROWSER_CARD)
        assertInside(bounds(FRAME), card, "browser card at $width")
        assertInside(card, bounds(JoinTags.BROWSER_CODE), "browser code at $width")
        assertInside(card, bounds(JoinTags.CODES_DIFFER), "codes-differ at $width")
    }

    @Test
    fun theApproveCardKeepsItsActionsInsideAtEveryWidth() = atEveryWidth { width ->
        show(width) { ApproveJoinCard(PhoneApproveState.Confirming(request, host, code, "p1"), Recorder().approver()) }
        val card = bounds(JoinTags.APPROVE_CARD)
        assertInside(bounds(FRAME), card, "approve card at $width")
        val approve = bounds(JoinTags.APPROVE)
        val cancel = bounds(JoinTags.APPROVE_CANCEL)
        assertInside(card, approve, "approve at $width")
        assertInside(card, cancel, "cancel at $width")
        assertInside(card, bounds(JoinTags.APPROVE_CODE), "code at $width")
        assertTrue(cancel.right <= approve.left + TOLERANCE, "cancel comes before approve at $width")
    }

    private fun atEveryWidth(assertion: ComposeUiTest.(Dp) -> Unit) {
        for (width in WIDTHS) {
            runDesktopComposeUiTest(width = 1400, height = 1400) { assertion(width) }
        }
    }

    /** The card as the web sign-in page lays it out: [width] wide, inside the page's padding. */
    private fun ComposeUiTest.show(width: Dp, content: @Composable () -> Unit) {
        setContent {
            MaterialTheme {
                Box(Modifier.width(width).padding(LettaDimens.Space.lg).testTag(FRAME)) { content() }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.bounds(tag: String): DpRect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun assertInside(outer: DpRect, inner: DpRect, what: String) {
        assertTrue(
            inner.left >= outer.left - TOLERANCE && inner.right <= outer.right + TOLERANCE &&
                inner.top >= outer.top - TOLERANCE && inner.bottom <= outer.bottom + TOLERANCE,
            "$what spills out: $inner not inside $outer",
        )
    }

    private companion object {
        val WIDTHS = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
        val TOLERANCE = 0.5.dp
        const val FRAME = "join-frame"
    }
}
