# Federated Git-Backed Shared Memory Plan

**Status:** Draft  
**Author:** Emmanuel (via Letta Code agent)  
**Date:** 2026-08-11  
**Target:** Multi-agent collaboration stack replacing Letta Cloud sync with iroh P2P federation

---

## 1. Overview and Goals

Letta's shared memory model gives multiple agents access to the same Git-backed files. In the canonical cloud deployment, Letta hosts the Git remote, agents clone beside their MemFS, and `letta shared-memory sync` fast-forwards local checkouts from the cloud remote. This works, but it creates a hard dependency on Letta Cloud and a single central conflict arbiter.

This plan designs a **decentralized replacement** for the cloud sync layer that:

- Preserves the exact Letta MemFS file format (YAML frontmatter + markdown body) so existing skills, agents, and tooling remain compatible.
- Replaces the cloud Git remote with **iroh-based peer-to-peer federation** — any peer can publish commits, any peer can pull them.
- Supports **multi-agent, multi-host** collaboration where agents on different machines converge on consistent shared state without a central server.
- Integrates with the existing `sharedLogic/commonMain` KMP core in letta-mobile so the same shared-state contracts work across Android, desktop, and future native targets.

The result is a stack where an agent's memory files live in a local Git repo, edits are committed locally, and commits propagate across the mesh via iroh — no cloud, no single point of failure, no vendor lock-in.

---

## 2. Storage Layer

### 2.1 Git Repo as Backing Store

Each shared memory "repository" is a standard Git repository. The local checkout lives beside the agent's MemFS at:

```
$MEMORY_DIR/../<repository-name>/
```

This matches Letta's existing convention (`letta shared-memory attach` clones to the same relative path), so any agent that already understands shared memory paths needs no reconfiguration.

The Git repo serves three roles:

1. **Durable store** — every committed snapshot is a recoverable version of shared state.
2. **Conflict boundary** — Git's merge machinery handles concurrent edits; the repo is the unit of consistency.
3. **Transport envelope** — Git objects (commits, trees, blobs) are what iroh propagates between peers.

### 2.2 File Format

Every memory file uses Letta's standard shape: **YAML frontmatter + markdown body**.

```yaml
---
description: "Team conventions for API design and review."
limit: 4096
metadata:
  owner: "letta_agent-c356b54a-8b37-4d53-b9d0-b43164749b6f"
  created: "2026-08-11T00:00:00Z"
  tags: ["conventions", "api"]
---

# API Design Conventions

All REST endpoints follow the JSON:API shape. Collections are plural nouns...
```

| Frontmatter key | Purpose |
|---|---|
| `description` | One-line summary used by agents for relevance scoring |
| `limit` | Token budget hint for context loading |
| `metadata` | Optional structured metadata (owner, timestamps, tags) |

The body is free-form markdown. Agents read and edit both frontmatter and body with normal file tools.

### 2.3 Directory Layout

```
<repository-name>/
├── shared/                  # World-readable shared memory
│   ├── system/              # Loaded into every agent's system prompt
│   │   ├── team-persona.md
│   │   └── conventions.md
│   ├── reference/           # Discoverable on demand, not auto-loaded
│   │   ├── api-design.md
│   │   └── research/
│   └── projects/            # Per-project shared context
│       └── project-alpha/
├── agents/                  # Per-agent private memory (within shared repo)
│   ├── letta_agent-<uuid-1>/
│   │   ├── preferences.md
│   │   └── notes.md
│   └── letta_agent-<uuid-2>/
└── README.md
```

**Key conventions:**

- `shared/system/` files are loaded into the agent's system prompt on every turn (same as MemFS `system/`).
- `shared/reference/` and `shared/projects/` are loaded lazily when relevant.
- `agents/<agent-id>/` is private to that agent — other agents should not read or edit these files. This is a social convention enforced by agent behavior, not Git-level access control (see Identity Model for authentication).
- All files use `.md` extension with YAML frontmatter.

### 2.4 Content-Addressed Storage

Git's object store is already content-addressed: every blob, tree, and commit is keyed by its SHA-1 (or SHA-256) hash. We leverage this in two ways:

1. **Deduplication** — identical file contents across branches or peers share the same blob object, reducing sync traffic.
2. **Integrity verification** — when a peer receives a Git object over iroh, it verifies the hash against the object's content. Corrupt or tampered objects are rejected.

