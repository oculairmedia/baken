package ca.oculair.baken.ui.components

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import ca.oculair.baken.data.lanes.ConversationLane
import ca.oculair.baken.data.lanes.ConversationLaneProjection

/** A view reads the session's domain owner; disposing this binding never disposes that owner. */
internal val LocalConversationLanes = staticCompositionLocalOf<ConversationLaneProjection?> { null }

/** The lane of each conversation the shell lists, by id, so any chat view can tell a work record. */
internal val LocalConversationPurposes = compositionLocalOf<Map<String, ConversationLane>> { emptyMap() }
