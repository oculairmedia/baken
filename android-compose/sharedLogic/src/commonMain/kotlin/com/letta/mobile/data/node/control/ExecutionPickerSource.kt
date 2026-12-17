package com.letta.mobile.data.node.control

import com.letta.mobile.data.model.AgentId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/** Builds the execution picker of one agent over the core node a host runs. */
fun interface ExecutionPickerFactory {
    /** The picker for [agent]; [scope] bounds what it launches. Its state is read only while something observes it. */
    fun create(agent: AgentId, scope: CoroutineScope): ExecutionPicker
}

/**
 * Where a host's execution pickers come from: [factories] emits a factory while the host runs a core node and null
 * while it runs none (or never does), so the shell offers the picker only where it can read something. A host
 * without a core node, such as the browser, binds no source at all.
 */
class ExecutionPickerSource(val factories: Flow<ExecutionPickerFactory?>)