For the iroh sync layer, we additionally use **iroh-sync's content-addressed collection entries** (see Sync Protocol) to map human-readable file paths to Git object hashes, enabling efficient partial syncs.

---

## 3. Sync Protocol

### 3.1 iroh Primitives

The stack uses two iroh subsystems:

| Primitive | Role |
|---|---|
| `iroh-sync` | Replicates a content-addressed key-value collection between peers. Used for propagating Git object hashes and file-path → hash mappings. |
| `iroh-gossip` | Pub-sub topic channels for discovery announcements and lightweight coordination signals (e.g., "I have new commits", "merge in progress"). |

`iroh-sync` is the workhorse. Each peer maintains a **sync collection** per shared memory repository. Collection entries map a file path (the key) to a Git blob hash (the value), along with a monotonic timestamp and the authoring peer's node ID.

`iroh-gossip` is used sparingly:
- A `sync-announce` topic where peers broadcast their current head commit hash for each repo.
- A `merge-signal` topic where a peer announces it is performing a merge, so others can defer writes to the same files.

### 3.2 Peer Discovery

Peers discover each other through a combination of:

1. **Static address book** — the existing `~/.letta/iroh/agent-addresses.kv` file (populated by `seed-agent-address-book.py`) maps `agentId` to iroh node addresses. This is the bootstrap set.
2. **iroh-gossip flood** — once connected, peers advertise their presence on a well-known gossip topic (`letta-shared-memory-v1`). New peers joining the mesh are discovered through floodsub propagation.
3. **Manual ticket exchange** — for air-gapped or privacy-sensitive deployments, peers can exchange iroh connection tickets out-of-band.

Discovery flow:
```
1. Peer A reads agent-addresses.kv → list of known peer node IDs
2. Peer A dials each known peer via iroh Endpoint::connect()
3. On connection, A subscribes to letta-shared-memory-v1 gossip topic
4. A publishes its own presence announcement (node ID + offered repos)
5. Existing peers respond with their repo head hashes
6. A initiates iroh-sync collection sync for each repo
```

### 3.3 Push/Pull Semantics

Sync is **bidirectional and opportunistic**:

