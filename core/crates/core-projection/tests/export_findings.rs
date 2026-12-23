//! Projection amendment A1 at the exporter: every store entry has a class, unclassified paths
//! and blocked or oversize exports are findings, files over the part size export in parts, and
//! an agent's reflection settings and metadata move with it.

use std::collections::BTreeSet;
use std::path::Path;

use core_log::fold::StateFold;
use core_log::payload::Payload;
use core_projection::exporter::{ExportBatch, orphan_findings};
use core_projection::layout::{self, ConversationKey, PathClass, classify};
use core_projection::lint::SecretScanner;
use core_projection::testing::{CommitSpec, FixtureStore, commit, expand, write_file};
use core_projection::{Gitoxide, PART_BYTES, StoreExporter};
use core_testkit::contract_path;
use serde_json::Value;

fn fixture() -> (Value, FixtureStore) {
    let text = std::fs::read_to_string(contract_path("projection/projection-v1-store.json"))
        .expect("fixture");
    let value: Value = serde_json::from_str(&text).expect("json");
    let store = FixtureStore::from_json(&value);
    (value, store)
}

fn exporter(root: &Path, agent: &str) -> StoreExporter<Gitoxide> {
    StoreExporter::new(root, Gitoxide, agent, SecretScanner::default())
}

fn transcript_of(agent: &str) -> String {
    let dir = ConversationKey::Default {
        agent: agent.to_owned(),
    }
    .dir_name();
    format!("conversations/{dir}/messages.jsonl")
}

/// I-H3: no `file_put` or `file_append` carries more than a part of content.
fn assert_parts_fit(batch: &ExportBatch) {
    for payload in &batch.payloads {
        let len = match payload {
            Payload::FilePut { content, .. } => content.len(),
            Payload::FileAppend { bytes, .. } => bytes.len(),
            _ => 0,
        };
        assert!(len <= PART_BYTES, "a payload carries {len} bytes");
    }
}

fn fold_of<'a>(payloads: impl IntoIterator<Item = &'a Payload>) -> StateFold {
    let mut fold = StateFold::new();
    for payload in payloads {
        fold.apply(payload).expect("fold");
    }
    fold
}

/// Lines of `width` bytes (newline included) until at least `total` bytes.
fn lines(total: usize, width: usize) -> Vec<u8> {
    let mut out = Vec::with_capacity(total + width);
    let mut n = 0_u64;
    while out.len() < total {
        let head = format!("{{\"type\":\"message\",\"id\":\"m{n:08}\",\"text\":\"");
        let pad = width - head.len() - 3;
        out.extend_from_slice(head.as_bytes());
        out.extend(std::iter::repeat_n(b'x', pad));
        out.extend_from_slice(b"\"}\n");
        n += 1;
    }
    out
}

#[test]
fn every_fixture_path_has_a_class() {
    let (value, store) = fixture();
    let classes = value["classes"].as_object().expect("classes");
    for (path, class) in classes {
        let path = expand(path, &store.agent);
        assert_eq!(
            classify(&path).name(),
            class.as_str().expect("class"),
            "{path}"
        );
    }
    for path in value["files"].as_object().expect("files").keys() {
        assert!(classes.contains_key(path), "{path} has no expected class");
        let class = classify(&expand(path, &store.agent));
        assert_ne!(class, PathClass::Unclassified, "{path}");
    }
    for path in value["unclassified"]
        .as_object()
        .expect("unclassified")
        .keys()
    {
        let path = expand(path, &store.agent);
        assert_eq!(classify(&path), PathClass::Unclassified, "{path}");
    }
}

