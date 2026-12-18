# node.info: Node Info v1

- Method: `node.info` over the authenticated Iroh `admin_rpc` channel.
- Contract version: 1 (`result.schema: 1`).
- Authorization: any authenticated peer, whatever capabilities it holds (the `peer.authenticated`
  gate, never grantable). A client or a peer node reads it before anything else to judge compatibility.
- Params: a JSON object; no required fields. Unknown fields are ignored.
- Response: an `admin_rpc_response` with `success: true` and object `result`, every field present:
  - `schema` (int): the node.info schema the node writes.
  - `os` (string): the OS family, one of `windows`, `linux`, `macos`, `android`, `ios`, `unknown`.
  - `app_version` (string): the Baken build, or `unknown`.
  - `letta_code_version` (string): the version the node's App Server reported, or `unknown`
    (no App Server, or it has not reported yet).
  - `store_format` (object `{major, minor}`): the agent store layout the node writes.
  - `capabilities` (string array): any of `ui`, `catalog`, `approve`, `execute`, `store`, `always-on`.
    Clients ignore names they do not know.
  - `models` (string array): the model handles `model.list` shows by default; empty without an App Server.
  - `runtime_patches` (object): the letta-code runtime patch set, from the patch loader's boot summary
    `lcp-patches applied=N skipped=M ids_sha256=<hex>`. `source` is `boot_line` when the node read
    that line from an App Server it supervises, `status_file` when it read a saved copy from
    `LETTA_PATCH_STATUS_FILE` or the Android bundle's `lcp-patches.status`, else `unknown`, in which
    case `applied`, `skipped` and `patch_ids_sha256` are null. `patch_ids_sha256` is the lowercase hex
    sha256 of the applied patch ids, sorted and joined with `\n` (the `lcp:` part of the runtime
    parity string `letta-code@<letta_code_version>+lcp:<patch_ids_sha256>`); it is null when the
    loader predates the digest.
