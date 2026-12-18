//! placement-v1 P-35a (X3): grants are receiver-owned. Through a move requested from the
//! execution picker (and its return), a move the agent requests while its own turn runs, and a
//! failover, each node keeps its own `grants` files byte for byte: the new holder's runtime starts
//! under the new holder's grants, a rule the new holder revoked stays revoked, and a grants file it
//! never had is not created. Fixture: `placement/placement-v1-grants.json`.

use std::collections::BTreeMap;
use std::path::Path;

use core_testkit::load_value;

use super::{
    AgentId, Gate, Gitoxide, InProcessNetwork, MoveOptions, NodeAddr, TestNode, Value,
    VerifiedPeer, eventually, gate_reads, holder_with_a_turn_in_flight, layout, membership,
    start_node, store_fixture, tip,
};

const FIXTURE: &str = "placement/placement-v1-grants.json";

/// One node's grants: each grants file's bytes, `None` when the node has no such file.
type Grants = BTreeMap<String, Option<Vec<u8>>>;

struct GrantsCase {
    fixture: Value,
}

impl GrantsCase {
    fn load() -> Self {
        Self {
            fixture: load_value(FIXTURE).expect("placement-v1-grants.json"),
        }
    }

    fn files(&self) -> Vec<String> {
        strings(&self.fixture["grants_files"])
    }

    /// The grants `side` (`previous_holder` or `new_holder`) holds, with every absent file `None`.
    fn side(&self, side: &str) -> Grants {
        let held = self.fixture[side].as_object().expect(side);
        self.files()
            .into_iter()
            .map(|file| {
                let bytes = held
                    .get(&file)
                    .map(|text| text.as_str().expect("text").as_bytes().to_vec());
                (file, bytes)
            })
            .collect()
    }

    /// The fixture's change named `name`, checked so a renamed case cannot silently drop out.
    fn change(&self, name: &str) -> &Value {
        let changes = self.fixture["changes"].as_array().expect("changes");
        let change = changes
            .iter()
            .find(|change| change["name"] == name)
            .expect(name);
        assert!(
            change["initiator"].is_string(),
            "{name} names its initiator"
        );
        change
    }

    /// Gives each node its own grants before the agent exists on either.
    fn seed(&self, previous: &TestNode, new: &TestNode) {
        write_grants(&previous.backend, &self.side("previous_holder"));
        write_grants(&new.backend, &self.side("new_holder"));
    }

    /// After a placement change each node holds exactly the grants it was seeded with.
    fn assert_receiver_owned(&self, previous: &TestNode, new: &TestNode, what: &str) {
        let files = self.files();
        assert_eq!(
            read_grants(&previous.backend, &files),
            self.side("previous_holder"),
            "{what}: the previous holder keeps its own grants"
        );
        let held = read_grants(&new.backend, &files);
        assert_eq!(
            held,
            self.side("new_holder"),
            "{what}: the new holder keeps its own grants"
        );
        let permissions = held
            .get("permissions.json")
            .cloned()
            .flatten()
            .expect("the new holder's permissions");
        let permissions = String::from_utf8(permissions).expect("utf-8");
        for rule in strings(&self.fixture["revoked_rules"]) {
            assert!(
                !permissions.contains(&rule),
                "{what}: {rule} was revoked on the new holder and came back"
            );
        }
    }

    /// The runtime a holder started last names no grant: its environment is the node's own.
    fn assert_runtime_env(&self, holder: &TestNode, what: &str) {
        let specs = holder.host.specs();
        let spec = specs.last().expect("the holder started its runtime");
        let keys: Vec<String> = spec.env.keys().cloned().collect();
        assert_eq!(
            keys,
            strings(&self.fixture["runtime_env_keys"]),
            "{what}: runtime environment"
        );
        assert_eq!(
            spec.env["LETTA_LOCAL_BACKEND_DIR"],
            holder.backend.to_string_lossy(),
            "{what}: the runtime reads the holder's own backend"
        );
    }
}

fn strings(value: &Value) -> Vec<String> {
    value
        .as_array()
        .expect("list")
        .iter()
        .map(|item| item.as_str().expect("text").to_owned())
        .collect()
}

fn write_grants(backend: &Path, grants: &Grants) {
    for (file, bytes) in grants {
        let path = backend.join(file);
        match bytes {
            Some(bytes) => std::fs::write(&path, bytes).expect("grant"),
            None if path.exists() => std::fs::remove_file(&path).expect("absent grant"),
            None => {}
        }
    }
}

fn read_grants(backend: &Path, files: &[String]) -> Grants {
    files
        .iter()
        .map(|file| (file.clone(), std::fs::read(backend.join(file)).ok()))
        .collect()
}