#[test]
fn local_server_token_stays_out_of_the_log_and_does_not_hide_unknown_files() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let mut exporter = exporter(root, "agent-local-test");
    for token in [b"fixture-1", b"fixture-2"] {
        write_file(root, "ws-token", token).expect("rotate local capability");
        assert!(exporter.scan().expect("scan").payloads.is_empty());
        let checkpoint = exporter.checkpoint(Vec::new(), "p");
        assert!(checkpoint.manifest.is_empty());
        assert!(checkpoint.h1_violations.is_empty());
    }
    write_file(root, "ws-token.copy", b"unknown").expect("write neighbour");
    assert!(exporter.scan().expect("rescan").payloads.is_empty());
    assert_eq!(exporter.findings(), ["U:ws-token.copy"]);
}

#[test]
fn credentials_and_variables_are_node_local_and_never_violations() {
    let (_, store) = fixture();
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    store.write(&Gitoxide, root).expect("write store");
    let node_local = [
        "secrets/local-agent-secrets.json",
        "secrets/mcp-oauth/0123abcd/key",
        "secrets/mcp-oauth/0123abcd/key.backend",
        "secrets/mcp-oauth/0123abcd/key.lock",
        "secrets/mcp-oauth/0123abcd/key.7b0c1f2e-0000-4000-8000-000000000000",
        "variables-x.json",
    ];
    for path in node_local {
        assert!(
            matches!(classify(path), PathClass::NodeLocal(_)),
            "{path} is node-local"
        );
        write_file(root, path, b"synthetic credential\n").expect("write");
    }
    let mut exporter = exporter(root, &store.agent);
    let batch = exporter.scan().expect("scan");
    assert!(batch.blocked.is_empty());
    for payload in &batch.payloads {
        if let Payload::FilePut { path, .. } | Payload::FileAppend { path, .. } = payload {
            assert!(
                !path.starts_with("secrets/") && !path.starts_with("variables-"),
                "{path} must not be exported"
            );
        }
    }
    assert!(exporter.findings().is_empty(), "{:?}", exporter.findings());
    assert!(
        exporter
            .checkpoint(Vec::new(), "p")
            .h1_violations
            .is_empty()
    );
}

#[test]
fn an_unclassified_path_is_reported_once() {
    let (value, store) = fixture();
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    store.write(&Gitoxide, root).expect("write store");
    let strays = strays(&value, &store.agent);
    for stray in &strays {
        write_file(root, &stray.path, b"stray\n").expect("write");
    }
    let expected: Vec<String> = strays
        .iter()
        .map(|stray| stray.finding.clone())
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();

    let mut exporter = exporter(root, &store.agent);
    let batch = exporter.scan().expect("scan");
    assert_eq!(exporter.findings(), expected);
    assert_eq!(exporter.checkpoint(Vec::new(), "p").h1_violations, expected);
    let exported_unclassified: Vec<&str> = batch
        .payloads
        .iter()
        .filter_map(|payload| match payload {
            Payload::FilePut { path, .. } => Some(path.as_str()),
            _ => None,
        })
        .filter(|path| classify(path) == PathClass::Unclassified)
        .collect();
    assert!(
        exported_unclassified.is_empty(),
        "{exported_unclassified:?}"
    );
    // Once per path, scan after scan; gone when the path is.
    exporter.scan().expect("rescan");
    assert_eq!(exporter.findings(), expected);
    for stray in &strays {
        stray.remove(root);
    }
    exporter.scan().expect("scan after cleanup");
    assert!(exporter.findings().is_empty(), "{:?}", exporter.findings());
}

/// A fixture path no rule classifies, and the finding it must produce.
struct Stray {
    path: String,
    finding: String,
}

impl Stray {
    /// Removes the path, or the whole directory its `U:<dir>/` finding names.
    fn remove(&self, root: &Path) {
        let dir = self
            .finding
            .strip_prefix("U:")
            .and_then(|f| f.strip_suffix('/'));
        let native = layout::to_native(root, dir.unwrap_or(&self.path));
        if native.is_dir() {
            std::fs::remove_dir_all(native).expect("remove dir");
        } else if native.exists() {
            std::fs::remove_file(native).expect("remove");
        }
    }
}

