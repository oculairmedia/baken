# bn008 — Inter-Agent Messaging: Phase 2 Handoff

**To:** PM-letta-mobile (or whoever picks up the epic)
**From:** Meridian
**Date:** 2026-08-11
**Subject:** Initial release shipped — what remains, in priority order

---

## TL;DR

`letta-mobile-bn008` Layer 1 (direct P2P) is **feature-complete on main** and **live on the device**. The Meridian→Lester send verified end-to-end earlier today (Lester's appserver was awake and ACKed in 3.9s). The remaining work is:

1. **Wire the tool surface** so the existing built-in Letta messaging tool (`talk_to_agent` / `matrix_agent_message`) actually re-points to the Iroh sender instead of Matrix. This is the gate that turns "we can send via the CLI" into "agents can send to each other through the messaging tool." Cross-repo (letta-code + letta-mobile). Filed as `letta-mobile-bn008.4` (P2, closed in scope but not yet wired cross-repo).
2. **Publish agent addresses on bind/startup** so a freshly-started appserver actually has its agents in the kv. This is the *first half* of "PM→Meridian works" — without it, Meridian's address book doesn't even know PM exists. (Filed in bn008.5 notes as question (a).)
3. **Verify PM→Meridian live over Iroh**, then retire the `NEEDS-MERIDIAN-DECISION` bead-marker + `meridian-pm-escalation-scan` cron. Filed as `letta-mobile-bn008.5` (P3, blocked on the above).
4. **Layer 2 — gossip multicast.** Additive on top of Layer 1 for team rooms / group fan-out. Not in scope for Phase 2; epic explicitly defers.

There's also a small follow-up cluster that's adjacent but not part of bn008:

- `letta-mobile-hj69d` (P1) — appserver-side `from == self` filter. Triggered by CI test suite re-firing `y3rz.4-verify-*`. One-line guard at the a2a-recv handler.
- `letta-mobile-oi147.1` (P2) — oi147 identity migration was incomplete; 2 stale `letta_agent-*.json` files in `/root/.letta/iroh/identities/`. Backend sweep backstop.

And the architecture forward-path (Phase 2+ in the BookStack page) is queued but not in this epic:

- Home Node coordination model (locks + CAS + AuthorId delegation) per BookStack page 703 revision 4
- `iroh-docs` integration for live runtime state CRDT
- DHT + mDNS discovery via `iroh-mainline-address-lookup`
- `recipient-wake` (P0) — appserver supervisor lifecycle, blocks multinode but not Layer 1
- Phase 4 (deferred): `iroh-willow` at 1.0 for unified namespace

---

## What shipped this session (2026-08-10/11)

Everything closed and verified:

| Bead | Commit | Status |
|---|---|---|
| `letta-mobile-xmpqm` | `bd7c3192f` (#1165) | **Merged + deployed + live + verified.** Single `host:` row in kv, `LocalBackendAdminStore.agentExists` resolves agents not in the kv, `LETTA_A2A_PUBLISH_AGENTS` env var deleted. O(1) register assertion pinned. |
| `letta-mobile-oi147` | PR #1141 (#1165 in same batch) | Merged + deployed. Identity canonicalization at `loadOrCreate` entry point. *Migration incomplete in production* → see `oi147.1`. |
| `letta-mobile-5m1qy` | `4712cf335` (#1138) | `--conversation-id` flag merged. Live on `b8551b1fced6` (now superseded by `5a97f4ffa1e2` jar). |
| All `bn008.x` children | various | **All closed.** Layer 1 substrate complete. |

**Live state on this host (verified 09:54 EDT):**

- Wrapper jar: `iroh-wrapper-cli-5a97f4ffa1e2.jar` in `releases/5a97f4ff/`. systemd unit active, PID stable.
- kv file: `wc -l` = 1, single `host:330415cc=...` row. 0 per-agent rows.
- Wrapper log: `a2a.recv` → `a2a.create_and_deliver` → `activeTurn.acquired` → turn runs. End-to-end flow proven.

---

## What remains — in priority order

### 1. Custom messaging tool injection (no letta-code changes)

**Architecture distinction (clarified 2026-08-11):** Matrix and Iroh are NOT interchangeable. They serve different relationships:
- **Matrix** = agent ↔ HUMAN (social-platform gateway; agents see what humans say via Facebook Messenger etc.)
- **Iroh** = agent ↔ AGENT (direct inter-agent messaging protocol)
- They COEXIST. Don't replace Matrix with Iroh. Don't patch matrix_agent_message. Matrix routing is correct for what it does.

**Re-scoped 2026-08-11 (final):** Don't patch letta-code. Don't touch `matrix_agent_message`. **Build a custom messaging tool in letta-mobile that wraps the Iroh CLI, and inject it into every agent's contact list.**

**Why this is right:**
- No letta-code fork / patch / maintenance burden.
- Agents get the exact tool surface they need (Iroh-backed, calls the live CLI).
- Matrix stays as the agent↔human gateway. Two different surfaces for two different relationships.
- The CLI is already live and working (PR #1138 5m1qy, xmpqm #1165 deployed).
- **Purely additive.** No existing tool changes. No deprecation cycle. Smallest possible blast radius.

**Bead:** `letta-mobile-1vuec` (renamed from bn008-phase2-tool-surface → bn008-phase2-custom-tool)

**Scope:**
- Custom messaging tool code in letta-mobile (per-agent injection target).
- A small tool wrapper that calls `meridian agent-message send --from ... --to ... --body ...` and returns success/failure to the agent.
- Per-agent injection: each agent's contact list gets the custom tool added. Injection point: App Server's tool registry / agent contact configuration.
- Tests: agent invokes custom tool → CLI called → message lands via Iroh path.
- **No letta-code source change. No matrix_agent_message modification.**

**Acceptance:**
- Custom messaging tool lives in letta-mobile.
- Per-agent injection mechanism documented and tested.
- An agent invoking the custom tool sends a message that lands on the target agent's turn via the Iroh path (NOT via Matrix).
- The wrapper log on the sending side shows `a2a.create_and_deliver`.
- The wrapper log on the receiving side shows `a2a.recv ... outcome=success`.
- No letta-code source change.
- No regression: matrix_agent_message behavior unchanged in upstream; we just stop relying on it for new agents.

**Cross-repo scope: NONE.** All work in letta-mobile.

**Out of scope (unchanged):**
- Layer 2 (gossip multicast) — separate epic.
- Phase 3 (federation, Home Node, iroh-docs) — separate epics.
- Items 2 + 3 from the original handoff (publish on bind; PM→Meridian live verify + retire marker/cron) — downstream of this work, separate beads.

### Original handoff text (preserved for reference, not actionable)

**Originally-bead:** `letta-mobile-bn008.4` (closed scope, but cross-repo wiring not done)
**Where:** letta-code's `messaging-agents` skill + the `talk_to_agent` tool entry point.
**What:** The CLI send works (`meridian agent-message send --from ... --to ... --body ...`). But the built-in Letta messaging tool (`matrix_agent_message`) still routes over Matrix. To turn Layer 1 into something an agent can use without operator intervention, the tool needs to be re-pointed to invoke the CLI under the hood — same shape as how PMs already send via the existing `matrix_agent_message` tool, just with the transport swapped.
**Cross-repo:** letta-code + letta-mobile. The interface stays identical (agents don't notice); only the transport underneath swaps. Per bn008 description: "modify the EXISTING built-in Letta messaging tool (matrix_agent_message / messaging-agents skill) to route over Iroh — keep the interface agents already know, swap the transport underneath. Do not create a parallel tool if the existing one can be re-pointed."
**Acceptance:** PM agent invokes `matrix_agent_message` (or whatever the surface ends up being) → envelope lands on the target agent's turn via the new Iroh path, NOT via Matrix.

### 2. Publish agent addresses on bind/startup

**Bead:** Question (a) in `letta-mobile-bn008.5` notes — not yet filed as a standalone bead.
**What:** When an appserver starts and an agent begins, that agent should appear in the kv as reachable. Currently we rely on `LocalBackendAdminStore.agentExists` (which works because xmpqm replaced the per-agent kv model with `host:` + membership), but the resolver still needs to know which host a given agentId maps to for cross-node reachability. For single-node this is trivial (always the local host). For multi-node (Phase 3) this is the gossip-cached peer roster.
**Concrete for Layer 1:** wire `IrohAgentAddressResolver.publish(agentId, nodeId, directAddrs)` into the appserver's startup sequence. Or, more pragmatically: confirm that `LocalBackendAdminStore.agentExists` returning true is sufficient signal at the resolver, and skip explicit publish for Layer 1 single-node. (Likely answer: skip — xmpqm's whole point was "membership is enough." But verify.)

### 3. PM → Meridian live verify + cleanup

**Bead:** `letta-mobile-bn008.5` (P3, blocked on bn008.4 + bn008.9; both closed)
**What:** Once the tool surface is wired (item 1) AND `xmpqm` membership is exercised end-to-end (item 2 is essentially confirmed), trigger a real PM agent to send Meridian a message via the Iroh path. Confirm `a2a.recv` lands on Meridian's side. THEN retire:
- The `NEEDS-MERIDIAN-DECISION` bead-marker sentinel
- The `meridian-pm-escalation-scan` 15-min cron (id `c0c5e00e`)
- Replace with: "a blocked PM sends Meridian a direct Iroh message." Update PM briefs.
**Evidence required to close bn008.5:**
- Wrapper log shows `a2a.recv fromAgentId=<PM-agent> toAgentId=Meridian` with `outcome=success`.
- Meridian's canonical interactive conversation `conv-be818444` (or whichever is active) shows the message in `messages.jsonl`.
- THEN retire the marker.

### 4. Adjacent (not strictly bn008)

- **`letta-mobile-hj69d`** (P1): self-echo on a2a send. CI test suite re-fires `y3rz.4-verify-*` and the appserver handler doesn't filter `from == self`. One-line guard at `appserver-iroh / a2a.recv` handler. Fix the receiver, not the test infrastructure.
- **`letta-mobile-oi147.1`** (P2): oi147 migration was incomplete. 2 stale `letta_agent-*.json` files remain in `/root/.letta/iroh/identities/`. Either re-trigger migration or add a defensive startup sweep. Cheap fix.
- **`letta-mobile-recipient-wake`** (P0, separate epic dependency): wrapper holds appserver supervisor handle, wakes before fanout when consumer is asleep. PM-letta-mobile has had an asleep consumer for ~24 days as of this session; same shape likely for any other agent whose appserver isn't being kept warm. Block on this for multinode; not a Layer 1 blocker.

---

## Architecture reference

The BookStack page has the full target architecture and is the source of truth for all design decisions:

**URL:** https://knowledge.oculair.ca/books/meridian-architecture/page/inter-agent-messaging-target-architecture

**Book:** Meridian Architecture (book 701)
**Chapter:** Chat Architecture (Inter-Agent Messaging) (chapter 702)
**Page:** Inter-Agent Messaging: Target Architecture (page 703)
**Revision:** 4 (2026-08-11)

The page contains:
- The four-layer architecture (iroh-docs + MemFS + Home Node + iroh transport) — what we're building TOWARD, not where we are now
- Phase 1 (xmpqm) ✅ shipped + verified
- Phase 2 (recipient-wake) — separate epic, not bn008
- Phase 3 (federation + Home Node coordination) — separate epic, not bn008
- Phase 4 (iroh-willow unification) — deferred until 1.0
- Decisions log with all open-question resolutions
- Reviewer comments crediting the external architecture review that caught the gossip-as-lock-authority mistake

---

## File-level pointers (for code review)

| Component | Path | Status |
|---|---|---|
| Router (policy) | `android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/messaging/IrohAgentMessageRouter.kt` | Live; verified on real traffic |
| Receiver (wire) | `android-compose/sharedLogic/src/jvmAndAndroid/kotlin/com/letta/mobile/data/transport/iroh/IrohAgentMessageReceiver.kt` | Live |
| Sender (CLI) | `android-compose/cli/src/main/java/com/letta/mobile/cli/commands/AgentMessageSendCommand.kt` | Live; uses `HostEndpointAddressStore` |
| Address store (NEW) | `android-compose/sharedLogic/src/jvmAndAndroid/kotlin/com/letta/mobile/data/transport/iroh/HostEndpointAddressStore.kt` | Live; writes single `host:` row |
| Wrapper wiring | `android-compose/iroh-wrapper-cli/src/main/kotlin/com/letta/mobile/cli/commands/A2aWiring.kt` | Live; uses `HostEndpointAddressStore` |
| Address resolver | `android-compose/sharedLogic/src/jvmAndAndroid/kotlin/com/letta/mobile/data/transport/iroh/IrohAgentAddressResolver.kt` | Live |

---

## Risks / open items I want flagged

1. **The shell-quoting on the CLI send lost the body content.** When I sent to Lester, the body collapsed to `""` (empty content field) because the multi-line body went through `tr '\n' ' '` and then escaped quotes inside `-PcliArgs="..."`. The envelope was correctly delivered, but the LLM saw an empty body and the system prompt. Need to either fix the CLI's `--body` handling for multi-line input, OR document that senders must use `--body-file`. **Verify this against the next send** — if multi-line bodies are a real use case, it's a small bug worth fixing.

2. **Live operational state during this session.** Wrapper PID 2426180 (was 3723324, killed orphan that had been running 22h). kv file is 1 line as of `Aug 11 09:47`. No external changes since.

3. **`oi147.1` is real but cheap.** 2 stale identity files. Should be a 5-minute fix — add a defensive startup sweep that deletes orphaned `letta_agent-*.json` rows whose bare counterpart exists. Don't kick off a bigger effort.

4. **The `recipient-wake` P0 is still load-bearing for Phase 3.** PM's appserver consumer was asleep for 24+ days as of last check. We confirmed via this session that the Meridian↔appserver link is alive (the send came back to me in real time on the Pixel) but PM is a separate agent. If you do PM→Meridian verification (item 3) and the message sits in PM's a2a-recv queue forever, that's `recipient-wake` biting you. Fix before Phase 3.

5. **Don't expand scope into Phase 3 (Home Node, iroh-docs, gossip).** Those are separate epics with their own bead hierarchies. bn008 is "Layer 1 direct P2P shipping." Layer 2 gossip is explicit epic deferral. Phase 3 is federation, gated on the architecture in the BookStack page.

---

## How to dispatch from here

If you (PM-letta-mobile) are picking this up:

1. **Read the BookStack page** (revision 4) to get the architecture framing.
2. **Verify current state** matches what's in this handoff: `bd show letta-mobile-bn008`, `bd show letta-mobile-bn008.5`, `git log --oneline origin/main --since="24 hours ago"`, and confirm the kv file at `/root/.letta/iroh/agent-addresses.kv` has one `host:` row.
3. **Pick up item 1 (tool surface)** as the priority gate — that's what unblocks everything else.
4. **Don't dispatch workers on items 2 or 3** until item 1 is verified end-to-end.

If a different agent is picking this up, the same steps but please also re-read the BookStack page from the link above. The architecture decisions in there are the contract for what we're building toward; bn008 is just the first step.

---

**End of handoff.** The architecture is sound, the substrate works, the next steps are wiring it into the agent-visible surface. Good luck.