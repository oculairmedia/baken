package com.letta.mobile.data.node.control

import com.letta.mobile.data.node.core.CoreIdentityProcess

/** The execution pickers over the desktop's core node; only a networked core offers a move to another device. */
fun CoreIdentityProcess.executionPickers(): ExecutionPickerSource = node.executionPickerSource(reachesPeers, processScope)