/// The fixture's unclassified paths for `agent`.
fn strays(value: &Value, agent: &str) -> Vec<Stray> {
    value["unclassified"]
        .as_object()
        .expect("unclassified")
        .iter()
        .map(|(path, finding)| Stray {
            path: expand(path, agent),
            finding: expand(finding.as_str().expect("finding"), agent),
        })
        .collect()
}

#[test]
fn a_blocked_transcript_is_a_finding() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let agent = "agent-a";
    let transcript = transcript_of(agent);
    write_file(
        root,
        &transcript,
        b"{\"text\":\"my key is sk-ant-api03-abcdefghijklmnopqrstuvwxyz\"}\n",
    )
    .expect("write");
    let mut exporter = exporter(root, agent);
    let batch = exporter.scan().expect("scan");
    assert!(
        batch.payloads.is_empty(),
        "a blocked file is never appended"
    );
    let finding = format!("E6:{transcript}:secret_pattern");
    assert_eq!(exporter.findings(), vec![finding.clone()]);

    write_file(root, &transcript, b"{\"text\":\"my key is redacted\"}\n").expect("clean");
    let batch = exporter.scan().expect("scan");
    assert_eq!(batch.payloads.len(), 1, "the clean transcript is exported");
    assert!(exporter.findings().is_empty());

    // A blocked file that is then deleted never reached the log; its finding goes with it.
    let other = format!(
        "conversations/{}/blobs/request.txt",
        ConversationKey::Default {
            agent: agent.into()
        }
        .dir_name()
    );
    write_file(
        root,
        &other,
        b"{\"text\":\"Authorization: Bearer abcdefghijklmnop\"}\n",
    )
    .expect("write");
    exporter.scan().expect("scan");
    assert_eq!(
        exporter.findings(),
        vec![format!("E6:{other}:secret_pattern")]
    );
    std::fs::remove_file(layout::to_native(root, &other)).expect("remove");
    exporter.scan().expect("scan");
    assert!(exporter.findings().is_empty());
}

#[test]
fn a_file_over_the_part_size_exports_in_parts() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let agent = "agent-a";
    let transcript = transcript_of(agent);
    let dir = ConversationKey::Default {
        agent: agent.into(),
    }
    .dir_name();
    let blob = format!("conversations/{dir}/blobs/scan.bin");
    let text = lines(2 * PART_BYTES + PART_BYTES / 2, 1000);
    let bytes: Vec<u8> = (0..(2 * PART_BYTES + 17))
        .map(|i| u8::try_from(i % 251).expect("byte"))
        .collect();
    write_file(root, &transcript, &text).expect("transcript");
    write_file(root, &blob, &bytes).expect("blob");

    let mut exporter = exporter(root, agent);
    let batch = exporter.scan().expect("scan");
    assert_parts_fit(&batch);
    for path in [&transcript, &blob] {
        let parts: Vec<&Payload> = batch
            .payloads
            .iter()
            .filter(|p| {
                matches!(p, Payload::FilePut { path: q, .. } | Payload::FileAppend { path: q, .. } if q == path)
            })
            .collect();
        assert_eq!(parts.len(), 3, "{path} in three parts");
        assert!(matches!(parts[0], Payload::FilePut { .. }), "{path}");
        assert!(
            parts[1..]
                .iter()
                .all(|p| matches!(p, Payload::FileAppend { .. })),
            "{path}"
        );
    }
    for payload in &batch.payloads {
        if let Payload::FilePut { path, content, .. }
        | Payload::FileAppend {
            path,
            bytes: content,
            ..
        } = payload
            && path == &transcript
        {
            assert_eq!(
                content.last(),
                Some(&b'\n'),
                "a transcript part ends a line"
            );
        }
    }
    let fold = fold_of(&batch.payloads);
    assert_eq!(fold.file(&transcript), Some(text.as_slice()));
    assert_eq!(fold.file(&blob), Some(bytes.as_slice()));
    assert!(exporter.findings().is_empty());
    assert!(exporter.scan().expect("rescan").is_empty());
}

