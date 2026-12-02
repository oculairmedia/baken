# Baken core simulator v1

Status: normative for `core/crates/core-sim`. Source: C1 §8 (invariants) and §9.3 (scenarios).

The simulator runs N in-process nodes of the Rust core. The checker of C1's invariant groups, moves
and quorum claims land later in this stack (sections 5 and the marked rows). It is the acceptance harness for membership, the agent log,
`baken/log/1`, placement, handoff and failover working together.

## 1. What a simulated node is

Each node is the real core, not a model of it:

| Part | Crate | Notes |
|---|---|---|
| Store | `core-store` `MemoryStore` | Durable: survives a crash. A backup is a copy of the committed state. |
| Agent logs | `core-log` `AgentLog` | One per agent; holder appends pass the F4 gate inside `AgentLog`. |
| Replication | `core-log` `driver::run_session` | One `baken/log/1` session per connected pair, over a carrier call lane. |
| Membership | `core-membership` `MembershipLog` | Ops are gossiped on `baken/member/1`; every change re-evaluates every log. |
| Judge | `core-placement` `MembershipJudge` | Built over the node's current view for each verdict. |
| Failover | `core-placement` `failover::evaluate` | Evaluated every tick (1 s). Quorum claims land later in this stack. |
| Network | `core-carrier` `InProcessNetwork` | Partition, sever, stop, delay and seeded loss. Every exchange crosses it. |

A node's in-memory state (liveness observations) is lost on a crash; its store is kept. A restarted
node runs the startup probe (C1 §5.6).

## 2. Determinism

- One tokio current-thread runtime with the clock paused; every task is local to one `LocalSet`.
- Every select in the simulator, the carrier and the log driver is biased.
- The network's loss draws come from the run's seed; generated schedules come from a seeded
  proptest runner.
- The same seed and steps give the same stored entries on every node (tested).

## 3. Binding `baken/log/1` to a carrier

The log driver reads and writes bytes (`AsyncRead`, `AsyncWrite`); carriers move UTF-8 frames. The
dialler opens a call lane with the request frame `log`; each side binds its lane to one half of a
tokio duplex pipe. Each chunk the driver writes crosses as one frame holding the chunk's lowercase
hex; frames received are decoded back into the pipe. The end of the lane is the end of the stream,
both ways. This binding is the simulator's; a QUIC transport carries the bytes on a raw stream.

## 4. Scenario steps

`add`, `revoke`, `policy`, `create_agent`, `turn(agent, conv, n)`, `tool_call(agent, key, finish)`,
`claim(node, agent, reason)`, `crash(node)`, `restart(node)`, `partition([[...], [...]])`,
`sever(a, b)`, `heal`, `advance(ms)`, `drop_rate(p)`, plus `backup`/`restore`, `delay`,
`checkpoint` and `compact` on the handle.

A turn of n messages appends, per message, a `file_append` to the conversation's
`messages.jsonl` and a `feed_append`; the last closes the turn. Turns are atomic.

## 5. Invariants checked

Not yet specified here: the invariant checker lands later in this stack.

## 6. Modelled, not built

- `baken/member/1` and `baken/place/1` have no session drivers yet. Ops cross as one call per
  push (`heads|ops`, hex); a receiver that sees the pusher lacks ops pushes its whole set back.
  Placement messages cross as one call each, carrying `PlaceMessage::encode_frame` in hex.
- `heard(X)` is the last session event, place message or open session with X; `ping.heard` gossip
  is read from the connected peers' observations.
- Catalog nodes are not written; D5 compares the divergence inputs and C2 node ids every node
  computes.
