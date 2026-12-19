package ca.oculair.baken.data.storage

/**
 * Host-supplied defaults that previously lived in Android [android.os.Build] /
 * [ca.oculair.baken.core.BuildConfig] checks inside [SettingsRepository].
 */
data class SettingsPlatformDefaults(
    val defaultResumeRecentConversation: Boolean = false,
    val defaultDynamicColorWhenPresetUnset: Boolean = false,
)
