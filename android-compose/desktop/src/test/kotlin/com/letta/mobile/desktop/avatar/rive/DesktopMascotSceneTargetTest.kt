package com.letta.mobile.desktop.avatar.rive

import com.letta.mobile.avatar.rive.RiveAvatarContract
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Desktop loads the mascot's state machine by name, from the contract every platform shares. */
class DesktopMascotSceneTargetTest {
    @Test
    fun theMascotSceneNamesTheContractStateMachine() {
        assertEquals(RiveAvatarContract.STATE_MACHINE, DesktopRiveRenderer.MASCOT_SCENE_TARGET.stateMachine)
        assertEquals("Avatar", DesktopRiveRenderer.MASCOT_SCENE_TARGET.stateMachine)
        assertNull(DesktopRiveRenderer.MASCOT_SCENE_TARGET.artboard, "the default artboard, which older bridges require")
    }
}
