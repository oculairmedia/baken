package ca.oculair.baken.data.clientstore

import ca.oculair.baken.data.session.SessionRepositoryGraph
import ca.oculair.baken.data.session.SessionRepositoryGraphProvider
import ca.oculair.baken.data.session.channelTransports
import ca.oculair.baken.data.shellstate.HostAppearance
import ca.oculair.baken.data.shellstate.LegacyAppearance
import ca.oculair.baken.data.shellstate.appearance.SharedShellAppearance
import ca.oculair.baken.data.shellstate.channel.channelShellStateLink
import ca.oculair.baken.data.shellstate.shared.SharedShellState
import ca.oculair.baken.data.shellstate.shared.ShellStateLink
import ca.oculair.baken.data.storage.SecureSettingsStore

/**
 * The person's appearance on the host, read and proposed over [link] (the one shared shell state client every
 * client uses), with [store] holding the disposable mirror of the host's last document so a cold start offline still
 * shows it. [legacy] is whatever this device chose before appearance moved onto the host, migrated once.
 *
 * Android, desktop and the web each build theirs with this, differing only in the link (their channel transport) and
 * the store (their own key-value storage).
 */
fun hostAppearanceOver(
    link: ShellStateLink,
    store: SecureSettingsStore,
    legacy: LegacyAppearance = LegacyAppearance.None,
): HostAppearance {
    val mirror = ShellStateCacheStore(store)
    return SharedShellAppearance(shell = SharedShellState(link, mirror), mirror = mirror, legacy = legacy)
}

/**
 * The appearance over whichever session [sessions] has now ([channelTransports]): it is rebound with every rebuild of
 * the session graph, so it never keeps the connection of a session that is gone.
 */
fun hostAppearanceOver(sessions: SessionRepositoryGraphProvider<out SessionRepositoryGraph>, store: SecureSettingsStore): HostAppearance =
    hostAppearanceOver(channelShellStateLink(sessions.channelTransports()), store)