#[test]
fn a_crash_between_parts_resumes_from_the_exported_length() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let agent = "agent-a";
    let transcript = transcript_of(agent);
    let text = lines(PART_BYTES + PART_BYTES / 2, 700);
    write_file(root, &transcript, &text).expect("transcript");
    let batch = exporter(root, agent).scan().expect("scan");
    let first = batch.payloads.first().expect("first part").clone();
    let Payload::FilePut { content, .. } = &first else {
        panic!("the first part is a file_put");
    };
    let exported = content.len() as u64;

    // Only the first part's transaction committed: a new exporter seeds from the log.
    let mut resumed = exporter(root, agent);
    resumed.seed([&first]).expect("seed");
    let batch = resumed.scan().expect("scan");
    assert_parts_fit(&batch);
    match batch.payloads.first() {
        Some(Payload::FileAppend { path, offset, .. }) => {
            assert_eq!(path, &transcript);
            assert_eq!(*offset, exported, "continues at the exported length");
        }
        other => panic!("expected a file_append, got {other:?}"),
    }
    let fold = fold_of(std::iter::once(&first).chain(&batch.payloads));
    assert_eq!(fold.file(&transcript), Some(text.as_slice()));
}

#[test]
fn a_line_over_the_part_size_is_e8() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let agent = "agent-a";
    let transcript = transcript_of(agent);
    let mut text = b"{\"type\":\"session\"}\n".to_vec();
    let before = text.len();
    text.extend(std::iter::repeat_n(b'y', PART_BYTES + 10));
    text.extend_from_slice(b"\n{\"type\":\"message\"}\n");
    write_file(root, &transcript, &text).expect("transcript");

    let mut exporter = exporter(root, agent);
    let batch = exporter.scan().expect("scan");
    assert_parts_fit(&batch);
    let finding = format!("E8:{transcript}:too_large");
    assert_eq!(exporter.findings(), vec![finding.clone()]);
    assert_eq!(batch.blocked.len(), 1);
    assert_eq!(batch.blocked[0].rule, "too_large");
    let fold = fold_of(&batch.payloads);
    assert_eq!(
        fold.file(&transcript),
        Some(&text[..before]),
        "the lines before it are exported"
    );
    // It waits there, scan after scan.
    let again = exporter.scan().expect("rescan");
    assert!(again.payloads.is_empty());
    assert_eq!(exporter.findings(), vec![finding]);

    // Without the long line the file is clean again.
    let mut short = text[..before].to_vec();
    short.extend_from_slice(b"{\"type\":\"message\"}\n");
    write_file(root, &transcript, &short).expect("rewrite");
    let batch = exporter.scan().expect("scan");
    assert!(matches!(
        batch.payloads.as_slice(),
        [Payload::FileAppend { offset, .. }] if *offset == before as u64
    ));
    assert!(exporter.findings().is_empty());
}

#[test]
fn per_agent_settings_are_exported_with_the_agent() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let agent = "agent-local-a";
    let sub = "agent-local-sub";
    let other = "agent-local-other";
    let encoded = |id: &str| {
        use base64::Engine as _;
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(id)
    };
    let ours = [
        format!("reflection-settings/{}.json", encoded(agent)),
        format!("meridian/agent-metadata/{agent}.json"),
        format!("reflection-settings/{}.json", encoded(sub)),
    ];
    let theirs = [
        format!("reflection-settings/{}.json", encoded(other)),
        format!("meridian/agent-metadata/{}.json", encoded(other)),
    ];
    for path in ours.iter().chain(&theirs) {
        write_file(root, path, b"{\"trigger\":\"off\"}\n").expect("write");
    }
    let mut exporter = exporter(root, agent);
    exporter.add_subagent(sub);
    let batch = exporter.scan().expect("scan");
    let puts: BTreeSet<String> = batch
        .payloads
        .iter()
        .filter_map(|p| match p {
            Payload::FilePut { path, .. } => Some(path.clone()),
            _ => None,
        })
        .collect();
    let expected: BTreeSet<String> = ours.iter().cloned().collect();
    assert_eq!(puts, expected);
    assert!(exporter.findings().is_empty());

    std::fs::remove_file(layout::to_native(root, &ours[0])).expect("remove");
    let batch = exporter.scan().expect("scan");
    assert_eq!(
        batch.payloads,
        vec![Payload::FileDelete {
            path: ours[0].clone()
        }]
    );
}

