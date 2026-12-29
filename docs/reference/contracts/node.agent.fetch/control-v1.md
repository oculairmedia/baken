# node.agent.fetch v1

An unscoped authenticated admin may bring an agent to the verified serving core only.
The client must see `node.agent.fetch` advertised. Send `agent_id`, `epoch` (`n`, `claimant`),
and `heads`. Null heads only previews: the node.move.targets response has one target, the serving core.
Send back that exact sorted heads array to execute. A changed foreign active epoch or membership
returns `scope_changed` before dispatch. The host calls requestMove, never takeover. Success returns
the opened epoch, original heads and empty targets. On `unknown` or lost response refresh placement;
never assume refusal or automatically retry. Old hosts offer no return action.
