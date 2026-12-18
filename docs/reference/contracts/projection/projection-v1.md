# Projection v1: the letta-code store as log payloads, and back (R2)

Status: normative for `core-projection`. Tightens C1 §3.5 and §6 and log-v1 R-20 to R-23; the H1 split is
bead d0oir.27. Amendment A1 (store_format 1, amended in place: no node has held a real agent log yet) gives every
backend entry a class, makes blocked, oversize and unclassified files findings, and classifies every field letta-code
0.34.70 writes in the two replicated records; its refusal rules A1-9 to A1-11 are in placement-v1 P-31 (`path_conflicts`,
`refused.detail` and the install guard follow the exporter rules in later changes). Fixtures: `projection-v1-store.json` (a letta-code 0.34.70 local-backend
store for one agent, with one entry of every kind the live host store holds and the expected class of each) and
`projection-v1-expected.json` (its checkpoint manifest and refs). Regenerate the expected file with
`BAKEN_REGEN_FIXTURES=1 cargo test -p core-projection`.

## 1. Files, never internals

- P-1 The projection reads and writes letta-code's local-backend **files**. It never calls letta-code, never reads its
  memory, and never rewrites a replicated byte (L12).
- P-2 Paths are backend-relative, `/`-separated, and obey log-v1 R-20.

## 2. Layout (store_format 1) and the H1 split

- A1-1 Every backend-relative path has exactly one class. The first matching row wins.

| Path | Class |
|---|---|
| `agents/<b64url(agentId)>.json` | replicated, `file_put` |
| `conversations/<b64url(key)>/conversation.json` | replicated, `file_put` |
| `conversations/<b64url(key)>/messages.jsonl` | replicated, `file_append` (E1) or `file_put` |
| `conversations/<b64url(key)>/blobs/<name>` (not an operating-system metadata name, see `housekeeping`) | replicated, `file_put` |
| `reflection-settings/<agent>.json` | replicated, `file_put` (A1-3) |
| `meridian/agent-metadata/<agent>.json` | replicated, `file_put` (A1-3) |
| `memfs/<agentId>/memory/.git` objects, refs, `HEAD`, `packed-refs` (or `memfs/<agentId>/.git`) | replicated as `git_objects` and `git_ref` only |
| memfs `.git/hooks/*` | node-local, `git_hooks` (I3) |
| memfs `.git/config`, `.git/index`, other `.git` files (`letta-memory-layout-policy`) | node-local, `git_local_state` (I3, I4) |
| the memfs working tree | node-local, `working_tree`: checked out from refs |
| `conversations/*/system-prompt.json`, `conversations/*/manifest.json` | node-local, `cache` |
| `conversations/*/_real-times.json`, `_real-times.jsonl`, `_otid-map.json`, `messages.jsonl.<suffix>` | node-local, `legacy_sidecar` |
| `approvals.json`, `permissions.json`, `ws-token` | node-local, `grants` (X3: re-authorized on the target, never copied) |
| `settings.json`, `bindings.json`, `providers/*`, `mods/*`, and a root-level `variables-<id>.json` (a non-empty `<id>`) | node-local, `settings` |
| `secrets/*` at any depth: `secrets/local-agent-secrets.json`, `secrets/mcp-oauth/<sha256(service)>/<key>`, `<key>.backend`, `<key>.lock` and their temporary files `<path>.<uuid>` | node-local, `credentials` (never replicated, never exported) |
| `runs/*`, `search/*`, `mobile-conversation-cursors/*`, `state.db` (and its `-wal`, `-shm`, `-journal`) | node-local, `runtime` |
| `.baken-node.lock`, `.baken-cron-fence.json`, `.baken-desktop/*`, `.shim-server-id`; any segment starting `.trash-`, containing `.bak` or ending `.tmp`; any segment named `.DS_Store`, `Thumbs.db` or `desktop.ini` (operating-system metadata, any case) | node-local, `housekeeping` |
| anything else | unclassified |