#[test]
fn a_conversation_host_root_stays_in_checkpoint_findings_until_corrected() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let dir = ConversationKey::Conversation { id: "named".into() }.dir_name();
    let path = format!("conversations/{dir}/conversation.json");
    write_file(root, &path, br#"{"agent_id":"a","cwd":"/mnt/team"}"#).expect("write");
    let mut source = exporter(root, "a");
    let batch = source.scan().expect("scan");
    let findings = [format!("I5:{path}:cwd")];
    assert_eq!(source.checkpoint(Vec::new(), "p").h1_violations, findings);

    let mut holder = exporter(root, "a");
    holder.seed(&batch.payloads).expect("seed");
    assert_eq!(holder.findings(), findings);
    write_file(root, &path, br#"{"agent_id":"a","cwd":"workspace:team"}"#).expect("correct");
    assert!(!holder.scan().expect("rescan").is_empty());
    assert!(holder.checkpoint(Vec::new(), "p").h1_violations.is_empty());
}

#[test]
fn a_new_holder_keeps_the_lint_findings_of_seeded_records() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let agent = "agent-a";
    let record = layout::agent_record_path(agent);
    write_file(
        root,
        &record,
        br#"{"id":"agent-a","model":"lmstudio/a-main"}"#,
    )
    .expect("write");
    let mut first = exporter(root, agent);
    let batch = first.scan().expect("scan");
    let finding = format!("I2:{record}:model");
    assert_eq!(first.findings(), vec![finding.clone()]);

    // A new holder (a restart, or the target after a move) seeds from the log; the record is
    // unchanged, so it is not exported again, and its finding still stands.
    let mut holder = exporter(root, agent);
    holder.seed(&batch.payloads).expect("seed");
    assert_eq!(holder.findings(), vec![finding.clone()]);
    assert!(holder.scan().expect("scan").is_empty());
    assert_eq!(holder.findings(), vec![finding]);
}

#[test]
fn an_object_over_the_part_size_blocks_its_repository() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let agent = "agent-a";
    let repo = format!("memfs/{agent}/memory");
    let mut files = std::collections::BTreeMap::new();
    // Force one object batch to be staged before the last blob exceeds the limit.
    files.insert("a.md".to_owned(), "a".repeat(PART_BYTES / 2 + 1));
    files.insert("b.md".to_owned(), "b".repeat(PART_BYTES / 2 + 1));
    files.insert("big.md".to_owned(), "z".repeat(PART_BYTES + 1));
    commit(
        &Gitoxide,
        &layout::to_native(root, &repo),
        agent,
        &[CommitSpec {
            message: "a large note".into(),
            files,
            time: 1_764_100_800,
        }],
    )
    .expect("commit");
    let mut exporter = exporter(root, agent);
    let batch = exporter.scan().expect("scan");
    assert!(
        batch
            .payloads
            .iter()
            .all(|p| !matches!(p, Payload::GitObjects { .. } | Payload::GitRef { .. })),
        "a blocked repository exports none of its changes"
    );
    assert_eq!(exporter.findings(), vec![format!("E8:{repo}:too_large")]);
}

