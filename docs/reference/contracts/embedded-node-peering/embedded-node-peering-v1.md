# Embedded node peering v1: a desktop's node offered to its paired devices

Status: normative for `EmbeddedNodeHost` (sharedLogic jvmAndAndroid) and the desktop's `BundledRuntimeNode`. Builds on
node-carrier v1 (the in-process and Iroh carriers), the pairing admin methods (`pair.invite.*`, `pair.peer.*`) and the
QR pairing protocol (`docs/reference/qr-pairing-protocol.md`). Fixture:
`android-compose/sharedLogic/src/commonTest/resources/contracts/embedded-node-peering/v1.json`.

A desktop runs its own node in process and its shell reaches it over the in-process carrier. This contract adds the
other half: the same node is offered to the person's other devices over Iroh, only to devices they paired, and the
person claims and manages it from the app itself. A headless host keeps its terminal claim (`pair`, an admin token);
nothing here changes it.

## 1. Claim

- P-1 The in-process shell is admitted as an admin peer by construction (node-carrier v1, in-process carrier
  admission). On a node that offers itself to peers, that admission is the claim: with an empty paired-peer store the
  local shell can call every `pair.*` method (`admin.full`), mint the first invite and manage every paired device. No
  token, terminal step or pasted key is involved, and no remote peer can claim the node: an unpaired remote peer that
  presents no valid invite is refused `pairing_required` before any method runs.
- P-2 `pair.invite.create` with `qr: true` on such a node answers `qr_invite` (`letta-qr-v1.` envelope signed with the
  node's own identity key) and `pair_link`; the envelope names the node id of the endpoint remote peers dial (P-4).

## 2. Spec

- P-3 `EmbeddedNodeSpec.peers` is `EmbeddedNodePeers.None` (the default: the node serves only its own process, as
  before) or `EmbeddedNodePeers.Paired`. With `Paired`, every generation builds:
  - a pairing service over files in the node's state directory: `paired-peers.json` and, beside it,
    `paired-peers.invites.json` (`FilePairingInviteStore.besidePeerStore`), so pairings and pending invites outlive a
    generation and a restart; one service per generation, so a generation's endpoint never hears another's revocations;
  - the endpoint with `IrohAuthPolicy.PairedPeersOnly` and that service;
  - the admin router with the `pair.*` methods and QR minting.
- P-4 The endpoint's identity is the key at `NodeConfig.endpoint.secretKeyPath`, created on first use. It is the node's
  own key, never the key another endpoint of the same process binds (the desktop's Rust core slice has its own), so two
  endpoints never share a node id. A spec with `Paired` and no `secretKeyPath` is refused when the generation starts.
- P-4a Map endpoint ids by authenticated service. The embedded host stores its pairing key in
  `iroh-node.key` in the node state directory. The QR invite identifies that Kotlin endpoint for shell
  sessions, chat and admin RPC. Keep the desktop's outbound client identity separate. The Rust
  endpoint uses the identity selected in [node-v1 N-3a](../node/node-v1.md) for membership, placement,
  log, blob and catalog sync. Both endpoints speak `/letta/appserver/0` for their respective control
  sessions, so the ALPN alone cannot identify the service.
- P-4b On a paired host offering `node.placement.get`, an authorized administrator can associate the
  authenticated pairing endpoint with the response's `node_id` (that host's core). The returned
  `placement.holder_node_id` can identify a different core. Only an independently paired endpoint
  associated with that holder can receive chat. Discard the association on revocation, identity
  change or replacement of the host session. An unknown holder grants no dial or admin authority.
- P-5 `NodeEndpointConfig.relay` (`IrohRelayConfig`, default `Default`) is the relay mode the endpoint binds with.

## 3. Lifecycle

- P-6 A generation starts its local half first (the turn host the shell is served by), then binds the endpoint and
  begins accepting peers in a child of the generation, so the shell never waits on the network. Until the endpoint is
  ready to accept peers, invite creation returns pairing_unavailable and stores no invite. The local shell can
  still inspect and revoke existing pairings. A direct-only endpoint must report an address before the timeout.
- P-7 Binding waits until the endpoint can be dialled (a home relay, or with `Disabled` a direct address). If binding
  fails, the generation keeps serving its own process, logs the failure on the node's log (`[node] ERROR peers: ...`)
  and retries until the generation ends. The relay wait is bounded at 30 seconds. Between attempts
  the host waits 1, 2, 4, 8, 16 and then 30 seconds, releasing the failed endpoint first.
- P-7a An admin may pass `include_endpoint: true` to `pair.peer.list`. Embedded hosts answer
  with `{peers, node_id, route}`. The route is `waiting`, `direct` or `relay`. No address or
  ticket is included. Older hosts, hosts without route reporting and calls without the option
  retain the original peer array. A waiting endpoint cannot mint an invite.
- P-8 When a generation ends (restart, close, a failed scope), its endpoint is shut down before the generation counts
  as finished, so the next generation's endpoint never binds while the old one holds the same identity. A bind that is
  still waiting when the generation ends releases its socket.

## 4. Peers

- P-9 Admission and authentication are the endpoint's (`PairedPeersOnly`): a paired node id authenticates with no
  token; an unpaired node id authenticates only by redeeming a live invite in its `auth` frame
  (`token: "invite:<secret>"`), which pairs it with the invite's capabilities and agent scope; anything else is refused
  `pairing_required`.
- P-10 A paired peer is served the same router, turns and feed as the in-process shell, within its capabilities and
  agent scope. A turn it starts runs on this node's runtime.
- P-11 `pair.peer.revoke` ends every live session of that node id at once: the node closes it `4403 peer_revoked`. A
  revoked node id that dials again is refused `pairing_required`.

## 5. The shell

- P-12 The shell view `shell.pairing` ("Pair a device") draws the shared inviter (`PairDeviceSessionPanel`: invite
  QR, countdown, paired devices with revoke) over the host's pairing bindings, in the main or side lane at any size;
  a host that provides none shows it as unavailable. It names no object. The desktop provides its bindings, which reach
  its own node's `pair.*` methods while it runs locally.

## Conformance

`EmbeddedNodePeeringTest` (jvmTest) drives the fixture's claim step and the generation rules (P-3, P-4, P-7, P-8)
through the real `EmbeddedNodeHost`;
`EmbeddedNodePeeringLiveTest` (jvmTest, opt-in `-DrunIrohLiveE2E=true`) runs the whole fixture over real Iroh between
the node and a second endpoint on the same machine.
