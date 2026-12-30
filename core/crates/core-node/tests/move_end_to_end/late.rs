use super::*;

fn folders(node: &Node<MemoryStore>, agent: &AgentId) -> Vec<String> {
    node.replication(agent)
        .expect("status")
        .expect("log")
        .late_write_folders
}

async fn restart(node: Node<MemoryStore>, root: &Path) -> Node<MemoryStore> {
    let store = Arc::clone(node.store());
    node.shutdown().await;
    let network = InProcessNetwork::new();
    let (id, ops) = membership(Some(core_proto::bcbor::Value::Map(BTreeMap::from([(
        8,
        core_proto::bcbor::Value::Uint(1500),
    )]))));
    let cfg = NodeConfig::new(
        Arc::new(key(1)),
        root.join("node1/backend"),
        root.join("node1/data"),
        id,
        ops,
    );
    Node::start(
        cfg,
        store,
        Arc::new(network.carrier(VerifiedPeer::Node(key(1).node_id()))),
        Arc::new(FakeHost::default()),
    )
    .await
    .expect("restart")
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn stop_write_survives_return_without_reaching_target() {
    let tmp = tempfile::tempdir().expect("temp");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(tmp.path()).await;
    let rel = expand("reflection-settings/{agent_b64}.json", agent.as_str());
    let path = a.backend.join(&rel);
    let original = std::fs::read(&path).expect("original");
    *a.host.late_write.lock().expect("late") = Some(path.clone());
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    eventually("archived", || folders(&a.node, &agent).len() == 1).await;
    let kept = folders(&a.node, &agent);
    assert_eq!(std::fs::read(b.backend.join(rel)).expect("B"), original);
    b.node
        .agent(&agent)
        .move_to(a.node.id(), options)
        .await
        .expect("return");
    gate_reads(&a.node, &agent, Gate::Active, "A active").await;
    assert_eq!(std::fs::read(path).expect("rebuilt"), original);
    assert_eq!(folders(&a.node, &agent), kept);
    assert!(
        tree(Path::new(&kept[0]))
            .values()
            .any(|bytes| bytes == b"late")
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn clean_commit_then_changes_and_deletion_across_restarts() {
    let tmp = tempfile::tempdir().expect("temp");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(tmp.path()).await;
    let rel = expand("reflection-settings/{agent_b64}.json", agent.as_str());
    let path = a.backend.join(&rel);
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    assert!(folders(&a.node, &agent).is_empty());
    b.node.shutdown().await;
    let mut node = a.node;
    for (i, data) in ["first", "second", ""].iter().enumerate() {
        if data.is_empty() {
            std::fs::remove_file(&path).expect("delete");
        } else {
            std::fs::write(&path, data).expect("late");
        }
        node = restart(node, tmp.path()).await;
        eventually("new snapshot", || folders(&node, &agent).len() == i + 1).await;
    }
    let kept = folders(&node, &agent);
    assert!(kept.iter().any(|dir| {
        std::fs::read_to_string(Path::new(dir).join("manifest.json"))
            .expect("manifest")
            .contains("null")
    }));
    node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn failed_archive_blocks_return_and_retries() {
    let tmp = tempfile::tempdir().expect("temp");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(tmp.path()).await;
    let rel = expand("reflection-settings/{agent_b64}.json", agent.as_str());
    let path = a.backend.join(&rel);
    let blocker = tmp.path().join("node1/data/late-writes");
    std::fs::write(&blocker, b"blocked").expect("block");
    *a.host.late_write.lock().expect("late") = Some(path.clone());
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("commit");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    let failed = || {
        a.node
            .replication(&agent)
            .expect("status")
            .expect("log")
            .late_write_scan_failed
    };
    eventually("failure visible", failed).await;
    assert!(
        b.node
            .agent(&agent)
            .move_to(a.node.id(), options)
            .await
            .is_err()
    );
    assert_eq!(std::fs::read(&path).expect("untouched"), b"late");
    std::fs::remove_file(blocker).expect("unblock");
    eventually("retry", || !failed() && folders(&a.node, &agent).len() == 1).await;
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn untouched_memory_repository_is_not_a_late_write() {
    let tmp = tempfile::tempdir().expect("temp");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(tmp.path()).await;
    assert!(layout::memfs_repo_of(&a.backend, agent.as_str()).is_some());
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    b.node
        .agent(&agent)
        .move_to(a.node.id(), options)
        .await
        .expect("return");
    gate_reads(&a.node, &agent, Gate::Active, "A active").await;
    assert!(folders(&a.node, &agent).is_empty());
    a.node.shutdown().await;
    b.node.shutdown().await;
}

#[derive(Clone, Copy)]
enum MemoryEdit {
    Commit,
    DeleteBranch,
    PackRefs,
    Dirty,
}

fn prepare_memory_refs(repo: &Path, edit: MemoryEdit) -> core_projection::RepoRefs {
    use core_projection::GitBackend as _;
    let refs = Gitoxide.refs(repo).expect("refs");
    let main = &refs
        .refs
        .iter()
        .find(|(name, _)| name == "refs/heads/main")
        .expect("main")
        .1;
    if matches!(edit, MemoryEdit::DeleteBranch) {
        Gitoxide
            .set_refs(repo, &[("refs/heads/spare".into(), main.clone())], None)
            .expect("branch");
    }
    refs
}

fn pack_main(repo: &Path, refs: &core_projection::RepoRefs) {
    use core_projection::GitBackend as _;
    let main = &refs
        .refs
        .iter()
        .find(|(name, _)| name == "refs/heads/main")
        .expect("main")
        .1;
    std::fs::write(
        repo.join(".git/packed-refs"),
        format!("{} refs/heads/main\n", hex::encode(main)),
    )
    .expect("pack");
    std::fs::remove_file(repo.join(".git/refs/heads/main")).expect("loose");
    assert_eq!(&Gitoxide.refs(repo).expect("packed"), refs);
}

async fn memory_return(edit: MemoryEdit) {
    use core_projection::GitBackend as _;
    let tmp = tempfile::tempdir().expect("temp");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(tmp.path()).await;
    let repo = layout::checked_memory_repo(&a.backend, agent.as_str())
        .expect("repo")
        .expect("memory");
    let refs = prepare_memory_refs(&repo, edit);
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    let late = repo.join("late.md");
    match edit {
        MemoryEdit::Commit | MemoryEdit::Dirty => {
            std::fs::write(&late, b"late memory").expect("edit");
            if matches!(edit, MemoryEdit::Commit) {
                Gitoxide
                    .commit_memory(&repo, &[1; 32], 123_456)
                    .expect("commit")
                    .expect("changed");
            }
        }
        MemoryEdit::DeleteBranch => {
            std::fs::remove_file(repo.join(".git/refs/heads/spare")).expect("delete");
        }
        MemoryEdit::PackRefs => pack_main(&repo, &refs),
    }
    b.node
        .agent(&agent)
        .move_to(a.node.id(), options)
        .await
        .expect("return");
    gate_reads(&a.node, &agent, Gate::Active, "A active").await;
    assert!(!late.exists());
    let kept = folders(&a.node, &agent);
    if matches!(edit, MemoryEdit::PackRefs) {
        assert!(kept.is_empty());
    } else {
        assert_eq!(kept.len(), 1);
        let files = tree(Path::new(&kept[0]));
        let manifest = std::str::from_utf8(&files["manifest.json"]).expect("manifest");
        match edit {
            MemoryEdit::DeleteBranch => assert!(manifest.contains("refs/heads/spare")),
            MemoryEdit::Commit => {
                assert!(manifest.contains("objects") && manifest.contains("refs/heads/main"));
            }
            MemoryEdit::Dirty => assert!(
                manifest.contains("late.md") && files.values().any(|bytes| bytes == b"late memory")
            ),
            MemoryEdit::PackRefs => unreachable!(),
        }
    }
    a.node.shutdown().await;
    b.node.shutdown().await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn late_memory_commit() {
    memory_return(MemoryEdit::Commit).await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn late_branch_deletion() {
    memory_return(MemoryEdit::DeleteBranch).await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn packed_refs_without_change() {
    memory_return(MemoryEdit::PackRefs).await;
}
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn dirty_memory() {
    memory_return(MemoryEdit::Dirty).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn clean_restart_reads_no_object_batches_or_temp_repositories() {
    let tmp = tempfile::tempdir().expect("temp");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(tmp.path()).await;
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    eventually("source scan", || a.node.late_scan_counts().0 > 0).await;
    assert_eq!(a.node.late_scan_counts(), (1, 0, 0));
    b.node.shutdown().await;
    let stale = tmp.path().join("node1/data/late-checkouts/abandoned");
    std::fs::create_dir_all(&stale).expect("simulate crash");
    let node = restart(a.node, tmp.path()).await;
    eventually("restart scan", || node.late_scan_counts().0 > 0).await;
    assert_eq!(node.late_scan_counts(), (1, 0, 0));
    assert!(
        !node
            .replication(&agent)
            .expect("status")
            .expect("log")
            .late_write_scan_failed
    );
    assert!(!stale.exists());
    node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn long_paths_survive_staging_install_late_scan_and_return() {
    let temp = tempfile::tempdir().expect("temp");
    let mut root = temp.path().to_owned();
    while root.as_os_str().len() < 265 {
        root.push("deep-owner-private-root");
    }
    let (a, b, agent, options) = holder_with_a_turn_in_flight(&root).await;
    let repo = layout::memfs_repo_of(&a.backend, agent.as_str()).expect("fixture repo");
    let source = layout::to_native(&a.backend, &repo);
    assert!(source.as_os_str().len() >= 300);
    let relative = format!("{}memory.md", "long-memory-directory/".repeat(13));
    assert!(relative.len() > 260);
    core_projection::testing::write_file(&source, &relative, b"sealed").expect("deep memory");
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("outbound");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    let target = layout::to_native(&b.backend, &repo);
    assert_eq!(
        std::fs::read(layout::to_native(&target, &relative)).expect("installed"),
        b"sealed"
    );
    let config = std::fs::read_to_string(target.join(".git").join("config")).expect("git config");
    assert!(!config.contains(r"\\?\") && !config.contains("//?/"));
    #[cfg(windows)]
    assert!(config.to_ascii_lowercase().contains("longpaths"));
    let live = layout::to_native(&source, &relative);
    std::fs::write(&live, b"late memory").expect("edit after move");
    b.node
        .agent(&agent)
        .move_to(a.node.id(), options)
        .await
        .expect("return");
    gate_reads(&a.node, &agent, Gate::Active, "A active").await;
    assert_eq!(std::fs::read(live).expect("restored"), b"sealed");
    let saved = folders(&a.node, &agent);
    assert_eq!(saved.len(), 1);
    assert!(!saved[0].starts_with(r"\\?\"));
    let files = tree(Path::new(&saved[0]));
    assert!(files.values().any(|bytes| bytes == b"late memory"));
    assert!(
        std::str::from_utf8(&files["manifest.json"])
            .expect("manifest")
            .contains(&relative)
    );
    a.node.shutdown().await;
    b.node.shutdown().await;
}

/// The scan rebuilds the sealed state from the log when the local objects are gone. Attributes
/// of the memory repository must not make an unchanged file look like a late write.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn rebuilt_memory_with_attributes_is_not_a_late_write() {
    let temp = tempfile::tempdir().expect("temp");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    let repo = layout::checked_memory_repo(&a.backend, agent.as_str())
        .expect("path")
        .expect("repo");
    std::fs::write(repo.join(".gitattributes"), "note.txt text eol=crlf\n").expect("attributes");
    std::fs::write(repo.join("note.txt"), "one\ntwo\n").expect("note");
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    eventually("source scan", || a.node.late_scan_counts().0 > 0).await;
    let objects = repo.join(".git/objects");
    let hidden = temp.path().join("objects");
    std::fs::rename(&objects, &hidden).expect("hide objects");
    std::fs::create_dir(&objects).expect("empty object store");
    let node = restart(a.node, temp.path()).await;
    eventually("rebuilding scan", || node.late_scan_counts().0 > 0).await;
    assert_eq!(node.late_scan_counts().2, 1, "the sealed state was rebuilt");
    let status = node.replication(&agent).expect("status").expect("log");
    assert!(!status.late_write_scan_failed);
    for folder in &status.late_write_folders {
        let files = tree(Path::new(folder));
        let manifest = std::str::from_utf8(&files["manifest.json"]).expect("manifest");
        assert!(!manifest.contains("note.txt"), "{manifest}");
    }
    node.shutdown().await;
    b.node.shutdown().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn unreachable_memory_objects_survive_return() {
    use core_projection::GitBackend as _;
    let temp = tempfile::tempdir().expect("temp");
    let (a, b, agent, options) = holder_with_a_turn_in_flight(temp.path()).await;
    a.host.finish_turn();
    a.node
        .agent(&agent)
        .move_to(b.node.id(), options)
        .await
        .expect("move");
    gate_reads(&b.node, &agent, Gate::Active, "B active").await;
    let path = layout::checked_memory_repo(&a.backend, agent.as_str())
        .expect("path")
        .expect("repo");
    let chain = core_projection::testing::chain(
        agent.as_str(),
        None,
        &[CommitSpec {
            message: "index only".into(),
            files: BTreeMap::from([("late.md".into(), "unpublished".into())]),
            time: 123,
        }],
    );
    Gitoxide
        .write_objects(&path, &chain.objects)
        .expect("loose");
    b.node
        .agent(&agent)
        .move_to(a.node.id(), options)
        .await
        .expect("return");
    gate_reads(&a.node, &agent, Gate::Active, "A active").await;
    let saved = folders(&a.node, &agent);
    let repo = layout::memfs_repo_of(&a.backend, agent.as_str()).expect("repo");
    assert!(saved.iter().any(|dir| {
        Gitoxide
            .objects_since(
                &layout::to_native(Path::new(dir), &repo),
                &chain.commits,
                &|_| false,
            )
            .is_ok()
    }));
    a.node.shutdown().await;
    b.node.shutdown().await;
}
