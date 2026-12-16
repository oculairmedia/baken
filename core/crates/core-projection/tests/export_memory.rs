//! Measure the holder's export path in a separate process so unrelated suites cannot raise
//! the peak. The fixture and verifier each hold at most one transcript part at a time.
#![cfg(target_os = "linux")]

use std::io::Write as _;

use core_log::payload::Payload;
use core_projection::exporter::StreamingExporter;
use core_projection::layout::ConversationKey;
use core_projection::lint::SecretScanner;
use core_projection::{Gitoxide, PART_BYTES};

fn peak_kib() -> usize {
    let status = std::fs::read_to_string("/proc/self/status").expect("process memory counters");
    status
        .lines()
        .find_map(|line| line.strip_prefix("VmHWM:"))
        .and_then(|line| line.split_whitespace().next())
        .and_then(|value| value.parse().ok())
        .expect("Linux peak resident set")
}

#[test]
fn first_export_of_a_large_transcript_does_not_retain_its_parts() {
    const PARTS: usize = 16;
    let root = tempfile::tempdir().expect("backend");
    let agent = "agent-one";
    let key = ConversationKey::Default {
        agent: agent.into(),
    }
    .dir_name();
    let dir = root.path().join("conversations").join(key);
    std::fs::create_dir_all(&dir).expect("conversation");
    {
        let mut transcript = std::fs::File::create(dir.join("messages.jsonl")).expect("create");
        let mut line = vec![b'x'; PART_BYTES];
        line[PART_BYTES - 1] = b'\n';
        for _ in 0..PARTS {
            transcript.write_all(&line).expect("write part");
        }
    }

    let before = peak_kib();
    let mut exporter =
        StreamingExporter::new(root.path(), Gitoxide, agent, SecretScanner::default());
    let mut batch = exporter.scan().expect("stage");
    let mut seen = 0;
    for payload in batch.payloads().expect("read") {
        let bytes = match payload.expect("part") {
            Payload::FilePut { content, .. } if seen == 0 => content,
            Payload::FileAppend { offset, bytes, .. } if offset == seen => bytes,
            _ => panic!("unexpected part"),
        };
        assert_eq!(bytes.len(), PART_BYTES);
        assert_eq!(bytes.last(), Some(&b'\n'));
        seen += bytes.len() as u64;
    }
    assert_eq!(seen, (PARTS * PART_BYTES) as u64);
    assert_eq!(
        exporter.checkpoint(Vec::new(), "test").manifest[0].len,
        seen
    );
    assert!(exporter.scan().expect("unchanged rescan").is_empty());
    let growth = peak_kib().saturating_sub(before);
    eprintln!("64 MiB first export and rescan raised peak RSS by {growth} KiB");
    assert!(
        growth < 48 * 1024,
        "retained a whole transcript: {growth} KiB"
    );
}
