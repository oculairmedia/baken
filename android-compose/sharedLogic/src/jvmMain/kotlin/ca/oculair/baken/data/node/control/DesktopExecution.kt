package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.node.core.CoreIdentityProcess
import ca.oculair.baken.data.node.membership.agentReplicationSource
import ca.oculair.baken.data.node.placement.AgentReplicationSource

/** The execution pickers over the desktop's core node; only a networked core offers a move to another device. */
fun CoreIdentityProcess.executionPickers(): ExecutionPickerSource = node.executionPickerSource(reachesPeers, processScope)

/** Where agents run and how current the desktop's copies are (replication-v1), over the same core node. */
fun CoreIdentityProcess.replication(): AgentReplicationSource = node.agentReplicationSource()
