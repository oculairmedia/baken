# letta-code runtime patches

`letta-code-patch-register.mjs` is passed to the Meridian App Server as
`NODE_OPTIONS=--import=file://…/letta-code-patch-register.mjs`; it registers
`letta-code-patch-loader.mjs`, which rewrites the deployed `letta.js` bundle at load time
(the `lcp-*` patches; the boot log reports `lcp-patches applied=N skipped=M ids_sha256=<hex>`).

## Boot summary and status file

`ids_sha256` is the lowercase hex sha256 of the applied patch ids, sorted and joined with `\n`. A
patch id is the step's name in the loader's `PATCH_STEPS`; a step that lands several units reports
`<id>`, `<id>#2`, ... so the list always has `applied` entries. Two App Servers with the same
digest applied the same patches; `node.info` reports it as `runtime_patches.patch_ids_sha256`.

With `LETTA_PATCH_STATUS_FILE` set, the loader also writes the same summary line (without the
`[letta-code-patch]` prefix) to that file, replacing it through a rename. The wrapper reads it with
`--runtime-patch-status-file`, because a separate `baken-iroh-wrapper` unit cannot see the App
Server's stderr. The repository units use `/run/baken-appserver/lcp-patches.status`: systemd
removes that runtime directory when the App Server stops, so a summary from an earlier boot is never
read. A write failure only logs a `WARN`; the App Server still starts. Tests:
`test/patch-loader-ids-digest.test.ts`.

## Bundle parity

The patches apply to exactly one file: `LETTA_CLI_PATH_REAL`. Any child process that loads a
different `@letta-ai/letta-code/letta.js` (a `letta` resolved from PATH to a self-updated global
install, a stray symlink) runs UNPATCHED, which used to happen with no boot summary at all. The
loader now logs, once per stray bundle per process:

```
[letta-code-patch] ERROR: bundle mismatch: this process loaded <path> instead of the pinned LETTA_CLI_PATH_REAL=<pin>; …
```

Setting `LETTA_PATCH_STRICT_PATH=1` in the service env makes the loader refuse to load the wrong
bundle at all (the child dies at module load instead of running unpatched).
`scripts/deploy/letta-code-host-cutover.sh` checks the same parity during a cutover: the `letta`
the service PATH resolves must be the pin, and under the service's `NODE_OPTIONS` +
`LETTA_CLI_PATH_REAL` its `--version` output must carry `lcp-patches applied=<expected> skipped=0`.

Moved on 2026-11-04 from the deprecated `letta-code-parallel` repo
(`oculairmedia/letta-code-admin-shim`, `admin-shim/scripts/`), byte-identical to its deployed
commit `6354a12`. The deployed host still loads the old path until `/etc/baken/appserver.env`
is repointed and `baken-appserver` restarted.

## Host install

Install both `.mjs` files from a main commit into an immutable directory and point `current` at it,
the same shape as wrapper releases; `NODE_OPTIONS` loads `…/runtime-patches/current/`:

```bash
REL=/opt/baken/runtime-patches/$(git rev-parse --short=9 HEAD)
install -D -m 0644 -t "$REL" scripts/appserver/runtime-patches/letta-code-patch-{register,loader}.mjs
ln -sfn "$REL" /opt/baken/runtime-patches/current
systemctl restart baken-appserver   # then confirm `lcp-patches applied=N skipped=0`
```

Model profiles also need the mod in the node's config dir, see [Model profiles](#model-profiles).

The desktop and Android runtimes ship the same files and need no install step. The desktop
bundles them in `lcp-runtime-patches/` beside `letta-code-runtime`, registers the loader through
`NODE_OPTIONS`, and writes the boot summary to `~/.baken/runtime/lcp-patches.status`. The
Android asset build applies the loader's steps to letta.js before shipping it and fails when any
step is skipped; the summary ships beside letta.js as `lcp-patches.status`. Both copy
`mods/profile-provider.mjs` into letta-code's global mods directory before each start
(node.info `runtime_patches` has the details).

## Tests

The tests verify the patches against the deployed bundle (`LETTA_CLI_PATH_REAL`, else the newest
`/root/letta-code-*`). They need Node 24 and `tsx`:

```bash
cd scripts/appserver/runtime-patches
LETTA_CLI_PATH_REAL=/root/letta-code-<version>/node_modules/@letta-ai/letta-code/letta.js \
  node --import tsx/esm --test --test-concurrency=1 test/*.test.ts
```

