# Node carrier v1: Rust core notes

Status: **implemented by `core/crates/core-carrier` (SPI, in-process carrier, contract suite) and
`core/crates/core-carrier-iroh` (the Iroh adapter). Both pass the node-carrier v1 fixture.** The normative contract is
[node-carrier-v1.md](node-carrier-v1.md); this file records how the Rust core maps onto it and where it adds to it. It
changes no wire behaviour.

Fixture: `android-compose/sharedLogic/src/commonTest/resources/contracts/node-carrier/v1.json`, the same file the Kotlin
`NodeCarrierContractSuite` reads (override with `BAKEN_NODE_CARRIER_FIXTURE`).

## SPI mapping

| Kotlin | Rust (`core_carrier`) | Notes |
| --- | --- | --- |
| `NodeCarrier.dial` | `Carrier::dial(&NodeAddr, alpn) -> DialedLink` | the ALPN is explicit: one carrier serves every protocol of a node |
| `NodeLink` | `Link` + `DialedLink::inbound` (`InboundSource`) | inbound frames come with their `Lane` |
| `NodePeerLink` | `PeerLink` + `AcceptedLink::{control, calls}` | |
| `NodeCallLane` | `CallLane { sink: FrameSink, source: FrameSource }` | both ends hold the same shape |
| `NodePeerAcceptor` | `ProtocolHandler::serve(AcceptedLink)` | registered per ALPN in `Protocols` |
| (none) | `AccessHook`, `MembershipQuery`, `MembershipAccess` | admission before any handler (below) |
| `NodePeerIdentity` | `VerifiedPeer::{Node(NodeId), LocalShell}` | |
| `NodeLinkClosure`, `LOST` | `LinkClosure::{App(AppClose), Lost}` | `From<core_proto::closure::Closure>` |
| `NodeCarrierException` | `CarrierError::{Unreachable, Closed, Frame, Finished, NoProtocol}` | |

Rule 5 (single collectors) holds by construction: every receiver is an owned value returned beside its link, so it can
only be read by whoever holds it.

## Additions to v1

