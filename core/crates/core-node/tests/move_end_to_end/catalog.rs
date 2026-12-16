use super::{AgentId, Duration, MemoryStore, Node, NodeAddr, TestNode, eventually, tip};

pub(super) async fn initial_owner(
    a: &TestNode,
    b: &TestNode,
    agent: &AgentId,
) -> (core_catalog::DocUrl, core_proto::Epoch) {
    a.node
        .connect(NodeAddr::new(b.node.id()))
        .await
        .expect("connect");
    b.node
        .connect(NodeAddr::new(a.node.id()))
        .await
        .expect("connect");
    eventually("B to replicate A's line", || {
        tip(&b.node, agent).is_some() && tip(&b.node, agent) == tip(&a.node, agent)
    })
    .await;

    let url = listed_agent(&b.node, agent).await;
    let stranded = a
        .node
        .placement(agent)
        .expect("placement")
        .expect("holder")
        .epoch;
    (url, stranded)
}

/// Wait for the existing placement copy to bring the agent document onto B.
async fn listed_agent(node: &Node<MemoryStore>, agent: &AgentId) -> core_catalog::DocUrl {
    use core_catalog::{CatalogView, DocUrl, ViewContext};
    let root = node
        .membership()
        .view()
        .catalog_root()
        .expect("catalog root");
    let url = DocUrl::new(core_store::DocId::from_bytes(root.0));
    for _ in 0..300 {
        let verified = node
            .catalog_placements()
            .await
            .is_ok_and(|all| all.get(agent).is_some_and(|p| p.verified));
        if verified
            && let Ok(CatalogView::Constellation(directory)) =
                node.catalog().view(&url, &ViewContext::default()).await
        {
            let doc = directory
                .agents
                .get(agent.as_str())
                .and_then(|agent| agent.entry.doc_url.as_ref());
            if let Some(doc) = doc {
                return doc.parse().expect("agent document");
            }
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    panic!("timed out waiting for agent catalog");
}

pub(super) async fn assert_catalog_branch(
    node: &Node<MemoryStore>,
    url: core_catalog::DocUrl,
    agent: &AgentId,
    stranded: core_proto::Epoch,
) {
    use core_catalog::{CatalogView, ViewContext};
    let parent = format!("default:{}", agent.as_str());
    let id = core_log::hashes::uuid_text(&core_log::hashes::c2_divergence_node_id(
        agent.as_str(),
        &parent,
        &stranded,
    ));
    for _ in 0..300 {
        if let Ok(CatalogView::Agent(tree)) =
            node.catalog().view(&url, &ViewContext::default()).await
            && let Some(branch) = tree.conversations.get(&id)
        {
            assert_eq!(tree.conversations.len(), 1, "no invented parent");
            assert_branch_parent(branch, agent, &parent);
            assert_evidence(branch, node, stranded);
            return;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    panic!("timed out waiting for canonical divergence in agent catalog");
}

fn assert_branch_parent(branch: &core_catalog::view::TreeNode, agent: &AgentId, parent: &str) {
    use core_catalog::model::NodeKind;
    assert_eq!(branch.kind, NodeKind::Divergence);
    assert_eq!(branch.agent_id, agent.as_str());
    assert_eq!(branch.parent_id.as_deref(), Some(parent));
    assert!(
        branch.orphan,
        "the original conversation is not in this catalog"
    );
}

fn assert_evidence(
    branch: &core_catalog::view::TreeNode,
    observer: &Node<MemoryStore>,
    stranded: core_proto::Epoch,
) {
    use core_catalog::model::ResolutionState;
    assert_eq!(branch.detail["lastCommonMessageId"], "ui-msg-2");
    assert_eq!(branch.detail["strandedHolder"], stranded.claimant.to_hex());
    assert_eq!(branch.detail["detectedBy"], observer.id().to_hex());
    assert_eq!(
        branch.resolution.as_ref().expect("resolution").state,
        ResolutionState::Open
    );
    let point = branch.fork_point.as_ref().expect("fork point");
    assert_eq!(point.last_shared_message_id.as_deref(), Some("ui-msg-2"));
    assert_eq!(point.log_seq, branch.detail["lastCommonLogSeq"].as_i64());
}
