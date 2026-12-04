# monitor.stop: Background process stop v1

Authenticated Iroh `admin_rpc` mutation forwarding the existing App Server `monitor_stop` command.
The pinned host accepts Monitor processes only. Unknown IDs, other process kinds, mismatched runtime
ownership, inactive runtimes and kill failures are refused; a refusal remains visible in the composer.
Required nonblank strings: `agent_id`, `conversation_id`, `process_id`. The router enforces agent
scope and the handler enforces conversation scope before dispatch. The peer needs `chat.send`.
The wrapper generates a native request ID and forwards the process ID and runtime unchanged.
A successful response returns `{"accepted":true}`; missing parameters, unavailable native client,
and unsuccessful App Server responses return an RPC error. Acceptance never removes a process:
only a subsequent `update_device_status` snapshot, forwarded through the shared `toolset_status` relay, changes the shelf. Wrapper and clients ship together.
The JSON fixture is exercised against the real router by MonitorStopContractTest.

An optional nonblank `subagent_agent_id` stops a dispatched subagent's row instead: the client
resolves the row's process id to its subagent registry entry's child agent (the App Server's
`subagent_stop` names the child agent, never the background task id the shelf shows) and the
wrapper forwards the App Server `subagent_stop` command with the parent runtime and that child.
The App Server owns no monitor by the row's process id, so the monitor arm could only answer
"Monitor not found" for it. A successful subagent response returns
`{"accepted":true,"stopped":<bool>}`: `stopped` false with acceptance means nothing was left to
stop (the task had already finished, or its external session was already gone), which completes
the stop like the monitor arm's not-found tolerance. A blank `subagent_agent_id` is an RPC error;
subagent refusals — a child this parent does not own, a mismatched parent runtime, a kill failure —
return an RPC error and remain visible in the composer. The subagent fixture cases are exercised
against the real router by SubagentStopContractTest.