- **R-1 Access hook.** A node's `Protocols` carry one `AccessHook`. A carrier runs it with the peer's verified identity
  and the ALPN before any `ProtocolHandler` sees the connection; `Reject(close)` closes with that code and reason. The
  Iroh carrier runs it in iroh's `EndpointHooks::after_handshake` for incoming connections only, so a refused peer's
  connection is closed before iroh's router dispatches it. The in-process carrier runs it in `dial` and fails the dial
  with `Closed(close)`. A dialler must accept either outcome: the dial failing `Closed`, or a link that ends with the
  refusal (a QUIC dialler can finish its handshake before the node's hook runs).
- **R-2 Membership.** `MembershipAccess` admits `LocalShell` and members (from a `MembershipQuery`), and refuses other
  NodeIds `4403 peer_not_allowed`. ALPNs marked `open_to_all` admit non-members, so a device redeeming an invite still
  reaches the session's `auth`. N-1.3's per-protocol authorization (`4403 protocol_not_authorized`) stays the
  handler's job.
- **R-3 Carriers serve every ALPN with the same lanes.** The lane mapping (first stream control, second push, later
  calls) applies to whatever ALPN a handler is registered for.
- **R-4 After `finish`**, a call lane's `send` fails `Finished`, not `Closed`.

## Iroh carrier

- iroh pinned `=1.5.0`, default features off, `tls-ring` on. iroh 1.x declares its wire stable across 1.x; the Kotlin
  side is `computer.iroh` 1.2.0.
- One `IrohNode` per node: one `Endpoint` (one key) and one iroh `Router` with every ALPN of the node's `Protocols`.
  `IrohNode::carrier()` dials from that same endpoint, so outgoing links prove the node's own NodeId.
- Dialler: `connect`, then `open_bi` (control), then `open_bi` (push) with its send half finished at once (N-2.1). It
  writes `frame_part`s when a frame exceeds 1 MiB and reassembles up to 32 MiB. Client-side negotiation was removed because supported hosts reassemble parts; hosts older than the pinned baseline are unsupported for frames over 1 MiB.
- Node: first `accept_bi` is control, second is push (it reads at most one byte of it), every later one is a call lane.
  It writes plain frames only until `on_peer_capabilities` reports `frame_part`, and its decoders hold the pre-auth
  1 MiB reassembly limit before auth and after revocation (N-5.4, N-5.7). The reader samples the bound after
  each chunk arrives and before decoding it. Revocation concurrent with decoding takes effect by the next chunk;
  an unfinished multipart frame that exceeds the new bound fails on the next part, while complete decoded frames
  remain deliverable. A frame the peer cannot read fails `CarrierError::FrameTooLarge` and the
  link stays open. A stream that breaks the codec ends that lane.
- Closure: `close` records the closure, then closes the QUIC connection with the code (capped at 2^62 − 1) and the
  reason bytes. A remote application close maps back unchanged; any other connection error is `Lost`. A `Link` that
  is dropped while open closes as `0 closed` (a detach).
- An unserved ALPN fails the handshake; the Iroh carrier reports it as `Unreachable` (the error does not say which
  ALPN was missing), where the in-process carrier reports `NoProtocol`.

## Discovery and addresses (Iroh carrier)

`IrohConfig { secret_key, bind, relays }` (core-ffi's `Transport::Iroh { bind_addr, relays }`) decides everything from
the bind address:

| Bind | Relays (`relays` empty) | Address lookup |
| --- | --- | --- |
| loopback (`127.0.0.1`, `::1`): tests, the desktop diagnostic node | none | off: nothing leaves the host |
| anything else (a LAN address, `0.0.0.0`) | n0's default relays (`IROH_FORCE_STAGING_RELAYS` picks staging) | n0's pkarr resolver and DNS lookup; the pkarr publisher when relays are on |

- Named relays (`relays` = URLs) are used on any bind. The single entry `"none"` (`core_carrier_iroh::NO_RELAYS`) turns
  relays off on a networked bind; such a node is reachable only through the direct addresses it hands out.
- Address lookup is iroh 1.5's own: `PkarrPublisher::n0_dns()`, `PkarrResolver::n0_dns()` and
  `DnsAddressLookup::n0_dns()` (what `presets::N0` installs). The publisher keeps iroh's default filter, so it publishes
  the node's **home relay only, never its IP addresses**. A peer dialled by NodeId alone (`NodeAddr::new(id)`) is
  therefore found through its relay, and iroh then holepunches to a direct path. With relays off the pkarr publisher stays off.
- A networked endpoint also uses `iroh-mdns-peer-lookup` 0.1.2, the DNS-SD format used by the Kotlin
  binding patch (`_irohv1._udp.local.`, z-base-32 endpoint ID, SRV and address records, and binary TXT
  address extras). Listeners announce on the LAN. Dial-only endpoints resolve known IDs without advertising.
  A same-LAN peer can therefore dial by ID with relays disabled. A multicast setup failure or a timeout
  after one second leaves the other lookups available. A loopback bind never opens multicast.
  Resolution supplies addresses only. The endpoint identity and the node's access policy still apply.
- `IrohNode::addr()` returns the NodeId, the direct addresses and the first home relay. On an unspecified bind the
  direct addresses are the host's interface addresses with the bound port (never `0.0.0.0`; loopback only when the host
  has no other interface). `IrohNode::bind` waits, bounded, for both before it returns: up to 3 s for the first
  interface address on a networked bind, and up to iroh's net-report timeout (5 s) for the home relay handshake when
  relays are on. An offline node still starts, with whatever address it has; the bind is slower by at most that wait.
  **Start latency:** core-ffi's `CoreNode::start()` holds its lifecycle lock across the bind, so whenever relays are on
  (a networked bind by default, or any bind with named relays), a node that is offline or cannot reach its relay holds
  `start()` (and any `stop()` waiting on that lock) for up to about 5 s. Only a loopback bind with no named relays, or
  any bind with `"none"`, skips the relay wait. This matters for a `0.0.0.0` desktop bind.
- **One bound network endpoint per key.** A NodeId is one key, and iroh's relay and pkarr record hold one home per key:
  two endpoints bound with the same secret key at once would steal each other's relay registration and published
  record. Bind each key once (one `IrohNode` per node); the Kotlin side keeps its keys separate (tracked separately).

## Two-machine check

`core-carrier-iroh/examples/two_machine.rs` runs a minimal app-server node (`serve`: admits every peer, answers `auth`
with a token and `health.check` on a call lane with health.check status-v1's answer for a host without a controller:
degraded, `controller_state: "unavailable"`) or a dialler (`dial`) that authenticates and calls `health.check` twice:
once by the address node A printed, once by NodeId alone through address lookup. Each check dials from a fresh
endpoint, so the NodeId-only one cannot reuse the address the first one learned. Each exchange is bounded (10 s once
the link is up). `scripts/iroh_two_machine.sh` and `scripts/iroh_two_machine.ps1` wrap it. Peer text is `<hex>` or
`<hex>@<ip:port>[,<ip:port>...]`, optionally followed by `|<relay url>`.

```sh
# Machine A (prints NODE_ID and "BAKEN_PEER <peer text>", serves until Ctrl-C; open the UDP port if a firewall is on):
scripts/iroh_two_machine.sh serve --bind 0.0.0.0:47200
# Machine B, with A's BAKEN_PEER text:
scripts/iroh_two_machine.sh dial '<peer text>'      # PASS/FAIL by address, then by NodeId only
scripts/iroh_two_machine.sh test '<peer text>'      # the env-gated cargo test, same check
# (PowerShell: scripts/iroh_two_machine.ps1 serve|dial|test ...)
```

The cargo test is `core-carrier-iroh/tests/two_machine.rs::a_remote_node_answers_by_address_and_by_node_id_alone`; it
runs only when `BAKEN_TWO_MACHINE_PEER` is set (`BAKEN_TWO_MACHINE_TOKEN` overrides the default token). The NodeId-only
step needs internet on both machines (n0's relays and pkarr service); the by-address step needs only a LAN route.
`--relays none` on both sides limits the example to direct addresses. For the two-machine test, start
the listener with `--relays none` and set `BAKEN_TWO_MACHINE_LAN_ONLY=1` alongside `BAKEN_TWO_MACHINE_PEER`.
The second dial starts with the ID alone and must establish a direct path without a relay. The same file's other tests run in CI with no
internet: two endpoints bound to `0.0.0.0` with relays off connect over the interface addresses `addr()` returns, and a
loopback endpoint fails a NodeId-only dial as `Unreachable`. The lookup gate itself is covered by core-carrier-iroh's
unit tests, which count the endpoint's address lookup services: none on a loopback bind, the resolver, DNS and LAN lookup on
a `0.0.0.0` bind with relays off, and the publisher as well once relays are on.

## In-process carrier

`InProcessNetwork` holds nodes (by NodeId) and the fault model; `carrier(identity)` dials as that identity. Frames
cross as owned strings. Faults, per unordered pair of endpoints:

| Hook | Effect |
| --- | --- |
| `set_delay(a, b, d)` | every frame arrives `d` after it was sent, in order; the sender does not wait |
| `set_loss(a, b, ppm)` | each frame loses the link with probability `ppm`/10^6 (seeded draw): both ends see `Lost` and the frame is not delivered. Over reliable streams, loss shows up as a lost link, never as a gap in a lane |
| `partition(a, b)` / `heal` | dials fail `Unreachable`; open links between them are lost |
| `sever(a, b)`, `sever_all()` | drop the transport under open links once (`Lost`) |
| `stop(node)` | the node becomes unreachable and its links are lost |

Time is tokio's clock, so tests with a paused clock run delays deterministically.

## Contract suite

`core_carrier::contract` (feature `contract-suite`) runs the six fixture scenarios and the rule tests
(`a_node_close_ends_open_calls_and_refuses_later_writes`, `peer_capabilities_reach_the_carrier`,
`a_transport_loss_is_lost`, `dialing_an_address_where_no_node_answers_is_unreachable`, plus
`a_non_member_is_refused_before_any_handler` for R-1). A carrier plugs in with a `ContractHarness` and
`core_carrier::node_carrier_contract_tests!(harness)`.

There is no Rust `NodeSession` yet, so the scripted shell sends the fixture's frames verbatim (serialized once) and the
scripted node compares received text byte for byte; that checks rule 1 directly. Session behaviour (request ids, the
`has_more` loop) is the session's own contract.

The Iroh suite binds three loopback endpoints (node, shell, outsider) with relays and address lookup off. It skips
`a_transport_loss_is_lost`: a QUIC path over loopback cannot be dropped from a test without an endpoint close, which
sends an application close, and a silent drop only shows after the idle timeout.

## Interop with the Kotlin node

`core-carrier-iroh/tests/kotlin_interop.rs` dials a running Kotlin node, authenticates with a token, checks the
`auth_response` (success, `frame_part`, `event_seq_ordered_v1`) and calls `health.check` on a call lane. It runs only
when `BAKEN_KOTLIN_NODE` and `BAKEN_KOTLIN_TOKEN` are set. To run it by hand:

```sh
# 1. Start the hermetic Kotlin stub node (from android-compose/; prints "Node ID: <hex>").
./gradlew :cli:run -PcliArgs="app-server-serve-iroh-stub --iroh-port 47123 \
  --iroh-secret-key-file /tmp/kstub/iroh.key --auth-token rust-interop-token-0123456789abcdef --admin-port 0"

# 2. In core/, once "Listening on Iroh" is printed:
BAKEN_KOTLIN_NODE="<hex>@127.0.0.1:47123" BAKEN_KOTLIN_TOKEN=rust-interop-token-0123456789abcdef \
  cargo test -p core-carrier-iroh --test kotlin_interop -- --nocapture
```

The key file must not exist beforehand (the stub creates it). Run this way against the stub on Windows, the test
passed: iroh 1.5.0 (Rust) and `computer.iroh` 1.2.0 (Kotlin) interoperate on `/letta/appserver/0`. It is not in CI
yet, because CI would have to build and start the JVM host next to the cargo job.
