package com.letta.mobile.desktop.avatar.rive

import com.letta.mobile.ui.mascot.frame.RiveDeviceFailure
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** The bridge's render codes split into GPU failures, which the mascot retries, and broken scenes, which it does not. */
class RiveDesktopRenderCodeTest {
    @Test
    fun aMapOrAllocationFailureIsADeviceFailure() {
        listOf(2, 3).forEach { code ->
            val thrown = runCatching { RiveDesktopScene.checkRendered(code, pipelined = true) }.exceptionOrNull()
            assertIs<RiveDeviceFailure>(thrown, "render code $code is the GPU, not the scene")
        }
    }

    @Test
    fun aBadArgumentIsABrokenScene() {
        val thrown = runCatching { RiveDesktopScene.checkRendered(1, pipelined = false) }.exceptionOrNull()
        assertIs<IllegalStateException>(thrown)
        assertFalse(thrown is RiveDeviceFailure, "a broken scene is not retried")
    }

    @Test
    fun aSuccessfulRenderThrowsNothing() {
        RiveDesktopScene.checkRendered(0, pipelined = false)
    }
}
