# FFI v1: the combined library and its exported surface (core-ffi)

Status: normative for `core-ffi` (`core/crates/core-ffi`) and the Kotlin adapter in sharedLogic
(`src/jvmAndAndroid/kotlin/ca/oculair/baken/data/node/core`). Builds on node-v1: everything behind the boundary is
core-node's. The runtime and binding model is core-architecture's §(c): one tokio runtime per node, listener plus
`TaskHandle` streams, two coarse foreign traits.

## 1. The library

- F-1 One shared library per platform ABI, `baken_core` (`libbaken_core.so`, `baken_core.dll`, `libbaken_core.dylib`),
  built from `core-ffi`, which links every core crate (the combined library, Mozilla's megazord). std, the allocator,
  tokio, iroh, automerge, samod and SQLite exist once per process. It replaces `iroh_ffi` and `automerge_jni` once the
  Kotlin callers move over; until then both kinds load side by side.
- F-2 Bindings are UniFFI, proc-macro style, at the exact version the workspace pins (`uniffi = "=0.33.0"`). The
  scaffolding is compiled into the library; the Kotlin is generated from the built library by the crate's own
  `uniffi-bindgen` binary (`--features bindgen`), so the generator and the scaffolding never disagree.
- F-3 Shipped builds use the `ffi-release` profile: `opt-level = "z"`, fat LTO, one codegen unit, symbols stripped,
  `panic = "unwind"` (a Rust panic in an exported call becomes an error in the caller instead of aborting the app).
- F-4 Targets: `x86_64-pc-windows-msvc` (desktop), and the four Android ABIs through cargo-ndk: `arm64-v8a`
  (`aarch64-linux-android`), `armeabi-v7a` (`armv7-linux-androideabi`), `x86` (`i686-linux-android`), `x86_64`
  (`x86_64-linux-android`), at Android API 26. CI builds and size-reports all of them (§8).
- F-5 Loading is JNA's, the same way `iroh_ffi` loads: on Android from `lib/<abi>/libbaken_core.so` in the APK (the
  library goes into the app's `jniLibs`), on desktop JVMs from `jna.library.path` or the classpath resource
  `<jna-os-arch>/baken_core.dll` (for example `win32-x86-64/`). Packaging the library into the APK and the desktop
  distribution is a later step, decided per platform together with wiring the node into the app.

## 2. Generated Kotlin

- F-6 Package `ca.oculair.baken.core.ffi`, in sharedLogic's `jvmAndAndroid` source set under
  `src/jvmAndAndroid/generated/uniffi` (a generated tree: architecture scans, detekt and the KDoc gate skip it). It is
  committed and regenerated with:

  ```
  cd core
  cargo build -p core-ffi --lib
  cargo run -p core-ffi --features bindgen --bin uniffi-bindgen -- generate \
    --library target/debug/<lib> --language kotlin --no-format \
    --out-dir ../android-compose/sharedLogic/src/jvmAndAndroid/generated/uniffi
  ```

  The generator reads the library's UniFFI metadata from its symbols, so it runs on the unstripped dev build (the
  stripped `ffi-release` Linux library carries none). CI regenerates it from the Linux dev library and fails when the
  committed file differs (§8).
- F-7 Nothing outside the adapter package uses the generated types directly. The adapter exposes `CoreNodeHandle` (an
  interface), `callbackFlow` streams and `suspend` calls, and the Kotlin implementations of the foreign traits.

## 3. Exported surface

The surface is deliberately narrow: one object for the node, a handful of async methods, listener streams, and the
membership bootstrap helpers, the multi-node controls (runtime membership ops, agent create and move) and the peer
address text form. Ids cross as lowercase hex strings, agent ids as their text.

