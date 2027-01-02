# AppServerTurnEngine decision boundaries

DefaultAppServerController is app-side. AppServerTurnStackSpec wires IrohTransportEngine and SwarmSession (client side, even when connecting to a local host). AppServerSmokeRunner is a testkit client. None is the Letta Code authority. The following are observations of a local lease, not a durable running/not-running verdict.

| Entry | Inputs and decision -> effect |
|---|---|
| refresh / invalidate / generation loss | displayed scope, failed generation, notify flag -> refresh, cancel matching jobs, invalidate cache or notify host |
| runTurn | agent + conversation, busy owner and loop evidence -> reject or CAS lease with monotonic token, job, generation, acquisition time and deadlines; attach input relay |
| start | permission provider, cached scope, placement refusal and runtime reply -> reuse/start or emit failure; collector ready before input; cancellation propagates |
| active input / cwd | command, cached owner and message identity -> capture and validate target, submit or decline; scope cwd operations by key |
| queue / abort | queued local id, runtime, optional run id -> mark request, RPC; token/run/generation fence relay; success settles unnamed or aborted run, confirmed abort clears gates |
| receive | session interruption duration vs grace, permanent detach -> resume or cut off; generation, child identity, scope and run binding -> skip, dispatch, reject terminal or project; acknowledge delivery and track projection errors |
| controls | request id, generation, claims, registry and permission mode -> suppress duplicates, route external tools under timeout, auto-answer or surface approval and bind user input id |
| draft | streamed call/return ids and approval gates -> update ledger; terminal source, frame sequence, quiet interval and owner -> settle, record lifecycle and sanitize failure |
| collect | first completion, stream close or idle timeout wins -> stop collector; cancellation and errors determine dangling tool settlement; unsubscribe and clear gates |
| release | token, phase, terminal evidence, abort flag, generation and cause -> abort orphan or mark unsettled, remove queued input, release matching claims and lease; log anomalies |

Retire client busy reconciliation, idle watchdog (including approval pause), orphan recovery and inferred terminal timers with host records. Do not turn them into a second authority. Keep RPC, atomic claims and timers outside replay.