## Live turn identity and conditional stop

`lcp-stop-background-bash` releases local workers after listener close. Background
Bash uses its own TERM then KILL (2 s) handler. Local subagents receive an
interrupt without a forced group kill. Node drains writes naturally; there is
no absolute deadline for an unresponsive worker or slow storage.

The 0.34.98 pin with this patch set reports `applied=64 skipped=0` and
`ids_sha256=8f361f526812a0f9cf1902f1a2e81a6a1d3f1b7eb2ab028a6d255c6263a82759`.

`agentMessageTurns` routes local SendAgentMessage calls through the App Server's normal
WebSocket handler. Both processes must run as the same uid with the same temporary directory
and backend path. Each generation has its own socket in a private directory below `os.tmpdir()`.
Retries use the original socket and message ID only. After sending, an uncertain result is
`unconfirmed`, never detached retry. Before sending, connection failure uses the existing launcher.

A target whose permission mode differs from the detached launch (default `unrestricted`,
unless overridden in settings) also falls back before sending. This preserves the old permission
behavior but open apps may miss these turns. Worker targets and plain `-p --conv` remain
headless. Restart the server with the new loader before updating workers. Roll back workers
first, then restore the old loader and restart the App Server.

`firstSetupIdentity` recognizes repeated setup tags before inserting a local agent.

`providerLoginFailure` stops retries when the local provider rejects credentials, even when
the adapter labels the 401 retryable. A known non-401 status always takes precedence over the body. Stored OAuth credentials still refresh before inference.

On the 0.34.98 pin, `lcp-turn-identity` exposes the current lifecycle lease UUID as
`loop_status.turn_id` (including the loop snapshot emitted during `sync`) and as the
live `turn_finished.turn_id`. Both carry `client_message_ids` consumed so far. The
live probe covers the model, tool approval classification and execution, and steering
spanning two runs. This is an in-process identity, not a restart recovery token.

`lcp-conditional-turn-abort` accepts `abort_message.turn_id`. If supplied, it takes
precedence over `run_id`, and is compared synchronously before cancellation. A mismatch
never falls back to backend cancellation. Legacy abort behavior is unchanged when
there is no `turn_id`. Require `app_server_info_response.capabilities.turn_authority_v1`
before enabling the protocol: an unpatched server ignores the additional abort field
and may cancel the active turn. The capability is withheld if identity, abort or outcome
patches miss their anchors.

`turn_outcome` requires a subscribed runtime, a request ID and exactly one of `turn_id`
or `client_message_id`. It never invokes sync, replay or the queue pump. A sibling of
the native input-disposition ledger retains the last 512 writes by distinct turn,
with a 2 MiB total ceiling; it uses a flushed temporary file and atomic rename. A live
lease with a matching record is `running`; a committed terminal is `finished`, including
user cancellation. An ambiguous ID, corrupt or missing record, or undecided prior-process
record is `unknown`. Native recovery can start a new lease or synthesize a terminal, and
neither currently supplies a proven link to the old lease, so the patch does not infer
`interrupted` or change a recovery-synthesized terminal ID.

The scheduler belongs to the App Server process after initial connection setup, holds
its own scheduler lease, and ticks once a minute. `lcp-detached-cron-turn` lets a pure
cron queue use the process transport even when no client can receive frames; it does
not relax the transport gate for queued user input.

## Live subagent tokens

A LOCAL subagent reported `total_tokens` only when it finished: the sole writer was
`handleResultEvent`, on the final result envelope, so the Background tasks card showed no
tokens while a local subagent ran (external coding-agent workers already report live through
`updateSubagent`).

| Patch | Effect |
| --- | --- |
| `agentMessageTurns` | Admit local agent messages through the serving process with generation-pinned retries. |
| `lcp-live-tokens` | The per-step `usage_statistics` messages in the subagent child's stream-json (one per model call, `step_count: 1`, that call's tokens) are summed into a `usageTokens` field on the per-subagent stream state and published through the same `updateSubagent(subagentId, { totalTokens })` call the result envelope uses, so the card shows a running total while the subagent runs. Only the number is read; the event object is never stored. The store write never goes below the reported total (a retried subagent reuses the id with fresh state), and the final result envelope still overwrites unconditionally at completion. |