| Rust | Kotlin | What |
|---|---|---|
| `CoreNode::new(options, transport, host, hooks)` | constructor | validates the options; nothing runs |
| `async start() -> node id` | `suspend start()` | key from `PlatformHooks`, SQLite store `data_dir/node.sqlite`, `Node::start`, transport bind, platform attach |
| `async stop()` | `suspend stop()` | detach, transport close, `Node::shutdown`; idempotent; a stopped node may start again |
| `is_running()`, `node_id()`, `address()` | | `address` is the id plus, on iroh, the endpoint's direct addresses and relay |
| `async connect(peer)` | `suspend` | `Node::connect`: a log session and a catalog sync kept with redial (node-v1 N-4) |
| `info()`, `runtime_parity()` | | node.info v1 (node-v1 §5) with optional local `endpoint_counters`, and the I6 parity string |
| `core_binding(endpoint_id) -> CoreBinding` | `coreBinding` | node.info's core binding ([info-v1](../node.info/info-v1.md) "Core binding"): the running core signs its id bound to the given shell endpoint id with its own key; `InvalidArgument` for a non-canonical id, `NotRunning` when stopped |
| `membership()` | | the membership view snapshot |
| `async append_feed(agent_id, entry) -> u64` | `suspend appendFeed` | The active holder with `node.execute` appends a feed v1 JSON object verbatim and returns the assigned conversation feed sequence. The request carries `conversation_id`, `turn`, `kind`, `entry` bytes and optional `replaces_feed_seq`. |
| `async flush(agent_id) -> LogPosition` | `suspend flush` | The active holder with `node.execute` exports outstanding changes and returns the canonical `seq` and entry `hash` in hex. |
| `async checkpoint(agent_id) -> LogPosition` | `suspend checkpoint` | Same gate as flush. Flushes and appends a checkpoint including feed heads. |
| `async catalog_create_shell() -> string` | `suspend catalogCreateShell` | The genesis node with `catalog.write` creates the shell document and publishes its URL in the root. Repeating the call returns the listed URL. |
| `async catalog_write_shell(key, value_json?) -> i64` | `suspend catalogWriteShell` | A member with `catalog.write` sets a JSON entry in the current shell, or removes it when the argument is absent. Returns the document revision. The document policy and value restrictions of catalog-v1 apply. |
| `async catalog_documents()` | `suspend` | the catalog registry |
| `async catalog_shell_state_json() -> string` | `suspend catalogShellStateJson` | The shell-state v1 document from this node's replica of the shell (catalog-v1 §6.5). `Refused` before the shell exists here. |
| `async catalog_shell_pins_json() -> string` | `suspend catalogShellPinsJson` | The pins v1 list from this node's replica of the shell. |
| `async catalog_shell_propose(params_json, client_id) -> string` | `suspend catalogShellPropose` | `shell.state.propose` params on the shell's only writer, the genesis node: `{"document", "changed"}` or `{"refusal": <v1 code>}`. `Refused` off the writer; `Catalog` for a value §6.2 refuses. |
| `async catalog_shell_set_pins(params_json, client_id) -> string` | `suspend catalogShellSetPins` | `pins.set` params on the writer, answered as `catalog_shell_propose`. |
| `async catalog_record_branch(request_json) -> bool` | `suspend catalogRecordBranch` | The agent's holder with `node.execute` and `catalog.write` records a client branch (catalog-v1 §6.4 `BranchRequest` JSON) in the session tree. False when the tree already holds that exact branch; `Refused` off the holder; `Catalog` for an invalid or conflicting branch. |
| `async catalog_session_tree_json(agent_id) -> string?` | `suspend catalogSessionTreeJson` | the agent's session tree (catalog-v1 §3.4 agent view) as JSON, found through the constellation directory, or none while it has not reached this node |
| `async catalog_view_json(url)` | `suspend` | the typed view of one document (catalog-v1 §3.7) as JSON, against this node's membership |
| `async placement(agent_id)` | `suspend` | `PlacementStatus` from this node's copy of the log plus its input gate (`moving` while this node quiesces a move of the agent, node-v1 N-14a), or none |
| `async local_placements()` | `suspend` | Complete snapshot from local agent logs, independent of the catalog. Each row has log id, agent id from valid genesis, holder, epoch, record state (including the recipient and next epoch for a seal), local gate, move-in-progress flag, and recovery flag. If no valid placement can be derived, the row retains its log id with `unknown` state and no agent id, holder, epoch or gate. |
| `subscribe_local_placements(listener)` | `Flow<List<LocalPlacement>>` | Current snapshot first, then changed snapshots after local log, membership, move, gate or recovery changes. Slow listeners may skip intermediate snapshots. Stops on cancellation or node shutdown; `on_closed` is sent only on node shutdown; a read error instead terminates the stream with `on_error` and invalidates the previously delivered snapshot. |
| `async add_membership_ops(envelopes) -> bool` | `suspend addMembershipOps` | decodes the envelopes, `Node::add_membership_ops`: inserts them; when any is new, the view, the catalog policy and every agent actor follow it and the node pushes its ops to every peer it knows over `baken/member/1`. The node writes each new op to its store; a failed write returns `Store` after the ops before it took effect, and handing the ops again retries |
| `async add_membership_op_at_head(expected_head, envelope) -> MembershipHeadInsert` | `suspend addMembershipOpAtHead` | inserts one op only while `expected_head` is the single held head and the op's single parent; `applied`, `already_applied` (a retry) or `conflict`, which changes nothing. Atomic for all writers of this node; a concurrent op of another member still shows later as a second head |
| `membership_ops() -> [SignedMembershipOp]`, `membership_heads() -> [hex]` | `suspend` (off the caller's thread) | the ops the node holds (id and envelope) and the heads of its op DAG, the parents of the next op an admin signs |
| `async create_agent(agent_id)` | `suspend createAgent` | `Node::create_agent`: genesis with this node as holder, export, runtime start, first checkpoint. The agent's actor decides: `Refused` when the log already exists (held, moving, or another node's); when an earlier create here wrote the genesis but the runtime did not start (`RuntimeHost`), creating again finishes it |
| `async move_agent(agent_id, target) -> u64` | `suspend moveAgent` | `AgentHandle::move_to_epoch` with a 30 s quiesce timeout; returns the number of the epoch this transfer opened, `MoveAborted` when the move aborted before the seal, `Refused` (F-8b) when it could not begin. After the seal it can stay pending (F-17) |
| `async request_move(agent_id, target) -> u64` | `suspend requestMove` | Target must be this node. Returns its observed active epoch; reports `Refused` for local checks, `HolderNotReachable` for a failed dial, or `MoveRequestTimedOut` at the deadline after a send attempt. A timed-out move may still happen. |
| `subscribe_membership(listener)` | `callbackFlow` | current view at once, then one per change |
| `presence()`, `subscribe_presence(listener)` | `presenceViews()` (`callbackFlow`, conflated) | which peers the node runs a log session with and when each last came or went ([presence-v1](../presence/presence-v1.md)): current view at once, then the latest view after changes (coalesced, presence-v1 PR-5) |
| `subscribe_catalog_events(listener)` | `callbackFlow` | `Violation`, `LinkClosed`, `Lagged` |
| `subscribe_node_events(listener)` | `callbackFlow` | `Stopping`, `ForegroundChanged`, `NetworkChanged` |
| `InProcessNetwork::new()` | constructor | nodes in one process sharing a network (tests, multi-node processes) |
| `node_id_of_secret_key`, `sign_genesis_op`, `sign_add_member_op` | functions | membership bootstrap: core-membership's ops, filled in and signed |
| `sign_revoke`, `sign_grant`, `sign_rotate` | functions (`signRevoke`, `signGrant`, `signRotate`) | the membership changes after bootstrap (§3.1) |
| `peer_address_to_string(address)`, `peer_address_from_string(text)` | functions (`PeerAddress.toShareText()`, `parsePeerAddress`) | a peer address as one copyable, QR-safe line: `baken-peer:v1:` + unpadded base64url of the JSON `{"id", "direct", "relay"?}`; parsing rejects another prefix, unknown fields and a bad id or `ip:port` (`InvalidArgument`) |