const MOVE: MoveOptions = MoveOptions {
    quiesce_timeout_ms: 10_000,
    stop_turn: false,
};

/// Moves `agent` from `from` to `to` once `to` replicated `from`'s line, and waits for `to` to
/// serve it.
async fn move_between(from: &TestNode, to: &TestNode, agent: &AgentId) {
    eventually("the target to replicate the holder's line", || {
        tip(&to.node, agent) == tip(&from.node, agent)
    })
    .await;
    from.node
        .agent(agent)
        .move_to(to.node.id(), MOVE)
        .await
        .expect("move");
    gate_reads(
        &to.node,
        agent,
        Gate::Active,
        "the target to hold the agent",
    )
    .await;
    gate_reads(&from.node, agent, Gate::NotHolder, "the source to see it").await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_picker_move_and_its_return_keep_each_holders_own_grants() {
    let case = GrantsCase::load();
    assert_eq!(case.change("picker_move")["round_trip"], true);
    let store = store_fixture();
    let agent = AgentId::new(store.agent.clone());
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    let (constellation, ops) = membership(None);
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    case.seed(&a, &b);
    a.node.create_agent(&agent).await.expect("create agent");
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");

    move_between(&a, &b, &agent).await;
    case.assert_receiver_owned(&a, &b, "picker move");
    case.assert_runtime_env(&b, "picker move");

    // Back to the previous holder, then to the new holder once more: neither node's grants
    // travel with the agent in either direction.
    move_between(&b, &a, &agent).await;
    case.assert_receiver_owned(&a, &b, "return move");
    case.assert_runtime_env(&a, "return move");
    move_between(&a, &b, &agent).await;
    case.assert_receiver_owned(&a, &b, "second move");
    case.assert_runtime_env(&b, "second move");

    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_move_the_agent_requests_during_its_turn_keeps_each_holders_own_grants() {
    let case = GrantsCase::load();
    case.change("agent_move");
    let store = store_fixture();
    let temp = tempfile::tempdir().expect("tempdir");
    let (a, b, agent, _) = holder_with_a_turn_in_flight(temp.path()).await;
    case.seed(&a, &b);

    // The agent's own turn asks for the move: the move waits for that turn to finish (P-32).
    let handle = a.node.agent(&agent);
    let target = b.node.id();
    let moved = tokio::spawn(async move { handle.move_to(target, MOVE).await });
    gate_reads(
        &a.node,
        &agent,
        Gate::Moving,
        "the holder to wait for the turn",
    )
    .await;
    a.host.turn(&a.backend, &store, 1);
    a.host.finish_turn();
    moved.await.expect("join").expect("move");
    gate_reads(
        &b.node,
        &agent,
        Gate::Active,
        "the target to hold the agent",
    )
    .await;

    // The turn's work moved with the agent; the grants did not.
    let repo = layout::to_native(&b.backend, &store.repo);
    assert!(repo.join("turns").join("1.md").is_file(), "the turn moved");
    case.assert_receiver_owned(&a, &b, "agent move");
    case.assert_runtime_env(&b, "agent move");
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_failover_keeps_each_holders_own_grants() {
    use core_proto::bcbor::Value as Cbor;
    let case = GrantsCase::load();
    case.change("failover");
    let store = store_fixture();
    let agent = AgentId::new(store.agent.clone());
    let temp = tempfile::tempdir().expect("tempdir");
    let network = InProcessNetwork::new();
    // Automatic failover after 1 s without hearing the holder.
    let policy = Cbor::Map(BTreeMap::from([(1, Cbor::Uint(1_000)), (2, Cbor::Uint(0))]));
    let (constellation, ops) = membership(Some(policy));
    let a = start_node(1, temp.path(), &network, constellation, &ops).await;
    let b = start_node(2, temp.path(), &network, constellation, &ops).await;
    store.write(&Gitoxide, &a.backend).expect("fixture store");
    case.seed(&a, &b);
    a.node.create_agent(&agent).await.expect("create agent");
    for (from, to) in [(&a, &b), (&b, &a)] {
        from.node
            .connect(NodeAddr::new(to.node.id()))
            .await
            .expect("connect");
    }
    eventually("the new holder to replicate the line", || {
        tip(&b.node, &agent).is_some() && tip(&b.node, &agent) == tip(&a.node, &agent)
    })
    .await;

    network.partition(
        VerifiedPeer::Node(a.node.id()),
        VerifiedPeer::Node(b.node.id()),
    );
    eventually("the new holder to fail over and start its runtime", || {
        b.node.gate(&agent).ok() == Some(Gate::Active) && !b.host.specs().is_empty()
    })
    .await;
    case.assert_receiver_owned(&a, &b, "failover");
    case.assert_runtime_env(&b, "failover");
    a.node.shutdown().await;
    b.node.shutdown().await;
}