| `lcp-abort-orphaned-run` | Allows aborting a backend run when the listener has lost its turn lifecycle. Cancellation is scoped to the conversation and optional run ID; an unconfirmed cancellation returns false. |
| `lcp-lean-subagent` | Custom subagent frontmatter controls for lean workers. `skills: none` launches the subagent with `--no-skills` and preloads nothing (instead of a skill named "none"); `harnessTools: none` drops the injected `SendAgentMessage` and `Agent` tools. Omitting either keeps current behaviour; builtin subagents are unchanged. |
| `lcp-subagent-model-settings` | Custom subagent frontmatter `contextWindow`, `maxOutputTokens` (positive integers) and `reasoning` (`none`, `minimal`, `low`, `medium`, `high`, `xhigh`). Invalid values fail the definition load. The parent passes them in `LETTA_SUBAGENT_MODEL_SETTINGS`; the child applies them after taking its turn lock and before its first turn, to its conversation or, when it runs in its agent's `default` conversation, to that agent. The output limit is merged into the stored `model_settings` because the local backend's update helper drops `max_output_tokens`. |
| `lcp-subagent-no-tools` | Custom subagent frontmatter `tools: none` gives the subagent zero tools: it launches with `--tools ""`, which the child applies to its built-in registry, external tools and mod tools. Previously an empty tool list parsed to "all" and no `--tools` was passed. An omitted or blank `tools` still means every tool; a named list launches as before. Measured through the real `Agent` tool: 2,290 input tokens per turn with `tools: none`, 2,623 with `tools: Read`. |

## Scheduled cron turns follow placement

The `lcp-cron-placement` patch makes letta-code's own scheduler ask the host's cron fence
(runtime-host-v1 RH-3b) before it queues a cron occurrence and again before that occurrence starts
a turn, and settle it when its turn ends or it leaves the queue. The host announces the fence in
`<backend>/.baken-cron-fence.json`; with no announcement (no core node, or a dead host) every
occurrence fires as before. A refused occurrence is skipped and recorded in the task's run log with
reason `not_holder`, `moving` or `placement_unavailable`; it is never caught up. The patch adds one
to the boot count. Tests: `test/patch-loader-cron-placement.test.ts`.

**Deploy the patch and the fence-announcing host together** (RH-3b.7). The host side lives in the
wrapper, desktop and Android builds that carry `CronPlacementFence` / `CronFenceServer`. A runtime
with this patch under an older host finds no announcement and admits every occurrence (ungoverned,
as before); an older runtime under a new host never asks the fence. Cron turns follow placement only
once both are rolled out, so stage the loader and the matching host build in the same cutover.

## Conversation create reads its memory in one batch

The `lcp-memory-batched-read` patch uses one `git cat-file --batch` process for projected Markdown
files. The 0.34.98 collector uses the revision selected by `rev-parse`, keeps the original signal
and runs the batch asynchronously. The older synchronous collector uses `HEAD`. If Git fails,
a frame is malformed, or the output exceeds 32 MiB, the original per-file reads handle the request.
Missing and oversized blobs also use the original read path and retain that runtime's error behavior.
The tests in `test/patch-loader-memory-batched-read.test.ts` exercise both memory formats.

`lcp-live-tokens` adds one to the boot count. The tests, including a 1,000-lifecycle
retention check, are in `test/patch-loader-live-tokens.test.ts`.

The other half of `lcp-subagent-no-tools`'s criterion — a parent's explicit named `tools:` list is
an exact allowlist over the child's FINAL composed registry, MCP/mod/harness tools included — needed
no patch on 0.34.70: the parent keeps non-bundled names (the settings `clientToolset.include` path
rejects them with `Unknown bundled client tool`, which is why the frontmatter list is the only way
to name an MCP or mod tool), and the child's execution snapshot (`capturePreparedToolExecutionContext`)
filters its built-in registry, external tools and mod tools by the `--tools` allowlist (the same
filter the per-input `client_tool_allowlist` reaches). `test/patch-loader-subagent-tool-allowlist.test.ts`
pins that behaviour against the deployed bundle, so a letta-code upgrade that unwires any of the
three filters, or makes the parent reject a non-bundled name, goes red there first.

## Host-neutral agent store

Agent state replicates between nodes in both directions, so these patches make the local store
write the same bytes on every machine, with no translation step:

