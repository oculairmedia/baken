package com.letta.mobile.data.node.control

import com.letta.mobile.data.node.core.CoreIdentityProcess
import com.letta.mobile.data.node.membership.agentReplicationSource
import com.letta.mobile.data.node.placement.AgentReplicationSource

/** The execution pickers over the desktop's core node; only a networked core offers a move to another device. */
fun CoreIdentityProcess.executionPickers(): ExecutionPickerSource = node.executionPickerSource(reachesPeers, processScope)

/** Where agents run and how current the desktop's copies are (replication-v1), over the same core node. */
fun CoreIdentityProcess.replication(): AgentReplicationSource = node.agentReplicationSource()
