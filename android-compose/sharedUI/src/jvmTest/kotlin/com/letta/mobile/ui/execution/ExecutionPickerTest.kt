@file:OptIn(ExperimentalTestApi::class)

package com.letta.mobile.ui.execution

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.letta.mobile.ui.theme.SharedMaterialTheme
import kotlin.test.Test
import kotlin.test.assertEquals

class ExecutionPickerTest {
    @Test
    fun onlySupportedTargetsCanRequestAMove() {
        val requested = mutableListOf<String>()
        val binding = ExecutionPickerBinding(
            current = ExecutionDevice("current-id", "Local", supported = true),
            targets = listOf(
                ExecutionDevice("unsupported-id", "Unavailable", supported = false),
                ExecutionDevice("remote-id", "Remote", supported = true),
            ),
            status = ExecutionPickerStatus.Ready,
            requestMove = requested::add,
        )

        binding.request("current-id")
        binding.request("unsupported-id")
        binding.request("unknown-id")
        binding.request("remote-id")

        assertEquals(listOf("remote-id"), requested)
    }

    @Test
    fun pickerUsesNamesRatherThanDeviceIdsAtEverySupportedViewport() {
        listOf(360.dp, 700.dp, 760.dp, 1200.dp).forEach { width ->
            runDesktopComposeUiTest(width.value.toInt(), 900) {
                val open = mutableStateOf(true)
                val binding = ExecutionPickerBinding(
                    current = ExecutionDevice("current-device-id", null, supported = true),
                    targets = listOf(
                        ExecutionDevice("remote-device-id", null, supported = true),
                        ExecutionDevice("unsupported-device-id", "Unsupported", supported = false),
                    ),
                    status = ExecutionPickerStatus.Ready,
                    requestMove = { assertEquals("remote-device-id", it) },
                ).also { it.open = open.value }
                setContent {
                    SharedMaterialTheme(darkTheme = true) {
                        Box(Modifier.width(width)) { ExecutionPickerHost(binding) }
                    }
                }

                onNodeWithTag(ExecutionPickerTags.PANE).assertIsDisplayed()
                onNodeWithTag(ExecutionPickerTags.ROW_CURRENT).assertIsDisplayed()
                onNodeWithTag(ExecutionPickerTags.ROW_REMOTE_PREFIX + "0").assertIsDisplayed()
                onNodeWithText("current-device-id", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithText("remote-device-id", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithText("unsupported-device-id", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithText("Unsupported", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithTag(ExecutionPickerTags.ROW_REMOTE_PREFIX + "0").performClick()
                assertEquals("current-device-id", binding.current.deviceId)
            }
        }
    }
}