- F-8 `Transport` is `Iroh { bind_addr, relays }` (one endpoint per node; port 0 picks one) or `InProcess { network }`.
  Empty `relays` on a loopback bind means direct addresses only, with no address lookup. Empty `relays` on any other
  bind means n0's default relays plus pkarr/DNS address lookup and publishing of the home relay (never IPs), so peers
  can dial the node by NodeId alone. The single entry `"none"` turns relays off on any bind. See
  [rust-carrier-notes-v1.md](../node-carrier/rust-carrier-notes-v1.md), "Discovery and addresses".
- F-8a At start, `NodeOptions.bindings` optionally supplies the full node-local table described in
  [runtime-host-v1 RH-11](../node/runtime-host-v1.md). A missing table preserves the stored bindings. An empty
  table clears them. A supplied table replaces the previous model profiles, workspace paths and hooks directory.
  The node rejects duplicate keys and malformed entries before opening its store. Binding values never travel
  to peers. A refused move carries the placement abort code in `reason` and the target's bounded findings in
  `detail`, in order. Local aborts have an empty list. (Additive) `refusal` is the target's P-31 code when `reason`
  is `refused` and null for every other reason.
- F-8c (Additive, placement-v1 A2) `move_check(agent_id, targets) -> [MoveCheck {target, answered, reason?, detail}]`
  asks each target the read-only move check, in order. Only the holder asks, and only members it sees online with
  `node.execute` and `store`; others read `answered: false` with nothing sent. `reason` is the first P-31 code or null
  when the target would prepare. It returns within about 2 s and changes nothing. `Refused { reason: "not_holder" }`
  when this node does not hold the agent.
