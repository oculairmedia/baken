package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.runtime.RuntimeUserInputTools
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression guard for letta-mobile-5t9uc: AskUserQuestion and ExitPlanMode must always be
 * classified as user-input tools and must never be silently auto-approved under any permission
 * mode (Strict, Standard, or Unrestricted), so the client parks for a human decision instead of
 * auto-allowing with an empty payload and looping on requires_approval.
 *
 * Kotlin/Native commonTest naming: punctuation-free camelCase only.
 */
class AskUserQuestionPolicyNeverAutoApprovesRegressionTest {

    @Test
    fun askUserQuestionIsNeverAutoAllowedUnderAnyPermissionMode() {
        assertTrue(RuntimeUserInputTools.requiresUserInput(RuntimeUserInputTools.ASK_USER_QUESTION))
        assertTrue(RuntimeUserInputTools.requiresUserInput(RuntimeUserInputTools.EXIT_PLAN_MODE))

        AppServerPermissionMode.entries.forEach { mode ->
            val request = ApprovalAutoAllowRequest(
                requestId = "perm-call_5t9uc",
                toolCallId = "call_5t9uc",
                toolName = RuntimeUserInputTools.ASK_USER_QUESTION,
                source = "control_request",
            )
            assertFalse(
                request.autoAllowPermitted(mode),
                "AskUserQuestion must never auto-approve under mode=$mode",
            )
        }
    }
}
