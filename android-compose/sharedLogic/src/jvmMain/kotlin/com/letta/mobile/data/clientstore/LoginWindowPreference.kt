package com.letta.mobile.data.clientstore

import com.letta.mobile.data.desktop.lifecycle.DesktopLifecycle
import com.letta.mobile.data.storage.SecureSettingsStore

/** The same device-local preference drives the Settings switch and the next login launch. */
class LoginWindowPreference(private val store: SecureSettingsStore) {
    var startHidden: Boolean
        get() = store.getString(ClientStoreEntries.DesktopLoginWindow.storageKey).toBoolean()
        set(value) = store.putString(ClientStoreEntries.DesktopLoginWindow.storageKey, value.toString())

    fun initiallyVisible(lifecycle: DesktopLifecycle): Boolean = !startHidden || !lifecycle.wasStartedAtLogin()
}