- F-8b (Additive) `move_agent` refuses a request it cannot begin with `Refused { reason }`, where `reason` is
  `not_holder` (this node does not hold the agent), `busy` (it is already moving the agent), `same_node` or
  `target_ineligible` (the target is not an active member with `node.execute` and `store`).
- F-9 Catalog views cross as JSON on purpose: the typed views are wide and still growing, and a JSON string keeps the
  boundary from churning with every additive field. The registry, membership, placement and node.info cross as records.
- F-10 The membership view crosses as a whole snapshot on every change. Membership is small (a handful of devices);
  diffs are for collections that grow, which the catalog and the feed streams will be when they are exported.

### 3.1 Membership signers

Every signer fills in one core-membership op (membership-v1 §3) and signs it with the 32-byte secret key it is given;
nothing else. It does not check authorization: the evaluator decides whether the op takes effect (membership-v1 §5-6),
and a signed op reaches the constellation only through `add_membership_ops`. Every non-genesis request carries the
constellation id and `parents`, the issuer's current heads (`membership_heads()`); ids are lowercase hex.

| Function | Request | Op |
|---|---|---|
| `sign_genesis_op(secret_key, GenesisRequest)` | `node_name?`, `label?`, `catalog_root` (16 bytes), `ts_ms` | genesis; the issuer gets the `first_device` capabilities |
| `sign_add_member_op(issuer_secret_key, AddMemberRequest)` | `constellation`, `parents`, `subject`, `preset` (`MemberPreset`), `name?`, `ts_ms` | add |
| `sign_revoke(issuer_secret_key, RevokeRequest)` | `constellation`, `parents`, `subject`, `reason?` (at most 256 bytes), `ts_ms` | revoke: the subject is tombstoned for good |
| `sign_grant(issuer_secret_key, GrantRequest)` | `constellation`, `parents`, `subject`, `caps_add`, `caps_remove` (capability strings), `ts_ms` | grant |
| `sign_rotate(issuer_secret_key, new_secret_key, RotateRequest)` | `constellation`, `parents`, `ts_ms` | rotate: the issuer moves to the new key, which signs the proof of possession (membership-v1 §3.4) |

- F-10a A key that is not 32 bytes, an id or parent that is not 32 bytes of hex, a capability that is not a capability
  string, or an op the body rules refuse (a reason or name too long) fails `InvalidArgument`.
- F-10b Fixture: `ffi-v1-signers.json` beside this file. Called with its requests and test keys, each signer MUST return
  exactly the op id and envelope of the `membership/membership-ops-v1.json` vector it names, and the five ops together
  evaluate with no rejection.

## 4. Threading

- F-11 Every node owns its tokio runtime (node-v1 N-1); there is no global runtime and no `async_runtime` attribute.
  Every exported `async` call either awaits a core-node method that already runs on the node's runtime (`connect`,
  `start`, `stop`) or spawns its body onto the node's runtime and awaits the join handle (`hop`). The future UniFFI
  hands to Kotlin is therefore executor-agnostic: Kotlin's dispatcher polls it, tokio runs it.
- F-12 Synchronous calls (`info`, `membership`, `address`, `node_id`, `is_running`, `runtime_parity`) read in-memory
  state and return at once; the Kotlin adapter still calls them off the main thread.