- Where a node reads `runtime_patches` for a runtime it ships:
  - Desktop: the bundled runtime starts letta.js with the loader registered (`NODE_OPTIONS` imports
    `letta-code-patch-register.mjs` from the `lcp-runtime-patches` directory beside
    `letta-code-runtime`, and `LETTA_CLI_PATH_REAL` names that runtime's own letta.js), with
    `LETTA_PATCH_STATUS_FILE` in the desktop's runtime directory. The desktop node reads that file
    (`status_file`). The file is deleted before every spawn, so a runtime that started without the
    loader reads `unknown`, never an earlier run's set.
  - Android: the asset build applies the same loader's patch steps to letta.js before its own
    transforms and fails when any step is skipped. It ships their summary line as `lcp-patches.status`
    beside letta.js, which an Android node reads (`status_file`). The same steps on the same
    letta-code version give the same `patch_ids_sha256` as the loader.
  - Both runtimes install the loader's `mods/profile-provider.mjs` into letta-code's global mods
    directory before they start (`$LETTA_MODS_DIR`, else `$LETTA_CONFIG_DIR/mods`, else
    `$HOME/.letta/mods`), so a `profile/<id>` model resolves through this node's binding
    (`LETTA_MODEL_PROFILES`, `LETTA_MODEL_PROFILE_BINDINGS`) the way it does on a host.
- `core_binding` (object, optional): present only when the node runs a Rust core that is up and the host knows its
  own endpoint id. See "Core binding" below. Absent on a node without a core, and on nodes that predate the field.
- Every free-text value is reduced to a version-like token; no secret, hostname or host path is returned.
- Errors: none specific. A failing App Server makes its fields read `unknown` or empty, never a failure.
- Old peers: a node without this method answers the router's unknown-method error, or `forbidden`
  (it still gated unknown methods as admin-only). Clients treat both as a node that predates node.info:
  unchecked and blocked for nothing.

Compatibility (`NodeCompatibilityRule`, shared code): another `schema` makes the node unavailable;
another `store_format.major`, or (against a reference node) another `letta_code_version` or
runtime patch set, blocks `execute` and `store` while `ui` and `catalog` stay usable. A missing or
unknown version or patch digest on either node also blocks execution and storage. Matching counts
alone cannot establish parity. Without a reference, the shell checks that the candidate reports both
values. For moves and failover, the core compares runtime parities under placement-v1 P-31a, where an
`unknown` version or patch set matches nothing: no move to or from a node that reports either as
`unknown` passes prepare, and such a node never claims an agent by automatic failover unless the
failover policy sets `runtime_mismatch_failover`.

The fixture is a node configured with nothing and an App Server that rejects every call. Host
conformance uses `AdminRpcRegistry.buildRouter` and the real handler.

## Optional move-check measurement

The ordinary compatibility response above is unchanged. A paired, unrestricted administrator can
request a local core counter with the sole parameter `{"move_check":true}`. This requires
`admin.full`, a verified endpoint and unrestricted agent and conversation access both before and
after the read. Only this request returns `{"move_check":{"core_node_id":"…","startup_id":"…","bytes_sent":"…"}}`.
The core ID is lowercase hex. The startup ID is a lowercase UUIDv4 for this endpoint binding.
The cumulative byte count is a canonical unsigned 64-bit decimal string. It covers outgoing
IPv4, IPv6 and relay datagrams across the endpoint, including retransmissions. It excludes
outer transport framing. A submitted datagram does not prove delivery.

A malformed measurement request fails with `invalid_params`. A missing grant or unconfigured control route fails with
`permission_denied`. An absent or replaced core or unavailable measurement fails with `core_off`.
Older nodes that ignore the option return an ordinary response, which cannot satisfy a measurement.
The Rust peer protocol's ordinary `node.info` never publishes the counters.

## Core binding

A `not_holder` refusal (node-protocol-v1 N-4.6a) names the holder by its core node id. The client needs to know which
core each of its sessions reaches so it can match that id to a session it already has. It never dials an id taken
from a refusal. `core_binding` lets a node vouch for its core without an admin grant:
`{"core_node_id":"<64 lowercase hex>","signature":"<128 lowercase hex>"}`.

- Message: the SHA-256 of the UTF-8 domain `baken 2026-12-18 node.info core binding v1`, one `0x00` byte, the 32 bytes
  of `core_node_id`, then the 32 bytes of the endpoint id of the shell that answered (the Iroh endpoint the client
  authenticated).
- Signature: Ed25519 (RFC 8032) over that 32-byte message by the core's node key. That is the key whose public key is
  `core_node_id`. The core signs. The shell only passes its own endpoint id in, and never sees the core key.
- Verification (client, shared `NodeCoreBindingVerifier`): the session endpoint id comes from the client's own
  transport. It is the endpoint id the client dialled and the QUIC handshake proved, never a response field. The
  client rebuilds the message from that endpoint id and the reported `core_node_id`, then verifies the signature
  strictly under `core_node_id`. Only a verifying binding yields a core node id for that session. Otherwise the
  session has none. This covers a missing field (an old node), a non-canonical id, a malformed signature, a session
  without an endpoint id, and a failed check. An unverified binding is never treated as an error, and it never
  blocks the session.
- What it proves: the holder of the core key bound that core to this endpoint. A peer cannot claim another node's
  core. A swapped `core_node_id` fails, and so does a binding copied from another endpoint, because the endpoint id is
  in the message. It does not prove the binding is current. A host that once ran a core can replay that core's
  binding, so clients re-read it on every new session and keep no binding across sessions.
- Who may read it: anyone who may read node.info. A core node id is a public key, and constellation members already
  exchange it.
- A host that cannot bind (no running core, the core stopped mid-read, no bound endpoint) omits the field and keeps
  the rest of the answer. The answer never fails because of the binding.

Vectors: `core-binding-vectors-v1.json` beside this file. Rust (core-node) signs and checks against them. Kotlin
(sharedLogic jvmTest) verifies every case, and `BakenCoreBindingContractTest` has the real core, keyed with the
vectors' seed, sign the same binding across the bridge.
