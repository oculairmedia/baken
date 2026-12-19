package com.letta.mobile.desktop.runtime

import com.letta.mobile.data.runtime.LocalBackendDirectoryValidation
import com.letta.mobile.data.storage.SecureSettingsStore
import java.io.File
import com.letta.mobile.data.desktop.lifecycle.DesktopNodeClaim
import com.letta.mobile.data.desktop.lifecycle.DesktopNodeClaim.BUSY_MESSAGE
import com.letta.mobile.data.desktop.lifecycle.DesktopNodeLaunch

/**
 * Live override for [DesktopLocalRuntimeHost.backendDirectory] — the folder
 * the BUNDLED local letta-code runtime stores its agents, conversations, and
 * provider credentials under (`LETTA_LOCAL_BACKEND_DIR`).
 *
 * Plain mutable holder rather than plumbing the value through every call
 * site: [DesktopLocalRuntimeHost] is a singleton `object` whose
 * `backendDirectory()` is called from spawn code that doesn't have easy
 * access to Compose state or the settings store. Set once at startup (from
 * the persisted setting) and again whenever the user changes it in Settings.
 */
internal object DesktopLocalBackendDirectoryPreference {
    @Volatile
    var override: File? = null
}

/**
 * Persistence + validation for the "Local backend data directory" desktop
 * setting. Stored in the same [SecureSettingsStore] as the other desktop
 * settings (backend config, avatar style, etc.) — this value isn't a secret,
 * but reuses the existing store so it survives the same way.
 */
internal object DesktopLocalBackendDirectorySettings {
    private const val KEY = "letta.desktop.localBackendDirectory"

    /** The persisted path, or null when unset (the default applies); a path saved inside `~/.letta-mobile` reads as its `~/.baken` home. */
    fun readStoredPath(store: SecureSettingsStore): String? =
        store.getString(KEY)?.trim()?.takeIf { it.isNotBlank() }?.let { com.letta.mobile.data.bakenhome.BakenHomeMigration.relocate(it) }

    fun defaultDirectory() = com.letta.mobile.data.bakenhome.BakenHome.file("local-backend")
    fun readEffectiveDirectory(store: SecureSettingsStore): File =
        readStoredPath(store)?.let(::File) ?: defaultDirectory()

    /**
     * Applies the persisted setting (if any) to [DesktopLocalBackendDirectoryPreference]
     * so [DesktopLocalRuntimeHost.backendDirectory] reflects it from the very
     * first runtime spawn. Call once, early in app bootstrap, before any code
     * path could start the local runtime.
     */
    fun applyStoredOverride(store: SecureSettingsStore) {
        val path = readStoredPath(store)?.let(::File)
        check(DesktopNodeClaim.acquire(path ?: defaultDirectory())) { BUSY_MESSAGE }
        DesktopLocalBackendDirectoryPreference.override = path
    }

    /**
     * A live runtime switch must acquire the destination before changing either preference, and route its later
     * launches to this window before the next launch can read it.
     */
    fun save(store: SecureSettingsStore, path: String): LocalBackendDirectoryValidation.Result {
        val trimmed = path.trim()
        val result = LocalBackendDirectoryValidation.validate(trimmed)
        if (result is LocalBackendDirectoryValidation.Result.Valid) {
            if (!DesktopNodeLaunch.adopt(File(trimmed))) return LocalBackendDirectoryValidation.Result.Invalid(BUSY_MESSAGE)
            store.putString(KEY, trimmed)
            DesktopLocalBackendDirectoryPreference.override = File(trimmed)
        }
        return result
    }

    /** Clears the override, reverting to the default `~/.baken/local-backend`. */
    fun resetToDefault(store: SecureSettingsStore): LocalBackendDirectoryValidation.Result {
        if (!DesktopNodeLaunch.adopt(defaultDirectory())) return LocalBackendDirectoryValidation.Result.Invalid(BUSY_MESSAGE)
        store.remove(KEY)
        DesktopLocalBackendDirectoryPreference.override = null
        return LocalBackendDirectoryValidation.Result.Valid
    }
}