- F-13 `start` and `stop` are serialised per node. A call made while the node is stopped fails `NotRunning`.
- F-14 Listener methods and foreign trait methods are called on the node's runtime threads. A listener must return
  quickly (the adapter's `trySend` into the flow's channel); a foreign `async` method may suspend as long as it needs
  (it does not hold a runtime thread while suspended).

## 5. Streams and cancellation

- F-15 A stream is `subscribe_x(listener) -> TaskHandle`. The task runs on the node's runtime and calls the listener.
  `TaskHandle.cancel()` requests cancellation, not a synchronous join. A delivery already selected by the
  runtime can still reach the listener after `cancel` returns, including a concurrent terminal notification.
  Consumers must discard callbacks for superseded subscriptions. Dropping the handle (Kotlin `close()`
  or garbage collection) cancels too. Cancelling twice, or after the task ended, does nothing. `is_finished()` reports
  whether it ended.
- F-16 Every stream ends when its node stops (the runtime that runs it shuts down). A broadcast stream whose listener
  fell behind reports `Lagged { missed }` (catalog events) and keeps going.
- F-17 Cancelling a Kotlin coroutine that awaits an exported `suspend` call is best effort: the Kotlin side stops
  waiting, but work already spawned on the node's runtime runs to its end. Long operations get their own handle with
  `cancel()` when they are exported and the core can cancel them (full replica pulls); short ones are bounded inside
  the core. `move_agent` is a plain `suspend` call: core-node has no way to cancel a move once prepared. Before the
  seal the quiesce timeout and the move's own deadlines (driven by the agent actor's tick) bound it, and a passed
  deadline aborts it. The seal commits the move: the source resends `commit` until the target opens its epoch, with
  no deadline, so the call stays pending while the target is unreachable. A caller may stop waiting and read
  `placement`; a stopped wait is not an aborted move.
- F-18 The Kotlin adapter wraps each stream as `callbackFlow { val handle = node.subscribeX(listener); awaitClose {
  handle.cancel(); handle.close() } }`, so collecting is subscribing and cancelling the collector cancels the task.

## 6. Foreign traits