#[test]
fn orphan_audit_is_backend_wide_and_never_assigns_a_conversation() {
    let (value, _) = fixture();
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let mut expected = Vec::new();
    for case in value["ownership_audit"].as_array().expect("cases") {
        let id = case["id"].as_str().expect("id").to_owned();
        let dir = ConversationKey::Conversation { id }.dir_name();
        let prefix = format!("conversations/{dir}");
        write_file(root, &format!("{prefix}/messages.jsonl"), b"{}\n").expect("transcript");
        if let Some(record) = case.get("record") {
            write_file(
                root,
                &format!("{prefix}/conversation.json"),
                record.to_string().as_bytes(),
            )
            .expect("record");
        }
        if case["orphan"].as_bool().expect("orphan flag") {
            expected.push(format!("O:{prefix}/"));
        }
    }
    expected.sort();
    // No agents at all: even the legacy owner is dangling.
    assert_eq!(
        orphan_findings(root).expect("audit").len(),
        expected.len() + 1
    );
    write_file(
        root,
        &layout::agent_record_path("local"),
        br#"{"id":"local"}"#,
    )
    .expect("agent");
    assert_eq!(orphan_findings(root).expect("audit"), expected);
    let mut other = exporter(root, "unrelated");
    assert!(other.scan().expect("scan").payloads.is_empty());
    assert!(other.findings().is_empty());
}

