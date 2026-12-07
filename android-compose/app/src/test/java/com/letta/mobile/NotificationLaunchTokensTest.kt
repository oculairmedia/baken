package com.letta.mobile

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.letta.mobile.data.model.LettaConfig
import com.letta.mobile.data.push.activePushHost
import com.letta.mobile.data.repository.api.ISettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * letta-mobile-by4vm.31: notification taps navigate only through a token issued when the
 * notification was posted; raw extras from another app never open a conversation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class NotificationLaunchTokensTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("letta_notification_launch_tokens", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun postedIntentCarriesOnlyTheToken() {
        val intent = NotificationNavigationTarget("agent-1", "conv-1", "Ada").createIntent(context)

        assertEquals(setOf(NotificationNavigationTarget.EXTRA_LAUNCH_TOKEN), intent.extras?.keySet())
    }

    @Test
    fun validTokenResolvesToChatRouteAndIsConsumedOnce() {
        val target = NotificationNavigationTarget("agent-1", "conv-1", "Ada")
        val token = target.createIntent(context).getStringExtra(NotificationNavigationTarget.EXTRA_LAUNCH_TOKEN)

        val first = tokenIntent(token)
        val resolved = AppLaunchTarget.fromIntent(first, context, automationExtrasEnabled = false)

        assertEquals(target, resolved)
        assertFalse(first.hasExtra(NotificationNavigationTarget.EXTRA_LAUNCH_TOKEN))
        assertNull(AppLaunchTarget.fromIntent(tokenIntent(token), context, automationExtrasEnabled = false))
    }

    @Test
    fun unknownTokenDoesNotNavigateEvenWithRawExtras() {
        val forged = tokenIntent("not-a-real-token").apply {
            putExtra(NotificationNavigationTarget.EXTRA_AGENT_ID, "agent-x")
            putExtra(NotificationNavigationTarget.EXTRA_CONVERSATION_ID, "conv-x")
        }

        assertNull(AppLaunchTarget.fromIntent(forged, context, automationExtrasEnabled = true))
    }

    @Test
    fun rawConversationExtrasIgnoredWhenAutomationDisabled() {
        assertNull(AppLaunchTarget.fromIntent(rawExtrasIntent(), context, automationExtrasEnabled = false))
    }

    @Test
    fun rawConversationExtrasHonouredForAutomationBuilds() {
        assertEquals(
            NotificationNavigationTarget("agent-x", "conv-x"),
            AppLaunchTarget.fromIntent(rawExtrasIntent(), context, automationExtrasEnabled = true),
        )
    }

    @Test
    fun tokenStoreStaysBoundedAndKeepsNewest() {
        val tokens = (1..70).map { i ->
            NotificationLaunchTokens.issue(context, NotificationNavigationTarget("agent-$i", "conv-$i"))
        }

        assertNull(NotificationLaunchTokens.redeem(context, tokens.first()))
        assertEquals(NotificationNavigationTarget("agent-70", "conv-70"), NotificationLaunchTokens.redeem(context, tokens.last()))
    }

    @Test
    fun scopedTapIsRejectedAfterTheActiveHostChanges() {
        val first = pairedConfig("a")
        val second = pairedConfig("b")
        val settings = settings(active = second, saved = listOf(first, second))
        val intent = scopedTarget("a").createIntent(context)

        assertNull(PairLinkLaunchTarget.consume(intent, context, settings::activePushHost))
        assertFalse(intent.hasExtra(NotificationNavigationTarget.EXTRA_LAUNCH_TOKEN))
    }

    @Test
    fun scopedTapIsRejectedWhenItsActiveConfigIsNoLongerSaved() {
        val first = pairedConfig("a")
        val settings = settings(active = first, saved = emptyList())
        val intent = scopedTarget("a").createIntent(context)

        assertNull(PairLinkLaunchTarget.consume(intent, context, settings::activePushHost))
    }

    @Test
    fun tapsWithTheSameConversationOnDifferentHostsCannotReplaceEachOther() {
        val first = pairedConfig("a")
        val second = pairedConfig("b")
        val targetA = scopedTarget("a")
        val targetB = scopedTarget("b")
        val intentA = targetA.createIntent(context)
        val intentB = targetB.createIntent(context)

        assertFalse("PendingIntent must distinguish the token from its extras", intentA.filterEquals(intentB))
        assertEquals(setOf(NotificationNavigationTarget.EXTRA_LAUNCH_TOKEN), intentA.extras?.keySet())
        assertEquals(targetA, PairLinkLaunchTarget.consume(intentA, context, settings(first, listOf(first))::activePushHost))
        assertEquals(targetB, PairLinkLaunchTarget.consume(intentB, context, settings(second, listOf(second))::activePushHost))
        assertNull(PairLinkLaunchTarget.consume(intentA, context, settings(first, listOf(first))::activePushHost))
    }

    private fun settings(active: LettaConfig, saved: List<LettaConfig>): ISettingsRepository = mockk {
        every { activeConfig } returns MutableStateFlow(active)
        every { configs } returns MutableStateFlow(saved)
    }

    private fun scopedTarget(hostDigit: String) =
        NotificationNavigationTarget("agent-1", "conv-1", hostId = hostDigit.repeat(64))

    private fun pairedConfig(hostDigit: String) =
        LettaConfig("config-$hostDigit", LettaConfig.Mode.SELF_HOSTED, "iroh://${hostDigit.repeat(64)}")

    private fun tokenIntent(token: String?) = Intent(context, MainActivity::class.java)
        .putExtra(NotificationNavigationTarget.EXTRA_LAUNCH_TOKEN, token)

    private fun rawExtrasIntent() = Intent(context, MainActivity::class.java)
        .putExtra(NotificationNavigationTarget.EXTRA_AGENT_ID, "agent-x")
        .putExtra(NotificationNavigationTarget.EXTRA_CONVERSATION_ID, "conv-x")
}