- **Push (publish):** When an agent commits a change locally, the commit is written to the local Git repo. A `post-commit` hook (or the agent's sync client) then:
  1. Writes the new file-path → blob-hash entries into the local `iroh-sync` collection.
  2. Publishes the new head commit hash on the gossip `sync-announce` topic.
  3. iroh-sync's built-in epidemic broadcast propagates the new entries to all connected peers.

- **Pull (subscribe):** Each peer runs a background sync loop:
  1. Periodically (or on gossip notification), the peer calls `Collection::sync()` against each connected peer.
  2. iroh-sync exchanges entry timestamps and identifies entries the local peer is missing.
  3. Missing Git objects are requested via a lightweight Git fetch protocol over the same iroh connection.
  4. The local checkout is updated and a merge is attempted if the pull introduces divergent history.

**Sync interval:** Default 30 seconds, with immediate sync triggered by gossip announcements.

### 3.4 Data-Flow Diagram

```
┌─────────────────────────────────────────────────────────────────┐
│  Agent (on Host A)                                              │
│                                                                 │
│  ┌──────────┐    edit    ┌──────────┐   commit   ┌──────────┐ │
│  │  Agent   │───────────>│  File    │───────────>│   Git    │ │
│  │  Logic   │  read      │  System  │  hook      │  Repo    │ │
│  └──────────┘            └──────────┘            └────┬─────┘ │
│       │                                               │        │
│       │ YAML frontmatter + markdown                   │ commit
│       │ (MemFS-compatible)                            │ objects │
│       │                                               ▼        │
│  ┌──────────┐            ┌──────────┐            ┌──────────┐ │
│  │  MemFS   │<──────────>│  Sync    │<──────────>│ iroh-sync│ │
│  │  Store   │  file ops  │  Client  │  entries   │ Collection│ │
│  └──────────┘            └────┬─────┘            └────┬─────┘ │
│                               │                       │        │
│                               │ gossip                │ sync
│                               │ announcements         │ entries│
│                               ▼                       ▼        │
│                        ┌──────────┐            ┌──────────┐   │
│                        │ iroh-    │            │ iroh     │   │
│                        │ gossip   │            │ Endpoint │   │
│                        │ pubsub   │            │ (QUIC)   │   │
│                        └────┬─────┘            └────┬─────┘   │
└─────────────────────────────┼──────────────────────┼──────────┘
                              │  iroh P2P mesh       │
                              │  (encrypted QUIC)    │
┌─────────────────────────────┼──────────────────────┼──────────┐
│  Host B                    │                      │          │
│                            ▼                      ▼          │
│  ┌──────────┐      ┌────────────┐      ┌──────────────┐     │
│  │ iroh     │<────>│ iroh-sync  │<────>│ Git Repo     │     │
│  │ Endpoint │      │ Collection │      │ (local       │     │
│  │ (QUIC)   │      │            │      │  checkout)   │     │
│  └────┬─────┘      └────────────┘      └──────┬───────┘     │
│       │                                       │             │
│  ┌────┴─────┐      ┌────────────┐      ┌──────┴───────┐     │
│  │ iroh-    │      │  Sync      │      │  Agent       │     │
│  │ gossip   │<────>│  Client    │<────>│  Logic       │     │
│  │ pubsub   │      │            │      │              │     │
│  └──────────┘      └────────────┘      └──────────────┘     │
└──────────────────────────────────────────────────────────────┘
```

---

## 4. Conflict Resolution

### 4.1 Git Merge Strategies

When two agents edit the same file concurrently, their commits create divergent branches in the Git history. The sync client handles this with a **merge-on-pull** strategy:

1. **Fast-forward (no conflict):** If the remote head is a descendant of the local head, the local checkout is simply advanced. No merge needed.

2. **Automatic merge (no conflict):** If the remote and local heads diverge but edit different files (or non-overlapping regions of the same file), Git's recursive merge strategy resolves the merge automatically. A merge commit is created with both heads as parents.

3. **Merge conflict:** If the same lines of the same file are edited differently by two agents, Git marks a conflict. The sync client handles this as follows:

### 4.2 Conflict Handling in YAML Frontmatter

YAML frontmatter conflicts are the most dangerous because a malformed frontmatter block can break an agent's memory loading. The strategy:

- **Structured merge for frontmatter:** Before falling back to Git's line-based merge, the sync client parses both versions of the frontmatter as YAML. For scalar fields (`description`, `limit`), the **newer timestamp wins** (based on commit timestamp, with agent ID as tiebreaker). For `metadata` maps, the merge is deep — keys from both versions are preserved, with newer values winning on collision.
- **Conflict markers in body:** If the markdown body has conflicts, standard Git conflict markers (`<<<<<<<`, `=======`, `>>>>>>>`) are left in place. The file's frontmatter is updated to include a `_conflict: true` flag, signaling to agents that the file needs manual resolution.
- **Conflict notification:** When a conflict is detected, the peer publishes a `merge-conflict` event on the gossip topic, including the file path and the conflicting agent IDs. Any agent that sees this can surface it to the user or initiate a resolution protocol.

### 4.3 CRDT Considerations

Git's merge model is **not** a CRDT — it requires coordination (merge commits) and can produce conflicts that need manual resolution. For a fully CRDT-based approach, we would need:

- A CRDT data structure for each file (e.g., a sequence CRDT for text, an LWW-register map for frontmatter).
- A mechanism to serialize CRDT state into Git blobs and back.

**Decision:** We do **not** implement full CRDTs in v1. The rationale:

1. Git merge handles the majority of real-world cases (different files, different sections) automatically.
2. True conflicts (same lines, different content) are semantically ambiguous regardless of CRDT — someone must decide which version is correct.
3. CRDT overhead (per-character metadata, tombstones, garbage collection) is significant and not justified for memory files that are edited infrequently.

**Future path:** If conflict frequency becomes problematic, we can introduce CRDT-backed files for specific high-contention documents (e.g., a shared `team-conventions.md` that everyone edits). The file format would include a `crdt: true` frontmatter flag, and the sync client would use a CRDT merge engine for those files only.

### 4.4 Last-Writer-Wins for Metadata

For the `metadata` frontmatter map, we use **last-writer-wins (LWW) per key**:

- Each metadata key's value is paired with a logical timestamp (Git commit timestamp + microsecond counter).
- On merge, for each key, the value with the higher timestamp wins.
- Ties are broken by comparing agent IDs lexicographically (deterministic, no coordination needed).

This is safe for metadata because metadata is advisory — losing one key's update is not catastrophic, and LWW is simple and deterministic.

---

## 5. Identity Model

### 5.1 Per-Agent Keys

Each agent has an **Ed25519 keypair** stored in `~/.letta/iroh/identities/<agentId>.json`. This is the same identity file already created by `IrohAgentIdentity.loadOrCreate` in the existing letta-mobile iroh wrapper.

The keypair serves two purposes:

1. **Transport authentication** — iroh uses the Ed25519 public key as the node ID. Connections are mutually authenticated via TLS 1.3 with iroh's built-in key exchange.
2. **Commit signing** — Git commits are GPG-signed (or SSH-signed) with the agent's key, so peers can verify the authorship of every commit.

### 5.2 Trust Model

The trust model is **web-of-trust with explicit pinning**:

- **Bootstrap trust:** The `agent-addresses.kv` file is the initial trust anchor. Entries are seeded by an operator (via `seed-agent-address-book.py`) and represent agents the local host explicitly trusts.
- **Transitive trust:** When peer A connects to peer B, and B vouches for peer C (by including C's node ID in a signed gossip announcement), A may choose to connect to C. This is configurable — deployments can require direct pinning for all peers (strict mode) or allow transitive discovery (open mode).
- **Commit verification:** Every commit's signature is verified against the claimed author's public key. Commits with invalid signatures are rejected. The mapping of agent ID to public key is bootstrapped from the address book and can be extended through signed key-announcement messages on the gossip topic.

### 5.3 Access Control

Access control is **file-level and convention-based**:

- Files under `shared/` are readable and writable by all authenticated peers.
- Files under `agents/<agent-id>/` should only be read/written by the owning agent. This is enforced by:
  1. **Agent behavior** — agents are instructed (via system prompt) not to access other agents' private directories.
  2. **Commit signing** — a commit modifying `agents/X/` authored by agent Y is flagged as a policy violation. Peers can reject such commits.
  3. **Future: encrypted sub-repos** — for strong isolation, a subdirectory can be designated as encrypted, with decryption keys shared only with authorized agents. This is out of scope for v1.

### 5.4 Key Rotation

When an agent's key is compromised or rotated:

1. The agent generates a new keypair and updates its identity file.
2. The agent publishes a **key rotation announcement** on the gossip topic, signed with both the old and new keys (proving continuity).
3. Peers update their trust stores and accept commits signed with the new key.
4. The old key is added to a local revocation list.

---

## 6. Tradeoffs vs Letta's Cloud Approach

### 6.1 What Is Gained

| Gain | Explanation |
|---|---|
| **No cloud dependency** | Agents work offline and sync when connectivity is available. No Letta Cloud subscription required. |
| **True P2P** | Any peer can publish; there is no single point of failure or bottleneck. The mesh is resilient to peer churn. |
| **Data sovereignty** | All data stays on premises. No third party has access to agent memory. |
| **Extensibility** | The iroh mesh can carry any payload — not just Git objects. Future extensions (e.g., live collaborative editing, vector index sync) can ride on the same transport. |
| **Compatibility** | The storage layer is standard Git + YAML frontmatter. Any tool that understands Git and markdown works with no changes. |

### 6.2 What Is Lost

| Loss | Explanation | Mitigation |
|---|---|---|
| **No central conflict arbiter** | Letta Cloud can apply server-side merge policies and resolve conflicts deterministically. In P2P, every peer must merge independently, and conflicts may surface differently on different peers. | Use deterministic merge rules (LWW for metadata, structured YAML merge). Conflicts are rare for memory files. |
| **Eventual consistency** | There is no global order of commits. Two peers may temporarily see different versions of a file until sync converges. | Accept eventual consistency as a design constraint. Use commit timestamps and agent IDs for deterministic ordering. |
| **Discovery complexity** | Letta Cloud provides a central registry. In P2P, peers must discover each other through gossip, static config, or manual exchange. | The existing `agent-addresses.kv` provides bootstrap discovery. Gossip handles dynamic discovery after bootstrap. |
| **No central backup** | Letta Cloud backs up agent memory automatically. In P2P, each peer is responsible for its own backups. | Git remotes can be pushed to any persistent storage (another peer, a NAS, a Git hosting service). The stack is storage-agnostic. |
| **Smaller ecosystem** | Letta Cloud offers managed features (vector search, semantic indexing, web UI). P2P stack requires self-hosting these. | Plug in existing self-hosted tools (QMD for semantic search, Graphiti for knowledge graphs) as separate services that read from the same Git repo. |

### 6.3 When to Use Which

- **Use Letta Cloud** when: you want managed infrastructure, central backup, and are okay with cloud dependency.
- **Use this P2P stack** when: you need offline operation, data sovereignty, multi-org collaboration without a shared cloud provider, or resilience to single-point-of-failure.

The two are **not mutually exclusive** — a hybrid deployment could use P2P for local/offline sync and periodically push to a cloud remote for backup and web access.

---

## 7. Integration with Existing KMP Core

### 7.1 Current State

The letta-mobile project already has a `sharedLogic/commonMain` KMP module that contains:

- `MemFsStore` — the shared contract for reading/writing MemFS files.
- `MemFS` data models — file metadata, revisions, commit history.
- `RuntimeEvent` — events describing MemFS mutations.
- `InMemoryMemFsStore` — an in-memory implementation for testing.
- Android `:core` provides the Room-backed `MemFsStore` implementation.

The existing architecture (from `kmp-extraction-current-state.md`) places MemFS as "the memory source of truth for the local runtime" with `RuntimeEvents` describing mutations.

### 7.2 Integration Points

The federated Git-backed shared memory stack integrates with the KMP core at three seams:

**1. `MemFsStore` interface extension**

The existing `MemFsStore` interface needs to be extended with shared-memory-specific operations:

```kotlin
interface MemFsStore {
    // Existing operations
    fun getFiles(): Flow<List<MemFsFile>>
    fun updateFile(path: String, content: String, message: String)
    
    // New: shared memory operations
    fun attachSharedRepo(name: String, remotePeers: List<PeerAddress>)
    fun syncSharedRepo(name: String): Result<SyncResult>
    fun getSharedFiles(repoName: String): Flow<List<MemFsFile>>
    fun getConflicts(repoName: String): List<ConflictRecord>
}
```

These new methods live in `sharedLogic/commonMain` so they are available to all platform targets.

**2. `RuntimeEvent` extensions**

New event types describe shared memory operations:

```kotlin
sealed class RuntimeEvent {
    // Existing events...
    
    data class SharedMemorySyncStarted(val repoName: String, val peerId: String) : RuntimeEvent()
    data class SharedMemorySyncCompleted(val repoName: String, val commitsPulled: Int, val conflicts: List<ConflictRecord>) : RuntimeEvent()
    data class SharedMemoryConflictDetected(val repoName: String, val filePath: String, val conflictingAgents: List<String>) : RuntimeEvent()
}
```

The `RuntimeEventProjector` in `sharedLogic/commonMain` already handles MemFS commits. It is extended to project shared memory events into the local store state.

**3. Platform-specific sync client**

The actual iroh sync client is platform-specific (it depends on the iroh Rust library via JNI/Native). Each platform module provides an implementation:

- **Android:** `androidCore` provides an `IrohSyncClient` that wraps the iroh Java/Kotlin bindings.
- **Desktop (JVM):** `desktopCore` provides the same interface using the JVM iroh library.
- **iOS (future):** iOS Native target provides an `IrohSyncClient` using the iroh Swift bindings.

The platform implementations are injected via DI into the shared `MemFsStore` implementation.

### 7.3 Migration Path

For existing letta-mobile deployments that already use Letta Cloud shared memory:

1. **Phase 1:** Deploy the P2P stack alongside the cloud stack. Agents continue to use cloud sync as the primary path, with P2P as a fallback for offline operation.
2. **Phase 2:** Migrate shared memory repositories from cloud Git remotes to P2P iroh sync. This is a one-time migration: clone the cloud repo locally, attach it to the iroh mesh, and update agent configurations.
3. **Phase 3:** Deprecate cloud sync for shared memory. Agents use P2P exclusively.

The migration is **non-breaking** because the file format and Git repo structure are identical. Only the sync transport changes.

---

## 8. Open Questions

The following questions are unresolved and require further design or experimentation:

### Q1: How do we handle large repositories?

Git sync over iroh works well for small-to-medium repositories (up to a few hundred MB). For large repositories (GB+), full Git fetches become expensive.

**Options:**
- **Partial clone / blobless fetch** — fetch only commit/tree objects, request blobs on demand. Git supports this natively.
- **Sparse checkout** — each agent only syncs the subdirectories it cares about.
- **Content-addressed partial sync** — use iroh-sync's entry-level filtering to sync only files matching a prefix or glob.

**Decision deferred** until we have real-world size data.

### Q2: What is the merge conflict resolution UX?

When a conflict occurs, someone (human or agent) must resolve it. The UX for conflict resolution is not yet designed.

**Options:**
- Agent auto-resolves using LLM judgment (risky — agent might pick the wrong version).
- Surface conflict to human via notification, with a diff view and merge tool.
- Defer to a designated "merge arbiter" agent that handles conflicts for the team.

**Decision deferred** — requires UX design work.

### Q3: How do we prevent sync storms?

In a large mesh (100+ peers), a single commit could trigger a cascade of sync operations as each peer propagates to its neighbors.

**Mitigations:**
- **Gossip dampening** — only announce new heads at a bounded rate (e.g., once per 5 seconds per repo).
- **Sync backoff** — if a peer is already syncing, defer additional sync requests.
- **Spanning tree** — elect a sync topology to reduce redundant transfers.

**Decision deferred** — requires load testing at scale.

### Q4: How do we handle peer identity across multiple hosts?

An agent may run on multiple hosts (e.g., laptop + desktop). Each host has a different iroh node ID. Should they share the same Git signing key, or have per-host keys?

**Options:**
- **Shared signing key** — the agent's Git identity is the same across hosts. Commits from all hosts appear to come from the same author. Requires secure key sync between hosts.
- **Per-host signing key** — each host has its own key. Commits are tagged with both the agent ID (in frontmatter) and the host key (in Git signature). Peers must map host keys to agent IDs.

**Leaning toward:** shared signing key, synced via the same iroh mesh (stored in the agent's private directory, encrypted with a per-agent key).

### Q5: What is the failure mode when a peer is permanently offline?

If peer A makes commits while offline, then comes back online, it must sync its commits to the mesh. If another peer B made conflicting commits in the meantime, A must merge.

This is the standard Git offline workflow and works correctly. The only risk is if A is offline for so long that the mesh has moved on (e.g., a file A edited was deleted by the team). Git merge handles this — A will see the deletion as a conflict and must resolve it.

**No action needed** — this is a well-understood Git behavior.

---

## 9. Implementation Roadmap

| Phase | Scope | Deliverables |
|---|---|---|
| **P0: Storage foundation** | Git repo layout, file format, MemFsStore extensions | `sharedLogic` MemFsStore API, directory layout spec, YAML frontmatter schema |
| **P1: iroh sync client** | iroh-sync collection sync, gossip announcements, peer discovery | `IrohSyncClient` interface + Android implementation, address book integration |
| **P2: Conflict resolution** | Merge-on-pull, YAML frontmatter structured merge, conflict detection | Merge engine, conflict event types, conflict notification on gossip |
| **P3: Identity and auth** | Commit signing, key verification, trust model | GPG/SSH signing integration, key rotation protocol, access control conventions |
| **P4: KMP integration** | Platform DI wiring, RuntimeEvent extensions, migration path | Desktop + Android sync implementations, migration script from cloud to P2P |
| **P5: Hardening** | Large repo handling, sync storm prevention, performance testing | Partial clone support, gossip dampening, load test results |

---

## 10. References

- Letta MemFS docs: `https://docs.letta.com/concepts/memfs/index.md`
- Letta shared memory docs: `https://docs.letta.com/concepts/shared-memory/index.md`
- Letta stateful agents: `https://docs.letta.com/concepts/stateful-agents/index.md`
- iroh documentation: `https://docs.iroh.computer/`
- KMP extraction current state: `/opt/stacks/letta-mobile/docs/architecture/kmp-extraction-current-state.md`
- Iroh agent address book: `/opt/stacks/letta-mobile/docs/deploy/iroh-agent-address-book.md`
- Iroh two-client sync probe: `/opt/stacks/letta-mobile/docs/iroh-two-client-live-sync-probe.md`
