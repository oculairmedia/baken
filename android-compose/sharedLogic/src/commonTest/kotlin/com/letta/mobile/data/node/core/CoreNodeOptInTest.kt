package com.letta.mobile.data.node.core

import com.letta.mobile.data.objectverbs.binding.withDevicePins
import com.letta.mobile.data.repository.CachedSettingsRepository
import com.letta.mobile.data.repository.api.FeatureFlag
import com.letta.mobile.data.repository.api.ISettingsRepository
import com.letta.mobile.data.settings.CORE_NODE_OPT_IN_SECTION_KEY
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.coreNodeOptInSection
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.storage.MutableSettingsPreferencesEditor
import com.letta.mobile.data.storage.SettingsPreferencesSnapshot
import com.letta.mobile.data.storage.SettingsPreferencesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException

class CoreNodeOptInTest {
    @Test
    fun theSwitchIsOffUntilTheUserTurnsItOn() = runTest {
        val setting = coreNodeOptInSetting(FlagSettings(), backgroundScope)
        runCurrent()

        assertFalse(setting.current.value)
        assertFalse(FeatureFlag.CORE_LIGHT_NODE.defaultEnabled)
    }

    @Test
    fun aWriteAppliesAtOnceAndPersistsOnThisDevice() = runTest {
        val settings = FlagSettings()
        val setting = coreNodeOptInSetting(settings, backgroundScope)

        setting.set(true)
        assertTrue(setting.current.value)
        runCurrent()

        assertEquals(true, settings.flags.value[FeatureFlag.CORE_LIGHT_NODE])
        val reopened = coreNodeOptInSetting(settings, backgroundScope)
        runCurrent()
        assertTrue(reopened.current.first())
    }

    @Test
    fun aSaveThatFailsPutsTheSwitchBackToTheStoredValue() = runTest {
        val settings = FailingSaves()
        val setting = coreNodeOptInSetting(settings, backgroundScope)
        runCurrent()

        setting.set(true)
        assertTrue(setting.current.value)
        runCurrent()

        assertFalse(setting.current.value)
        assertFalse(settings.flags.value.containsKey(FeatureFlag.CORE_LIGHT_NODE))
    }

    @Test
    fun theSectionIsOneSwitchThatReportsItsChanges() {
        var changed: Boolean? = null
        val section = coreNodeOptInSection(enabled = false) { changed = it }

        assertEquals(CORE_NODE_OPT_IN_SECTION_KEY, section.key)
        val toggle = section.rows.single() as SettingsRow.Toggle
        assertFalse(toggle.checked)
        toggle.onChange(true)
        assertEquals(true, changed)
    }

    /** Feature flags held in memory; every other setting is the real repository over unused storage. */
    private class FlagSettings(
        base: ISettingsRepository = CachedSettingsRepository(UnusedPreferences, InMemorySecureSettingsStore().withDevicePins()),
    ) : ISettingsRepository by base {
        val flags = MutableStateFlow<Map<FeatureFlag, Boolean>>(emptyMap())

        override fun getFeatureFlag(flag: FeatureFlag): Flow<Boolean> = flags.map { it[flag] ?: flag.defaultEnabled }

        override suspend fun setFeatureFlag(flag: FeatureFlag, enabled: Boolean) {
            flags.value += flag to enabled
        }
    }

    /** Storage that cannot be written: every save fails the way a full disk fails a DataStore edit. */
    private class FailingSaves(private val base: FlagSettings = FlagSettings()) : ISettingsRepository by base {
        val flags get() = base.flags

        override suspend fun setFeatureFlag(flag: FeatureFlag, enabled: Boolean) {
            throw IOException("no space left")
        }
    }

    private object UnusedPreferences : SettingsPreferencesStore {
        override val snapshots = emptyFlow<SettingsPreferencesSnapshot>()
        override suspend fun edit(block: suspend (MutableSettingsPreferencesEditor) -> Unit) = error("Unused")
        override suspend fun clearAll() = Unit
    }
}
