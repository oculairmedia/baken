package ca.oculair.baken.ui.test

import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.AppTheme
import ca.oculair.baken.data.model.ThemePreset
import ca.oculair.baken.ui.theme.LettaChatTheme
import ca.oculair.baken.ui.theme.LettaTheme
import ca.oculair.baken.ui.theme.LocalWindowSizeClass

@OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
private val DefaultTestWindowSizeClass = WindowSizeClass.calculateFromSize(DpSize(360.dp, 640.dp))

fun ComposeContentTestRule.setLettaTestContent(
    appTheme: AppTheme = AppTheme.LIGHT,
    themePreset: ThemePreset = ThemePreset.DEFAULT,
    dynamicColor: Boolean = false,
    useChatTheme: Boolean = true,
    windowSizeClass: WindowSizeClass = DefaultTestWindowSizeClass,
    content: @Composable () -> Unit,
) {
    setContent {
        CompositionLocalProvider(LocalWindowSizeClass provides windowSizeClass) {
            LettaTheme(
                appTheme = appTheme,
                themePreset = themePreset,
                dynamicColor = dynamicColor,
            ) {
                if (useChatTheme) {
                    LettaChatTheme {
                        content()
                    }
                } else {
                    content()
                }
            }
        }
    }
}