| Patch | Effect |
| --- | --- |
| `lcp-conversation-uuid` | `LocalStore.nextConversationId` mints `local-conv-<uuid>` instead of a backend-wide counter. |
| `lcp-ui-msg-uuid` | `nextLocalMessageId` mints `ui-msg-<uuid>`. Readers match ids by equality or by the `ui-msg-` prefix; the only numeric parser, in the pre-pi transcript migration, reads a uuid suffix as 0. |
| `lcp-memory-lf` | Every memory-repo prepare sets `core.autocrlf=false` and, if the repo has no `.gitattributes`, writes `* text=auto eol=lf` and commits it once (new repos carry it in the init commit). Git failures are logged, never fatal. |
| `lcp-session-cwd` | The `messages.jsonl` session line records `LETTA_WORKSPACE_ID` instead of the App Server's absolute cwd, and leaves `cwd` out when the variable is unset. |
| `lcp-agent-description` | The default agent description is `Letta Code agent`, without the creating host's path. |
| `lcp-memory-dir-token` | The agent-info reminder shows the literal `$MEMORY_DIR` instead of this node's absolute memory root. |

`LETTA_WORKSPACE_ID` (optional) is a host-neutral name for the node's workspace, set in the App
Server environment next to `NODE_OPTIONS`. They add six to the boot count. The tests are in
`test/patch-loader-host-neutral.test.ts`.

Skills and per-agent settings:

