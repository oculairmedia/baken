# Runtime host v1: a real App Server under the core (amends node-v1 section 6)

Status: normative for `CoreNodeRuntime`, `LocalAppServerRuntimeHost`, `TrackedRuntimeTurnControl` and core-node's use
of `RuntimeHost`. Amends node-v1 N-14, N-19 and N-21. Fixture: `runtime-host-v1.json`.

## 1. Composition

- RH-1 A node that executes agents is built by `CoreNodeRuntime` (from the platform's `CoreNodeRuntimeBindings`) with
  `LocalAppServerRuntimeHost` over the platform's `LocalAppServerHost`, `TrackedRuntimeTurnControl` over the process
  `TurnLedgerRegistry`, and `backend_dir` = the directory that App Server was started with (`LETTA_LOCAL_BACKEND_DIR`).
  The host refuses `start` for a spec whose `LETTA_LOCAL_BACKEND_DIR` (RH-12) is not that directory, with
  `backend_dir_mismatch: <spec dir> is not <launch dir>`: the exporter would read a tree the runtime does not write. A
  backend directory change takes effect for the core at the next core node start. A light node (phone) uses
  `NoRuntimeHost`.
- RH-2 One core node per backend directory, enforced by the core taking an exclusive lock on `.baken-node.lock` in the
  backend root at node start (a second node fails to start with `backend lease: ...`). Only the core writes the agent
  log. The Kotlin node reads placement and the log only through the core's handle, and changes replicated files only
  through letta-code.

## 2. Admission

- RH-3 Before admitting input for an agent, the turn engine asks the `PlacementGate`. The answer by gate state:

  | gate | decision |
  |---|---|
  | no log for the agent (ungoverned) | admit |
  | `active` | admit |
  | `moving` | refuse, retryable |
  | `not_holder` | refuse, names the holder |
  | `placeless`, `superseded_unknown` | refuse |

  A refusal is the placement-v1 section 8 object, unchanged: `{"error": "not_holder: agent lives on <hex or none>",
  "placement": {"agent_id", "holder_node_id", "epoch": {"n", "claimant"}, "state", "retry_after_ms"}}`, with
  `retry_after_ms` 2000 only for `moving`. Refused input is not queued and not sent to the App Server.
- RH-3a Input that belongs to a turn already running (an approval answer, a tool result, a stop) is not new input and is
  always delivered.
- RH-3b Scheduled work follows placement through a host-owned **cron fence**. letta-code's own scheduler (the
  `lcp-cron-placement` runtime patch over `createCronFire`) asks the fence before it queues a cron occurrence and again
  before that occurrence starts a turn. No occurrence starts a turn off the holder or while its agent moves.
  - RH-3b.1 The host serves the fence on loopback TCP and announces it in `<backend_dir>/.baken-cron-fence.json`
    (`{"v": 1, "port", "token", "pid"}`, owner-only, node-local `housekeeping`). The host writes the file when it
    binds a placement gate and removes it when it stops. With no file, or a file whose `pid` is not a live process,
    no core governs the backend and every occurrence is admitted, as with RH-3's ungoverned agent. A file that
    cannot be read or parsed, or that parses to anything but a JSON object (`null` included), or a fence that does
    not answer within 2 s, answers `placement_unavailable`. The host removes the file only after its core node has
    stopped.
  - RH-3b.2 A request is one JSON line: `{"op": "cron_fence_v1", "token", "session", "action", "agent_id",
    "occurrence_ids"}`. `action` is `admit` (before queueing), `start` (before the turn starts) or `settle` (the
    occurrence is over: its turn ended, or it was released, cancelled or dropped). `session` names the App Server
    process; a request from a new session settles every occurrence of the older ones. The answer is one JSON line:
    `{"decision": "admit"}`, `{"decision": "skip", "reason": "not_holder" | "moving" | "placement_unavailable"}`,
    `{"decision": "ok"}` for `settle`, or `{"decision": "denied"}` for a malformed request or a wrong token. A
    request carries 1 to 256 occurrence ids in a line under 64 KiB; the scheduler splits larger settles into batches
    within both limits. The host answers requests independently (bounded concurrency), so one agent's slow gate
    read never delays another's answer or a settle.
  - RH-3b.3 The answer for `admit` and `start` is the RH-3 gate read for the agent at that moment: `admit` for an
    admitted input; `moving` when the refusal's placement state is `moving`, or for any refusal while the fence is
    closed for the agent; `not_holder` for any other refusal; `placement_unavailable` when the gate could not answer. An admitted occurrence
    is in flight on the host from `admit` until `settle`; an occurrence refused at `start` is no longer in flight.
  - RH-3b.4 `quiesce` closes the fence for the agent before it waits: from then on `admit` and `start` answer
    `moving`. It is `idle` only once the agent has no occurrence in flight on the fence (a queued or started cron turn
    counts as busy until the scheduler settles it: that settle is the scheduler's acknowledgement) and RH-5's turns
    are idle. An occurrence registers as in flight before the fence reads the gate, and a fence closed during that
    read refuses it (`moving`), so quiesce never misses one. The fence reopens when the host stops the agent, or when
    a gate read that began after the close admits (the move aborted and the core reopened its gate). An occurrence
    that is never settled stops counting 30 minutes after its admission (a later `start` keeps that time), so a settle lost for good cannot hold a
    move's quiesce for longer than that.
  - RH-3b.4a The scheduler keeps a settle pending until the host answers `ok` and retries it every second. An
    `admit` or `start` that gets no answer may have been registered by the host: the scheduler treats it as refused
    (`placement_unavailable`) and settles it too.
  - RH-3b.5 Missed fires are skipped, never caught up. A refused occurrence is recorded in the task's run log as
    `{"status": "skipped", "outcome": "skipped", "reason": <the answer's reason>, "queueItemId": <occurrence id>}`;
    an automatic one-shot ends `missed` with that reason, and a recurring task fires at its next occurrence on
    whichever node then holds the agent. A replayed claim that is refused is dropped from the occurrence journal.
  - RH-3b.6 Cron definitions (`crons.json`) are node-local and do not travel with the agent (tracked separately).
  - RH-3b.7 The patch and the host are a matched set. A runtime with the patch under a host that announces no fence
    admits every occurrence, exactly as an unpatched runtime does; a host with a fence under an unpatched runtime is
    never asked. Placement governs cron turns only when both are deployed.
- RH-4 The gate is read per input; it is never cached across inputs.

## 3. Turn control

- RH-5 `quiesce(agent, timeout)`: `idle` when the agent has no leased turn and no unsettled server turn (one whose lease
  was released with neither a server terminal nor a confirmed abort) and no cron occurrence in flight on the cron fence
  (RH-3b.4, which quiesce closes first); otherwise re-read every 50 ms until idle or the timeout, then `busy`. The core
  shuts the gate (`moving`) before it calls quiesce.
- RH-6 `abort_turn(agent)`: aborts every in-flight turn of the agent; fails unless each abort is confirmed.
- RH-7 Checkpoint. letta-code 0.34.x has no checkpoint or flush command: it writes transcripts, records and memory files
  while a turn runs, so once the agent has no turn in flight there is nothing a host could ask it to flush.
  - RH-7a The host's `checkpoint(agent)` issues nothing to letta-code. It re-reads the agent's turns and fails with
    `turn_in_flight: <conversation ids, sorted, joined by ", ">` when any is in flight (a turn admitted after quiesce
    returned idle), so the core never checkpoints a half-written turn.
  - RH-7b Before the checkpoint entry of a move or a quiesce, the core commits every uncommitted change in the agent
    tree's memfs repositories (all changes, honouring `.gitignore`; author and committer `Baken node
    <node@baken.invalid>`; message `checkpoint: uncommitted memory (node <first 8 hex>)`), then exports. A clean
    repository gets no commit. A failed commit aborts the move with `checkpoint_failed`.
  - RH-7c During a move's quiesce, a failed host checkpoint counts as `busy`: the move waits on until its quiesce
    deadline, then stops the turn or aborts with `quiesce_timeout` (placement-v1). After "stop the turn and move", a
    failed host checkpoint aborts the move with `checkpoint_failed`.
- RH-8 `stop(agent)` releases the App Server lease. It does not stop turns; the gate does.

## 4. Runtime info and parity

- RH-9 `info()` reports `letta_code_version` (the version of the letta-code package the App Server runs), the boot
  summary of the patch loader (`lcp-patches applied=N skipped=M ids_sha256=<hex>`: `patches_applied`,
  `patches_skipped`, `patch_ids_sha256`), as the loader prints it or as `lcp-patches.status` beside the entry point
  holds it for patches applied ahead of time, and `models`, the model handles the node can run. A host that knows the
  patch ids themselves reports `patch_ids`. What the host cannot see is null.
- N-21 (amended) The parity string is `letta-code@<version>+lcp:<digest>`. The digest is the SHA-256 (lowercase hex) of
  the sorted patch ids joined by `"\n"` when the host reports `patch_ids`, else the reported `patch_ids_sha256` (the
  loader computes the same value), else `unknown`. The version is `unknown` when absent.
  When a host reads a summary from a file it sets `patches_from_file` to true. The default is false.
  With counts present, node.info reports the counts and digest in `runtime_patches`, with source
  `status_file` for a file and `boot_line` for supervised output. Without counts the source is
  `unknown` and the other fields are null. A packaged summary alone supplies neither a running
  version nor models.
- RH-10 A parity string with an unknown part equals nothing, itself included: such a node refuses a prepare and is
  refused as a target (`runtime_parity`).

## 5. Bindings and environment

- RH-11 The host passes the node's bindings at start: `NodeOptions.bindings = {model_profiles: [{profile, handle}],
  workspace_paths: [{id, path}], hooks_dir}`. The core replaces its bindings table with them (absent keys are removed).
  The host derives `model_profiles` from the same file letta-code's profile mod reads, so a node has one bindings file.
  A change needs a node restart in v1.
- RH-12 `AgentRuntime.env` is the environment the runtime must have to serve the agent on this node, built by the core
  from its configuration and its bindings table:

  | key | value | present |
  |---|---|---|
  | `LETTA_LOCAL_BACKEND_DIR` | the node's backend directory | always |
  | `BAKEN_MODEL_PROFILE_BINDINGS` | compact JSON object `{"<id>": {"handle": "<handle>"}}`, keys sorted, where `<id>` is the `ModelProfile` binding name without its `profile/` prefix: the format of letta-code's `LETTA_MODEL_PROFILE_BINDINGS` file | when a `ModelProfile` binding exists |
  | `BAKEN_WORKSPACE_PATHS` | compact JSON object `{"<id>": "<path>"}`, keys sorted, from the `WorkspacePath` bindings | when a `WorkspacePath` binding exists |

  The hooks directory travels as `AgentRuntime.hooks_dir`, not in `env`. A host that starts one runtime per agent
  applies `env` to that process and writes `BAKEN_MODEL_PROFILE_BINDINGS` to the file it names in
  `LETTA_MODEL_PROFILE_BINDINGS`. A host whose App Server is one long-lived process for every agent
  (`LocalAppServerRuntimeHost`) cannot change that process's environment per agent: the platform sets it at launch
  from the same bindings, and the host checks `LETTA_LOCAL_BACKEND_DIR` (RH-1).
- RH-12a Such a host, when its core node is on, writes the profile mod's two files before every App Server spawn and
  launches that spawn with `LETTA_MODEL_PROFILES` and `LETTA_MODEL_PROFILE_BINDINGS` naming them, overriding what the
  process inherited. Its source is the same snapshot RH-11 derives `model_profiles` from: the operator's files the
  host's own launch environment names. The bindings file is byte for byte the `BAKEN_MODEL_PROFILE_BINDINGS` value of
  RH-12 for those bindings (`{}` when there are none). The catalog file keeps every catalog id with only the fields
  the mod reads, each kept only with the type the mod reads: `name` (string), `contextWindow` and `maxTokens`
  (positive numbers), `reasoning` (boolean), `input` (array of strings); keys sorted, compact. Neither file carries
  anything else: no `model_settings`, credential, header, URL or unknown field of the operator's files. The files
  live in a node-local directory of the host (desktop: `~/.letta-mobile/runtime/model-profiles`; the headless
  wrapper: `runtime-profiles` in its core node directory) and are replaced atomically. When a write fails the spawn
  gets both variables blank, so no profile resolves rather than a stale one. With the core node off the host writes
  nothing and the App Server inherits the operator's variables unchanged.

## 6. Flag

- RH-13 With the platform's core flag off, the library is not loaded, no lock is taken and the gate is `Ungoverned`.

## 7. Fixture

`runtime-host-v1.json`:

- `runtime_info`: a host's letta-code version, boot summary and patch ids, and the `RuntimeInfo`, parity string and
  node.info `runtime_patches` they give. Read by the Kotlin `CoreRuntimeInfoFixtureTest` (boot summary to
  `RuntimeInfo`) and the Rust `runtime_host_fixture` test in core-node (`RuntimeInfo` to parity and node.info).
- `runtime_env`: a backend directory and a bindings table, and the exact `AgentRuntime.env` the core builds. Read by the
  Rust `runtime_host_fixture` test.
- `checkpoint`: the conversations in flight for an agent and whether the host checkpoint succeeds, with its failure
  text. Read by the Kotlin `TrackedRuntimeTurnControlTest`.
- `gate_decisions` pairs each core gate with the placement and refusal seen by the node whose ID is 32 bytes
  of `0xaa`. A null refusal admits new input. A null placement means the node has no log for this agent.
- `continuations` covers commands for an existing turn while the holder moves the agent.
- `parity` compares known and unknown runtime identities at prepare time.
- `cron_fence` pairs a fence state (`closed`) and an RH-3 gate decision (`admission`: `admit`, `refused` with the
  refusal's placement `state`, or `unavailable`) with the fence's answer (RH-3b.3). Read by the Kotlin
  `CronPlacementFenceTest` and by the Node `patch-loader-cron-placement` test, whose fake fence serves these answers.
