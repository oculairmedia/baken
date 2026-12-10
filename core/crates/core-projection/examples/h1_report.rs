//! Exports every agent of a letta-code backend the way a holder would and reports the H1
//! findings (projection-v1 E9) and payload sizes, without appending anything anywhere.
//!
//! Run it on a COPY of a real store, never the live one (it only reads, but a running App Server
//! keeps writing to the live directory):
//!
//! ```text
//! cargo run --release -p core-projection --example h1_report -- <backend-copy> [--all]
//! ```
//!
//! It prints the number of agents, findings per kind (`I2`, `I5`, `E6`, `E8`, `U`), every `U:`
//! and `E8:` finding, and the largest `file_put`/`file_append` content. With `--all` it prints
//! every finding per agent. It exits 1 when any path is unclassified (I-H4) or a payload carries
//! more than a part (I-H3), and 0 otherwise.

use std::collections::{BTreeMap, BTreeSet};
use std::path::PathBuf;
use std::process::ExitCode;

use core_log::payload::Payload;
use core_projection::layout::{AGENTS_DIR, agent_of_record};
use core_projection::lint::SecretScanner;
use core_projection::{Gitoxide, PART_BYTES, StoreExporter};

fn main() -> ExitCode {
    let mut args = std::env::args().skip(1);
    let Some(root) = args.next().map(PathBuf::from) else {
        eprintln!("usage: h1_report <backend-copy> [--all]");
        return ExitCode::from(2);
    };
    let all = args.any(|arg| arg == "--all");
    let mut agents: Vec<String> = std::fs::read_dir(root.join(AGENTS_DIR))
        .map(|entries| {
            entries
                .flatten()
                .filter_map(|entry| {
                    let name = entry.file_name().to_string_lossy().into_owned();
                    agent_of_record(&format!("{AGENTS_DIR}/{name}"))
                })
                .collect()
        })
        .unwrap_or_default();
    agents.sort();

    let mut kinds: BTreeMap<String, usize> = BTreeMap::new();
    let mut shared: BTreeSet<String> = BTreeSet::new();
    let mut largest = 0_usize;
    let mut payloads = 0_usize;
    let mut failed = 0_usize;
    for agent in &agents {
        let mut exporter = StoreExporter::new(&root, Gitoxide, agent, SecretScanner::default());
        let batch = match exporter.scan() {
            Ok(batch) => batch,
            Err(error) => {
                eprintln!("{agent}: scan failed: {error}");
                failed += 1;
                continue;
            }
        };
        for payload in &batch.payloads {
            let len = match payload {
                Payload::FilePut { content, .. } => content.len(),
                Payload::FileAppend { bytes, .. } => bytes.len(),
                _ => 0,
            };
            largest = largest.max(len);
            payloads += 1;
        }
        let findings = exporter.findings();
        for finding in &findings {
            let kind = finding.split(':').next().unwrap_or_default().to_owned();
            if kind == "U" || kind == "E8" {
                shared.insert(finding.clone());
            }
            *kinds.entry(kind).or_default() += 1;
        }
        if all && !findings.is_empty() {
            println!("{agent}:");
            for finding in &findings {
                println!("  {finding}");
            }
        }
    }

    println!("agents: {} (scan failures: {failed})", agents.len());
    println!("payloads: {payloads}, largest file content: {largest} bytes (part: {PART_BYTES})");
    for (kind, count) in &kinds {
        println!("findings {kind}: {count}");
    }
    for finding in &shared {
        println!("  {finding}");
    }
    let unclassified = shared.iter().any(|f| f.starts_with("U:"));
    if unclassified || largest > PART_BYTES || failed > 0 {
        ExitCode::from(1)
    } else {
        ExitCode::SUCCESS
    }
}
