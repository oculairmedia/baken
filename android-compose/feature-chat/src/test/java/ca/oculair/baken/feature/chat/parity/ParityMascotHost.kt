package ca.oculair.baken.feature.chat.parity

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import ca.oculair.baken.avatar.core.HeadlessAvatarRuntime
import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.avatar.core.model.MascotShape
import ca.oculair.baken.data.presence.AgentActivityKind
import ca.oculair.baken.data.presence.AgentPresence
import ca.oculair.baken.ui.mascot.LocalMascotHost
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.mascot.LocalMascotTransport
import ca.oculair.baken.ui.mascot.MascotEntry
import ca.oculair.baken.ui.mascot.MascotHost
import ca.oculair.baken.ui.mascot.MascotIdentityRegistry
import ca.oculair.baken.ui.mascot.MascotTransport

/**
 * A mascot renderer for the row goldens: every agent has a mascot, drawn as a flat disc in the
 * agent's colour (no Rive scene, no frame loop), so the seat a row reserves for the character shows
 * in the PNG the same way every run. No transport layer is mounted: each seat draws its own
 * character, as on Android.
 */
private object DiscMascotHost : MascotHost {
    override val available: Boolean = true

    override fun entry(agentId: String, identity: MascotIdentity): MascotEntry =
        object : MascotEntry(HeadlessAvatarRuntime(), identity, applyState = {}) {
            override suspend fun load() = Unit
            override fun writeIdentity(identity: MascotIdentity) = Unit
            override fun dispose() = Unit
        }

    @Composable
    override fun Surface(entry: MascotEntry, modifier: Modifier, playing: Boolean) {
        Box(modifier.clip(CircleShape).background(Color(entry.identity.argb)))
    }
}

/** Provides [DiscMascotHost] with [agentId] known and thinking, around [content]. */
@Composable
internal fun WithParityMascot(agentId: String, content: @Composable () -> Unit) {
    val registry = remember(agentId) {
        MascotIdentityRegistry().apply {
            update(mapOf(agentId to MascotIdentity(MascotShape.entries.first(), PARITY_MASCOT_COLOR)))
            setPresence(agentId, AgentPresence(activity = AgentActivityKind.THINKING))
        }
    }
    val transport = remember { MascotTransport() }
    CompositionLocalProvider(
        LocalMascotHost provides DiscMascotHost,
        LocalMascotRegistry provides registry,
        LocalMascotTransport provides transport,
        content = content,
    )
}

private const val PARITY_MASCOT_COLOR = 0xFF00AA88.toInt()
