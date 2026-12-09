package com.letta.mobile.data.node.core

import com.letta.mobile.data.objectverbs.binding.withDevicePins
import com.letta.mobile.data.repository.CachedSettingsRepository
import com.letta.mobile.data.repository.api.FeatureFlag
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class CoreNodeOptInTest {
    @Test
    fun theSwitchIsOffUntilTheUserTurnsItOn() = runTest {
        val preferences = BooleanPreferences()
        val setting = coreNodeOptInSetting(repository(preferences), backgroundScope)
        runCurrent()

        assertFalse(setting.current.value)
        assertFalse(FeatureFlag.CORE_LIGHT_NODE.defaultEnabled)
    }

    @Test
    fun aWriteAppliesAtOnceAndPersistsOnThisDevice() = runTest {
        val preferences = BooleanPreferences()
        val setting = coreNodeOptInSetting(repository(preferences), backgroundScope)

        setting.set(true)
        assertTrue(setting.current.value)
        runCurrent()

        assertEquals(true, preferences.values.value[FeatureFlag.CORE_LIGHT_NODE.preferenceKey])
        val reopened = coreNodeOptInSetting(repository(preferences), backgroundScope)
        runCurrent()
        assertTrue(reopened.current.first())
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

    private fun repository(preferences: SettingsPreferencesStore) =
        CachedSettingsRepository(preferences, InMemorySecureSettingsStore().withDevicePins())

    /** Boolean-only preferences in memory: all a feature flag reads and writes. */
    private class BooleanPreferences : SettingsPreferencesStore {
        val values = MutableStateFlow<Map<String, Boolean>>(emptyMap())

        override val snapshots: Flow<SettingsPreferencesSnapshot> = values.map(::Snapshot)

        override suspend fun edit(block: suspend (MutableSettingsPreferencesEditor) -> Unit) {
            val editor = Editor(values.value.toMutableMap())
            block(editor)
            values.value = editor.values.toMap()
        }

        override suspend fun clearAll() {
            values.value = emptyMap()
        }
    }

    private open class Snapshot(open val values: Map<String, Boolean>) : SettingsPreferencesSnapshot {
        override fun getString(key: String): String? = null

        override fun getBoolean(key: String): Boolean? = values[key]

        override fun getFloat(key: String): Float? = null

        override fun getStringSet(key: String): Set<String>? = null
    }

    private class Editor(override val values: MutableMap<String, Boolean>) : Snapshot(values), MutableSettingsPreferencesEditor {
        override fun putString(key: String, value: String) = Unit

        override fun putBoolean(key: String, value: Boolean) {
            values[key] = value
        }

        override fun putFloat(key: String, value: Float) = Unit

        override fun putStringSet(key: String, value: Set<String>) = Unit

        override fun remove(key: String) {
            values.remove(key)
        }

        override fun clear() = values.clear()
    }
}