`<agent>` is the base64url (no padding) of the agent id; a name that starts `agent-` is read as the id itself. What is
known of each spelling: `meridian/agent-metadata/` is written by the Kotlin node's `AgentMetadataSidecar`, in base64url
only. No letta-code bundle (0.34.39, 0.34.64, 0.34.70) writes `reflection-settings/`: 0.34.70 keeps an agent's reflection
settings in `settings.json` (`reflectionSettingsByAgent`), so the writer of the host's `reflection-settings/` entries and
their spelling are unverified until the host-store check of stage H0 records them; both spellings are accepted until then.
Why each entry the exporter used to pass over is in its class:

| Entry | Class | Reason |
|---|---|---|
| `approvals.json` | grants | Pending tool approvals and their answers on this node. A move quiesces first (X2), and the target asks again: a grant is never copied (X3). |
| `ws-token` | grants | The local App Server issues this WebSocket capability at the backend root. Each host keeps its own file through a move. |
| `permissions.json` | grants | The permission mode and allow rules this node's user granted. Re-authorized on the target (X3). |
| `meridian/agent-metadata/<agent>.json` | replicated | Agent `metadata` (avatar style, mascot) the App Server drops; it is the agent's own state and moves with it. Any other `meridian/` path is unclassified. |
| `reflection-settings/<agent>.json` | replicated | The agent's reflection trigger, step count, merge rules and model. It is the agent's own state and moves with it. |
| `secrets/*` | credentials | letta-code keeps MCP OAuth entries here (0.34.98 writes them on any MCP OAuth set, even when a keychain holds the secret) and, on hosts without a keychain, `local-agent-secrets.json` (0.34.70). Credentials stay on the node that holds them; the target signs in again. Left unclassified, one MCP login would put `U:secrets/` in `h1_violations` and refuse the move of every agent on the node (`PrepareRefusal::H1Violations`). |
| `variables-<id>.json` | settings | letta-code's local variables store writes it at the backend root (0.34.70 and 0.34.98). Node-local configuration, never replicated. |
| `mobile-conversation-cursors/*` | runtime | A device's read position per conversation, kept by this node for its clients. Rebuilt from the feed (M5). |
| `runs/*` | runtime | Run records of turns this node executed. Not moved in v1 (D9); whether letta-code resumes a conversation without them is checked by the two-node move check. |
| `search/*` | runtime | A search index over this node's transcripts; it rebuilds. |

- A1-2 A holder that finds an unclassified path in a scan reports `U:<path>` once per path in the checkpoint's
  `h1_violations`. It does not export the file. The scan covers the backend's top level, `agents/`, `memfs/` (its
  direct entries), `reflection-settings/`, `meridian/` and the conversation directories of the agents it exports. It
  does not descend into a node-local directory (`runs/`, `search/`, `mobile-conversation-cursors/`, `providers/`,
  `mods/`, a housekeeping name) or a memfs repository, where every path has a class. A directory that no row can match
  below is reported once as `U:<dir>/` and not descended into.
- A1-2a The backend audit reports one orphan finding, `O:conversations/<dir>/`, for a default conversation
  whose agent record is absent, or a named conversation whose record is missing, unreadable or lacks a
  resolvable owner. An explicit `agent_free: true` with no agent is valid and stays local. The audit fails
  on orphans even when there are no agent records. It never deletes files or assigns them to another agent.
  Orphans have no owning checkpoint and do not block moves of unrelated agents. Each scan resolves ownership
  afresh, so a repaired conversation returns to its owning projection.
- A1-3 The two per-agent settings files belong to the agent their name encodes; a subagent's belong to its tree agent's
  log, as its record does (P-5). Install refuses a log that carries a settings file whose owner is not an agent of the
  log's tree (A1-11), so one agent's log can never replace another agent's settings.

### 2.1 Record fields