- F-19 `RuntimeHost` (supervising letta-code; core-node's `RuntimeHost` over it): `info()`, `async start(spec) -> App
  Server URL`, `async stop(agent)`, `async quiesce(agent, timeout_ms) -> Idle | Busy`, `async checkpoint(agent)`,
  `async abort_turn(agent)`, `endpoint()`. The Kotlin implementation delegates to `LocalAppServerHost`: `start` acquires
  a lease per agent and returns its URL, `stop` closes it; turn-level calls go to a `RuntimeTurnControl` the platform
  supplies. `RuntimeInfo` is `{letta_code_version?, patch_ids?, patches_applied?, patches_skipped?, models,
  patch_ids_sha256?, patches_from_file}`. A host that cannot see the patch ids supplies the loader's digest
  in `patch_ids_sha256` (runtime-host-v1 RH-9). The trailing Boolean `patches_from_file` defaults to false.
  A host reading a saved summary sets it to true. The host bindings and native library must ship together.
- F-20 `PlatformHooks`: `async node_secret_key() -> 32 bytes` (load or create in the platform's secure storage; the
  Kotlin implementation delegates to the existing `IrohSecretKeyStore`, so the core node and the Kotlin node share one
  identity), `attach(events)` when the node starts, `detach()` when it stops. While attached the platform calls
  `PlatformEvents.foreground_changed(bool)` and `network_changed()`; a network change tells the iroh endpoint to
  re-probe its paths at once and is reported on the node's event stream.
- F-20a What the platform reports comes from the Kotlin `PlatformSignals` (`foreground: Flow<Boolean>`,
  `networkChanges: Flow<Unit>`), forwarded by `CorePlatformHooks` while attached. Both flows are required: every
  production caller that starts a node passes its platform's real signals, never empty ones (only tests may). Each
  attach collects afresh, so a node started later hears the current foreground first. The rules live once in
  sharedLogic (`DesktopPlatformSignals`, `foregroundSignals`, `networkChangesAfterFirstReading`); a platform supplies
  only its raw readings.
  - Desktop foreground follows the main window once the shell attaches it: in the foreground while the window is shown
    and either not minimized or focused. Hidden to the tray, or not yet shown, is background at once, even while a focus
    flag from before the hide is still set, until the window is shown again or gains focus after the hide (only a window
    on screen takes focus). Nothing is reported before a window is attached. A newly attached window takes over, a
    detached one is no longer heard, and repeats are not reported. Nucleus reports minimize and focus; whether the
    window is shown is the shell's own record of its shows and hides and of the window's `visible` parameter. A show
    made outside that record is still caught when the window gains focus. A hide made outside it (an OS-level app hide,
    or one Nucleus makes internally) is not seen: the window still counts as shown, so the core keeps hearing
    foreground until the window is minimized or the shell hides it.
  - On a DESKTOP-class node foreground is informational. A desktop hidden to the tray keeps hosting its agents and
    schedules, so background must not reduce its serving or replication for the agents it hosts; any later policy that
    acts on foreground keeps this.
  - Desktop network change: each change of the OS connectivity reading after the first; unknown readings are left out
    and repeats are no change.
  - Android foreground: the started state (some activity visible) of whatever runs the node, the activity for the debug
    probe: the first reading, then each change (`foregroundSignals`).
  - Android network change: the default network's readings (the network, or none) go through
    `networkChangesAfterFirstReading`. The reading at registration is no change, and neither is the default-network
    callback that repeats it; each later change is one, a network appearing or going away included.
  - `platform-signals-v1.json` pins both platforms' rules: each case is a sequence of steps that each set one input and
    list the events the node hears after it, in order. Desktop inputs: attach or detach a window, a window's `shown`,
    `minimized` or `focused`, or a connectivity reading. Android inputs: the started state or the default network.
- F-21 A foreign method fails with `HostError` (`NotRunning`, `Failed { detail }`); anything else the platform throws
  arrives as `Failed`.

## 7. Errors

- F-22 Every fallible export fails with `CoreError` (Kotlin `CoreException.<Variant>`). The variant name is the stable
  code:

| Variant | When |
|---|---|
| `InvalidArgument { detail }` | an id, key, address, URL or op envelope does not parse |
| `NotRunning` | the call needs a running node |
| `AlreadyRunning` | `start` on a running node |
| `Store { detail }` | the node store failed |
| `Log { detail }` | the agent log refused or failed |
| `Projection { detail }` | export or materialize failed |
| `Catalog { detail }` | the catalog failed, or does not hold the document |
| `Transport { detail }` | the endpoint could not bind |
| `RuntimeHost { detail }` | the platform's runtime host failed |
| `Platform { detail }` | the platform hooks failed (the node key) |
| `Refused { reason }` | the node refused the request |
| `MoveAborted { reason, refusal, detail }` | a move ended without committing; `refusal` is the P-31 code when `reason` is `refused` |
| `Stopped` | the node's runtime or an agent actor stopped during the call |

## 8. Size

- F-23 CI builds the library with `ffi-release` for `x86_64-unknown-linux-gnu` and the four Android ABIs and reports
  each stripped size against a budget of 16 MiB per ABI, with a `cargo bloat --crates` breakdown of the Linux build.
  The budget is report-only in v1: it warns, it does not fail. It becomes a gate once the Android build is the shipped
  one.
- F-24 Measured when v1 landed (`ffi-release`, stripped): `x86_64-pc-windows-msvc` 13.0 MiB (13,615,104 bytes),
  `arm64-v8a` 10.5 MiB (10,981,632 bytes). The largest `.text` shares (cargo bloat, Windows): std 1.8 MiB, automerge
  0.5 MiB, rustls 0.4 MiB, tokio 0.3 MiB, iroh 0.3 MiB, noq-proto (QUIC) 0.3 MiB; the core crates together about 0.9
  MiB. cargo-ndk also copies iroh's own `libiroh*.so` build outputs next to the library; only `libbaken_core.so` ships.

### Local endpoint counters

`NodeInfo.endpoint_counters` is absent for transports without a measured network endpoint.
When present, `EndpointCounters` contains `node_id` (lowercase hex), `startup_id` (a UUIDv4 per
successful binding) and `bytes_sent` (an unsigned 64-bit sum of direct and relay datagram counters).
All three describe the same running endpoint. A new binding gets a fresh startup ID even with
the same node key. This field is local to the FFI. The authenticated move-check extension to
the host RPC is specified in [node.info](../node.info/info-v1.md).