| Patch | Effect |
| --- | --- |
| `lcp-memory-dir-expand` | File tools (Read, Write, Edit, Glob, Grep and the rest of `expandPathArgs`' list) expand `$MEMORY_DIR`, `${MEMORY_DIR}` and `$LETTA_MEMORY_DIR` to the running agent's memory root. Stock letta-code expands them only from the App Server's own environment, where they are unset, so a literal `$MEMORY_DIR/...` path resolved against the cwd. An environment that already sets them wins. |
| `lcp-skill-dir` | Skill content (`<SKILL_DIR>`, `${CLAUDE_SKILL_DIR}` and the `Skill directory:` line, all persisted in the `<skill_content>` tool result) names a skill under the agent's memory root as `$MEMORY_DIR/skills/<name>`. It applies only together with `lcp-memory-dir-expand`. Bundled, global and project skills keep their install path: that is history, not agent state, and no node acts on another node's install path. |
| `lcp-system-prompt-tracking` | Whether the agent's system prompt is a managed preset (preset, hash, letta-code version) or custom moves from the node-local `settings.json` into the agent record as `system_prompt_tracking`, so it replicates. The getters read the record first and fall back to `settings.json`, copying an existing entry into the record on first read. The setters still write `settings.json` too, so tracking a node set itself survives a rollback on that node; a node that only received the tracking through the record has no `settings.json` entry, and after a rollback its stock getters read the prompt as custom and stop upgrading it (copy each agent's `system_prompt_tracking` into that node's `settings.json` before reverting the loader if that matters). Every node that shares agent state must run the loader with this patch before the replicated field is relied on: stock `normalizeAgentRecord` rebuilds the record from a whitelist, so a node without it drops `system_prompt_tracking` on its next save of that agent. Local backend only. |

The `memfs` flag in `settings.json` `agents[]` stays node-local: on the local backend it holds no
intent of its own. The opt-out is the replicated `memfs:disabled` tag (written by `create_agent`
with `memfs: false`, next to the flag), which `LocalBackend.isMemfsEnabledForAgent` reads
directly, and the flag is otherwise refilled from the node's process state
(`isMemfsEnabledOnServer`) when a memory command runs. Until then a node can read it as unset,
which is a stale cache rather than lost state. These three patches add three to the boot count. The tests are in
`test/patch-loader-host-neutral-skills.test.ts`.

## Model profiles

Replicated agent and conversation records store a model profile handle, `profile/<id>`, never a
provider handle. Each node maps the profile to its own provider handle at turn time; nothing is
written back. Two pieces do this:

| Piece | Where it lives | Replicates? |
| --- | --- | --- |
| `mods/profile-provider.mjs` (letta-code mod) | `$LETTA_CONFIG_DIR/mods/profile-provider.mjs` on every node | No: node-local |
| `lcp-model-profile` (runtime patch, one counted patch, eight anchors applied together) | in `letta-code-patch-loader.mjs` | No: node-local. The user cap field it writes, `lcp_user_context_window_limit`, replicates with the record |
| Profile catalog, `LETTA_MODEL_PROFILES` | any path, named in the App Server environment | Yes: shared, the same on every node |
| Profile bindings, `LETTA_MODEL_PROFILE_BINDINGS` | any node-local path, named in the App Server environment | No: node-local, never replicated |

The mod registers a pi provider named `profile` with one model per catalog entry, so
`profile/<id>` passes letta-code's handle normalisation, persists as written, shows in
`list_models`, and gets its write-time defaults from the catalog. It also installs the resolver
that `lcp-model-profile` calls at the head of `resolvePiModelForAgent`, the single site where a
stored handle becomes a provider, model and auth (turns, context preflight, compaction and
summaries). The bound real handle then resolves in-process, with that provider's own auth,
quirks and real model id. Install the mod only in the node-local `$LETTA_CONFIG_DIR/mods`, never
in an agent's memfs `mods/` directory: that one replicates, and its mods do not get the
providers capability.

Catalog (shared):

```json
{
  "main": { "name": "Main", "contextWindow": 200000, "maxTokens": 16000, "reasoning": false, "input": ["text"] },
  "fast": { "name": "Fast", "contextWindow": 64000, "maxTokens": 4096 }
}
```

Every field but the key is optional (defaults: name = id, contextWindow 128000, maxTokens 8192,
reasoning false, input `["text"]`).

Bindings (node-local):

```json
{
  "main": { "handle": "anthropic/claude-opus-5-5" },
  "fast": { "handle": "lmstudio/qwen3-30b", "model_settings": { "context_window_limit": 32000 } }
}
```

`handle` is a provider handle this node can serve. `model_settings` (optional) is laid over the
stored settings for this node only. The stored `provider_type`, `context_window_limit` and
`max_tokens` are write-time defaults for the profile provider, so they are dropped before the
overlay and the real provider derives its own; other stored settings (reasoning, temperature)
are profile-level intent and are kept.

**The user's context cap.** `/context-limit` (alias `/set-max-context`) stores the cap in the
same `context_window_limit` that every model switch fills with the catalog default, so the stored
value cannot be trusted on a profile turn. `lcp-model-profile` therefore also writes the user's
cap to its own field, `lcp_user_context_window_limit`, in the conversation record (the agent
record for the default conversation), next to the stock field, which is still written as before.
On a profile turn the effective window is the smallest of: the user's cap, the binding's
`model_settings.context_window_limit` if it sets one, and the bound model's own window. With no
user cap the turn runs exactly as before (the binding's window, or the bound model's). The field
is valid only while the stock field holds the same value: a reset (`/context-limit` with no
value) removes it, and so does any later write that stores a different window there (a model
switch to another default), so the cap is lost exactly when letta-code loses it today; a switch
that keeps the stored window keeps the cap. Non-profile conversations are untouched: their turn
settings never carry the field. Local backend only.

**Every node that shares agent state must run a loader with this change before a profile is
bound.** Stock `normalizeAgentRecord` rebuilds the agent record from a whitelist, so a node
without it drops the default conversation's cap from the agent record on its next save of that
agent. Conversation records keep unknown fields, but a stock node that rewrites
`context_window_limit` leaves a stale cap behind; the reader ignores the field whenever it differs
from the stock field, so a stale cap never applies.

Failure is loud, never a silent fallback to another provider: a `profile/<id>` turn throws when
the mod is not installed (no resolver), when the profile has no binding on this node, or when a
binding points at another profile. If the patch itself fails open, the mod's provider points at a
dead address and the turn fails there.

**Write profile handles only through the App Server** (`runtime_start` `create_agent`,
`update_model`). The App Server loads mods before it handles any model write. `letta model set`
and `letta model list` do not load mods and reject the handle, and headless mode (`letta -m
profile/<id>`) loads mods after it handles `-m`, so it persists a mangled handle
(`openai/profile/<id>` with `provider_type: "openai"`).

`lcp-model-profile` adds one to the boot count; its anchors apply together or not at all. The
tests, including a two-node App Server contract test with fake upstreams, are in
`test/patch-loader-model-profile.test.ts`; the user cap tests are in
`test/patch-loader-model-profile-user-cap.test.ts`.

`lcp-list-image-pointers` replaces large image bodies with message and part references only when the caller sets `lcp_inline_image_limit`. Remove the query field to restore inline responses.
