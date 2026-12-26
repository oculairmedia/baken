package ca.oculair.baken.data.objectverbs.refs

import ca.oculair.baken.data.objectverbs.ObjectRef
import ca.oculair.baken.data.home.HomeShortcut
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.ProjectId
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.projects.ProjectKey

/** Reference an existing agent in the caller's trusted source. */
internal fun ObjectRef.Companion.agent(id: AgentId): ObjectRef = ObjectRef("agent", id.value)
/** Reference an existing resolved conversation, never a bare default. */
internal fun ObjectRef.Companion.conversation(id: ConversationId): ObjectRef = ObjectRef("conversation", id.value)
/** Reference a project by its existing domain ID. */
internal fun ObjectRef.Companion.project(id: ProjectId): ObjectRef = ObjectRef("project", id.value)
/** Reference the Projects catalog's existing host identifier. */
internal fun ObjectRef.Companion.project(key: ProjectKey): ObjectRef = ObjectRef("project", key.value)
/** Unwrap a canvas ID at the canonical reference boundary. */
internal fun ObjectRef.Companion.canvas(id: CanvasId): ObjectRef = ObjectRef("canvas", id.value)
/** HomeShortcut.name remains the stable shortcut identity. */
internal fun ObjectRef.Companion.shortcut(shortcut: HomeShortcut): ObjectRef = ObjectRef("shortcut", shortcut.name)