- A1-13 The two replicated records are exported as bytes (P-1): a field is never stripped, added or rewritten. Each
  field letta-code 0.34.70 (with the repo's lcp patch set) writes has one of these classes (reviewed again at 0.34.98: no
  record-field changes):
  - `neutral`: the same on every host as written (an id minted globally unique, a timestamp, the agent's content);
    never linted.
  - `profile` (I2): a model name; it must start `profile/` and resolves per node through a `model_profile` binding
    (store-v1 §5). Linted (E5).
  - `follows_model` (I2): write-time defaults derived from `model`; they are host-neutral when `model` is a profile,
    because the profile catalog is the same file on every node (A1-12). Not linted on their own.
  - `path` (I5): free text that must not carry an absolute host path; a workspace is named by its id and resolved
    through a `workspace_path` binding. Linted (E5).
  - `owner` (P-5): decides which agent tree's log carries the file.

  Node-local values (provider handles, credentials, the device id, the backend path) are never fields of these
  records: they live in `settings.json`, `providers/*` and the bindings. A field this table does not name replicates
  as content; the table is reviewed on every letta-code pin bump.

Agent record, `agents/<b64url(agentId)>.json` (`createLocalAgentRecord`, `normalizeAgentRecord`, `updateAgent`):

| Field | Class | Reason |
|---|---|---|
| `id` | neutral | `agent-local-<uuid>`, minted once (I1). |
| `name`, `system`, `tags`, `hidden`, `compaction_settings` | neutral | The agent's content. `system` is content and not linted (A1-6); the `memfs:disabled` tag carries the memory opt-out. |
| `description` | path | Defaulted to `Letta Code agent created in <cwd>` by stock letta-code; `lcp-agent-description` drops the path. |
| `model` | profile | The default model. |
| `model_settings` (`provider_type`, `context_window_limit`, `max_tokens`, `max_output_tokens`, `parallel_tool_calls`, `reasoning`, `reasoning_effort`, `thinking`, `verbosity`) | follows_model | Defaults from the model's catalog entry; under a profile `provider_type` is a client-side default resolution ignores (the H1b spike). |
| `lcp_user_context_window_limit` | follows_model | The user's context cap (`lcp-profile-user-cap`); dropped when it no longer equals the window. |
| `system_prompt_tracking` (`preset`, `hash`, `version`) | neutral | The system prompt preset, moved out of the node-local `settings.json` into the record (`lcp-system-prompt-tracking`). |
| `llm_config` | follows_model | Legacy, read once to derive `model` and `model_settings`, then dropped at the next write. |

Conversation record, `conversations/<b64url(key)>/conversation.json` (`createLocalConversationRecord`,
`updateLocalConversationRecord`, `createEphemeralConversation`):

| Field | Class | Reason |
|---|---|---|
| `id` | neutral | `default`, or `local-conv-<uuid>` (`lcp-conversation-uuid`). A counter id `local-conv-<n>` from an unpatched runtime is legal (A1-5); the hazard it carries is a path collision, refused by `path_conflicts` (placement-v1 P-31). |
| `agent_id` | owner | The owning agent. `null` with `agent_free: true` marks an agent-free conversation: no agent tree owns it, so no exporter carries it in v1. |
| `agent_free`, `parent_agent_id`, `is_subagent` | owner | How the owner is found; ids only. |
| `archived`, `archived_at`, `created_at`, `updated_at`, `last_message_at`, `summary`, `hidden`, `tags`, `name`, `system` | neutral | The conversation's content and timestamps (UTC ISO-8601). |
| `in_context_message_ids` | neutral | `ui-msg-<uuid>` (`lcp-ui-msg-uuid`) or the older per-conversation `ui-msg-<n>`; lookups are scoped by conversation. |
| `model` | profile | The per-conversation override; `null` or absent inherits the agent's. |
| `model_settings`, `context_window_limit`, `lcp_user_context_window_limit` | follows_model | As on the agent record. |

- A1-12 A replicated record's `model` is `profile/<id>`. The profile catalog is the same file on every node; each node
  binds a profile to a provider handle in node-local config, passed to the core at start (runtime-host-v1 RH-11).
- P-3 The conversation key is `default:<agentId>` or `conversation:<id>`; the directory name is its base64url (no padding).
  Readers also accept padded and standard base64.
- P-4 **Repository names.** A `git_objects` / `git_ref` payload's `repo` is the repository's backend-relative directory
  (`memfs/<agentId>/memory`, letta-code's layout, or `memfs/<agentId>`). C1's example value `"memfs"` cannot tell a tree
  agent's repository from its subagents' (they ride in the same log), so v1 names the directory. A materializer writes
  only repositories whose name starts `memfs/<agent>`.
- P-5 **Scope.** An exporter exports one agent tree: the tree agent and its subagents. A default conversation belongs to
  the agent its key names; another conversation to the `agent_id` (or `agentId`) in its `conversation.json`; a
  conversation whose owner is unknown is not exported yet.

## 3. Exporter (holder only)

- E1 A transcript is exported up to its last `\n`. If the file grew and the exported prefix (length, BLAKE3) is unchanged,
  the new complete bytes are a `file_append` at the exported length; any other change is a `file_put` of the complete
  prefix. A new transcript is a `file_put`. A torn last line waits for its newline.
- E2 One scan is one batch, appended in one store transaction: files first, then per repository `git_objects` before the
  `git_ref`s that need them. A deleted replicated file is a `file_delete`.
- E3 For each ref that differs from the log (and a detached `HEAD`), the objects reachable from the new tips that the log
  does not hold, as raw uncompressed content; traversal stops at an exported commit. Objects are byte-exact as
  committed. `git_objects` payloads hold at most 4 MiB of object bytes each. A ref gone from disk is a `git_ref` with
  `new_oid` null. A symbolic `HEAD` that changed is a `git_ref {name: "HEAD", symref}`.
- E4 Checkpoints are written by the node (node-v1 §5): `manifest` and `refs` are the log's fold of what was exported, never
  a fresh disk read, so a torn transcript tail never reaches a manifest.
- E5 Agent and conversation records are linted before export (A1-6): `model` must start `profile/` (I2); `cwd`,
  `description`, `memory_dir`, `memoryDir` and `MEMORY_DIR` hold no absolute host path (I5). `system` and transcripts
  are content and are not linted. A finding is `I<n>:<path>:<field>`. The record is still exported. A1-5: I1 is
  withdrawn as a lint; conversation ids are not linted.
- E6 Every payload's bytes (file content, appended bytes, git object content) pass the deny-scanner: provider key shapes
  (`sk-ant-…`, `sk-…`, `ghp_…`, `xox?-…`, `AKIA…`), each only at the start of a token (at the start of the bytes or after
  a byte that is not a letter, digit, `_` or `-`, so the `sk-` inside `task-…` or `ask-…` is not a key), PEM private
  keys, `Authorization: Bearer|Basic …`, and the node's own binding values of 8 bytes or more. A hit blocks that export
  (it is reported, retried on the next scan and never appended) and is the finding `E6:<path>:<rule>`; a blocked
  repository exports none of its changes in that scan and its finding names the repository. A file's new bytes are scanned whole, before they are cut into parts (E8).
- E7 `runtime_parity` comes from node.info (node-v1 §6).
- E8 (A1-7) No `file_put` or `file_append` carries more than 4 MiB of content. A new file, or a rewrite, longer than that
  is a `file_put` of the first part followed by `file_append`s, in order, in the same batch; a transcript is cut at the
  last `\n` at or below 4 MiB, any other file at 4 MiB. A transcript line longer than 4 MiB is the finding
  `E8:<path>:too_large`: the parts before it are exported and the file waits there. A git object over 4 MiB is the
  finding `E8:<repo>:too_large` and blocks its repository like E6. A1-8: after a crash between parts, the next scan
  continues a transcript with a `file_append` at the exported length (E1's prefix check); any other file is put again.
  Known limit: a file over 4 MiB is one `file_put` and the `file_append`s after it, and `file_append` is not compactable
  (log-v1 R-61), so pruning never drops a superseded version of such a file: each rewrite of a large file that is not
  append-only keeps all its old parts in the log. Making that version prunable is a log-v1 change.
- E9 (A1-4) The exporter owns one findings list; the node copies it into each checkpoint's `h1_violations`, sorted and
  de-duplicated: `I2:<path>:model`, `I5:<path>:<field>`, `E6:<path>:<rule>`, `E8:<path>:too_large`, `U:<path>`. A
  finding stays until a later scan of that path is clean or the path is gone. Any finding refuses a move at prepare
  (placement-v1 P-31), and any finding in the quiesce checkpoint refuses it before `verified` (placement-v1 P-33), so a
  finding the in-flight turn raised after prepare still stops the move; failover takes over regardless and reports them
  (A1-11).
- P-6 The exporter keeps the log's view of the agent (the fold of everything exported). A new holder seeds it from the
  canonical line after materializing, so only later changes are exported. If appending a batch fails, the exporter is
  rebuilt from the log.

## 4. Materializer (on becoming holder, and in a move's verify)

1. Fold the canonical payloads in seq order (core-log's fold): `file_append` must start at the current length, `git_ref`
   must name the current old oid and an object already written. A path off the allowlist is skipped and reported as an
   alarm. An unknown kind below `0x8000` fails with `store_format_unsupported`; kinds from `0x8000` are skipped.
2. Write every file verbatim. For each repository: `git init` node-locally with `core.autocrlf=false`,
   `core.logAllRefUpdates=false` and `core.hooksPath` = the node's hooks directory; write every object as a loose object
   (its id is checked against its content); set the direct refs and `HEAD`; check the working tree out from `HEAD`.
3. Read the result back from disk: SHA-256 and length of every replicated file, and every repository's refs (`HEAD` only
   when detached). This is the backstop: verify compares it with the checkpoint's `manifest` and `refs` exactly, and any
   difference is a `verify_failed` with the per-file diffs.
4. Install swaps the staged agent into the live backend: each replicated file replaces its live copy; each repository
   directory replaces the live one. Node-local files in the live backend are left alone. A1-11: install refuses, before
   replacing anything, a path that would replace another agent's file, and a per-agent settings file whose owner (A1-3)
   is not an agent of the log's tree (P-5).

## 5. Divergence support

`diff_lines(inputs, canonical up to the fork, tail)` reports: each conversation a tail entry touched (`file_*` under its
directory, or `feed_append`), with the last message id of the canonical transcript at the fork (the last line whose `type`
is `message`, `message.id` else `id`) and its owning agent; each `refs/heads/<leaf>` the tail moved, renamed
`refs/heads/divergence/<n>-<claimant8>/<leaf>`; and each action the tail started without finishing.

## 6. Watching

The node watches the backend directory recursively (debounced, 200 ms by default). A burst that touched a replicated
file, an unclassified path (A1-2) or a repository's objects, refs, `HEAD` or `packed-refs` triggers one scan; node-local
paths never do. Some platforms also report the directory a write landed in: a directory counts by its own class
(A1-2's walk), so `runs/`, `search/`, `mobile-conversation-cursors/`, `providers/`, `mods/`, a memfs repository, a
housekeeping directory or a directory the scan descends into never triggers a scan by itself; only an unclassified
directory does. A path that is gone counts as a file unless a directory rule names it. A lost-events notice triggers a
scan too. The watcher only schedules scans; the scan reads the disk.

## 7. Libraries

| Need | Library | Where |
|---|---|---|
| git objects, refs, init, loose writes, checkout | `gix` 0.91 (`gix-worktree-state` checkout, the path its own clone uses) | `gitoxide.rs` only, behind `GitBackend` |
| file watching | `notify` 9 through `notify-debouncer-mini` 0.8 | `watch.rs` only |
| directory walks | `walkdir` | exporter, manifest |
| secret patterns | `regex` | `lint.rs` |
| base64url | `base64` | `layout.rs` |
| SHA-256, BLAKE3, git object ids | core-log's `hashes` (sha2, sha1, blake3) | everywhere |

Nothing shells out to `git`. The tests write memfs commits as raw objects through `GitBackend`, so they need no git
binary either.