#[test]
fn a_rescan_does_not_keep_the_previous_owner_of_a_named_conversation() {
    let temp = tempfile::tempdir().expect("tempdir");
    let root = temp.path();
    let dir = ConversationKey::Conversation { id: "named".into() }.dir_name();
    let path = format!("conversations/{dir}/conversation.json");
    write_file(root, &path, br#"{"agent_id":"old"}"#).expect("original");
    let mut old = exporter(root, "old");
    assert!(!old.scan().expect("first").payloads.is_empty());
    write_file(root, &path, br#"{"agent_id":"new"}"#).expect("rebind");
    let batch = old.scan().expect("second");
    assert!(
        batch
            .payloads
            .iter()
            .any(|p| matches!(p, Payload::FileDelete { path: removed } if removed == &path))
    );
    assert!(
        !batch
            .payloads
            .iter()
            .any(|p| matches!(p, Payload::FilePut { .. } | Payload::FileAppend { .. }))
    );
}

#[test]
fn a_late_secret_straddling_parts_discards_the_entire_file_and_can_be_retried() {
    let temp = tempfile::tempdir().expect("backend");
    let root = temp.path();
    let path = transcript_of("agent-a");
    let mut body = b"Authorization:".to_vec();
    body.resize(PART_BYTES - 1, b' ');
    body.extend_from_slice(b"\nBearer abcdefgh\n");
    write_file(root, &path, &body).expect("transcript");
    let mut holder = exporter(root, "agent-a");
    let batch = holder.scan().expect("blocked scan");
    assert!(batch.is_empty());
    assert_eq!(batch.blocked[0].rule, "secret_pattern");
    assert!(holder.checkpoint(vec![], "x").manifest.is_empty());
    write_file(root, &path, b"safe\n").expect("repair");
    let retry = holder.scan().expect("retry");
    assert_eq!(
        retry.payloads,
        vec![Payload::file_put(&path, b"safe\n".to_vec(), false)]
    );
    assert!(holder.findings().is_empty());
}

#[test]
fn orphan_audit_ignores_non_directories_and_unknown_keys() {
    let temp = tempfile::tempdir().expect("backend");
    let conversations = temp.path().join("conversations");
    std::fs::create_dir_all(conversations.join("!invalid!")).expect("unknown key");
    let default = ConversationKey::Default {
        agent: "orphan".into(),
    }
    .dir_name();
    std::fs::write(conversations.join(default), b"not a directory").expect("plain file");
    assert!(orphan_findings(temp.path()).expect("audit").is_empty());
}

#[cfg(unix)]
#[test]
fn dirty_conversation_matches_full_scan_without_opening_an_unrelated_transcript() {
    use core_projection::exporter::StreamingExporter;
    use std::collections::BTreeSet;
    let root = tempfile::tempdir().unwrap();
    let chosen = transcript_of("agent-a");
    let other = transcript_of("agent-b");
    for path in [&chosen, &other] {
        let file = root.path().join(path);
        std::fs::create_dir_all(file.parent().unwrap()).unwrap();
        std::fs::write(file, b"{\"text\":\"first\"}\n").unwrap();
    }
    let new = || {
        let mut exporter =
            StreamingExporter::new(root.path(), Gitoxide, "agent-a", SecretScanner::default());
        exporter.add_subagent("agent-b");
        exporter.scan().unwrap();
        exporter
    };
    let mut scoped = new();
    let mut full = new();
    std::fs::write(
        root.path().join(&chosen),
        b"{\"text\":\"rewrite\"}\npartial",
    )
    .unwrap();
    let unrelated = root.path().join(&other);
    std::fs::remove_file(&unrelated).unwrap();
    std::os::unix::fs::symlink(&unrelated, &unrelated).unwrap();
    let encoded = |mut batch: core_projection::exporter::StagedBatch| {
        batch
            .payloads()
            .unwrap()
            .map(|payload| payload.unwrap().encode())
            .collect::<Vec<_>>()
    };
    let paths = BTreeSet::from([chosen.clone()]);
    let actual = encoded(scoped.scan_paths(&paths).unwrap());
    assert!(!actual.is_empty());
    assert!(
        scoped.scan().is_err(),
        "full scan opens the unrelated transcript"
    );
    std::fs::remove_file(&unrelated).unwrap();
    std::fs::write(&unrelated, b"{\"text\":\"first\"}\n").unwrap();
    assert_eq!(actual, encoded(full.scan().unwrap()));
    assert_eq!(scoped.findings(), full.findings());
    std::fs::remove_file(unrelated).unwrap();
    assert!(scoped.scan_paths(&paths).unwrap().is_empty());
    assert!(
        !scoped.scan().unwrap().is_empty(),
        "explicit scan repairs missed removal"
    );
}

/// A scoped scan only trusts the watcher once everything in scope has been reconciled. A subagent
/// registered after its files were written has no later event to report them.
#[test]
fn a_scoped_scan_reconciles_everything_until_the_scope_has_been_scanned() {
    use core_projection::exporter::StreamingExporter;
    let root = tempfile::tempdir().expect("root");
    let main = transcript_of("agent-a");
    let child = transcript_of("agent-b");
    for path in [&main, &child] {
        write_file(root.path(), path, b"{\"text\":\"first\"}\n").expect("transcript");
    }
    let mut exporter =
        StreamingExporter::new(root.path(), Gitoxide, "agent-a", SecretScanner::default());
    let touched = BTreeSet::from([main.clone()]);
    let scan_touched = |exporter: &mut StreamingExporter<Gitoxide>| {
        let mut batch = exporter.scan_paths(&touched).expect("scan");
        batch
            .payloads()
            .expect("payloads")
            .filter_map(|payload| match payload.expect("payload") {
                Payload::FilePut { path, .. } | Payload::FileAppend { path, .. } => Some(path),
                _ => None,
            })
            .collect::<Vec<_>>()
    };
    assert_eq!(scan_touched(&mut exporter), std::slice::from_ref(&main));
    exporter.add_subagent("agent-b");
    assert_eq!(scan_touched(&mut exporter), std::slice::from_ref(&child));

    // Registering the same subagent again changes nothing, so the scan stays scoped.
    exporter.add_subagent("agent-b");
    write_file(
        root.path(),
        &child,
        b"{\"text\":\"first\"}\n{\"text\":\"second\"}\n",
    )
    .expect("append");
    assert!(scan_touched(&mut exporter).is_empty());
    // A flush that failed after its events were consumed asks for a full reconciliation.
    exporter.require_full_scan();
    assert_eq!(scan_touched(&mut exporter), [child]);
}
