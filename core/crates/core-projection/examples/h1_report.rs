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
//! every finding per agent. It reports orphan directories once per backend (O).
//! It exits 1 for orphans, unclassified paths (I-H4) or a payload carries
//! more than a part (I-H3), and 0 otherwise.

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use core_log::payload::Payload;
use core_projection::exporter::StreamingExporter;
use core_projection::exporter::orphan_findings;
use core_projection::layout::{AGENTS_DIR, agent_of_record};
use core_projection::lint::SecretScanner;
use core_projection::{Gitoxide, PART_BYTES, ProjectionError};

/// What the report adds up over every agent.
#[derive(Default)]
struct Report {
    agents: usize,
    failed: usize,
    payloads: usize,
    largest: usize,
    kinds: BTreeMap<String, usize>,
    shared: BTreeSet<String>,
}

impl Report {
    fn scan(&mut self, exporter: &mut StreamingExporter<Gitoxide>) -> Result<(), ProjectionError> {
        let mut batch = exporter.scan()?;
        for item in batch.payloads()? {
            self.largest = self.largest.max(content_len(&item?));
            self.payloads += 1;
        }
        Ok(())
    }

    fn add_findings(&mut self, findings: &[String]) {
        for finding in findings {
            let kind = finding.split(':').next().unwrap_or_default().to_owned();
            if matches!(kind.as_str(), "U" | "E8" | "O") {
                self.shared.insert(finding.clone());
            }
            *self.kinds.entry(kind).or_default() += 1;
        }
    }

    fn print(&self) {
        println!("agents: {} (scan failures: {})", self.agents, self.failed);
        println!(
            "payloads: {}, largest file content: {} bytes (part: {PART_BYTES})",
            self.payloads, self.largest
        );
        for (kind, count) in &self.kinds {
            println!("findings {kind}: {count}");
        }
        for finding in &self.shared {
            println!("  {finding}");
        }
    }

    /// I-H4 and I-H3 hold, and every agent could be scanned.
    fn passes(&self) -> bool {
        let incomplete = self
            .shared
            .iter()
            .any(|f| f.starts_with("U:") || f.starts_with("O:"));
        !incomplete && self.largest <= PART_BYTES && self.failed == 0
    }
}

fn main() -> ExitCode {
    let mut args = std::env::args().skip(1);
    let Some(root) = args.next().map(PathBuf::from) else {
        eprintln!("usage: h1_report <backend-copy> [--all]");
        return ExitCode::from(2);
    };
    let all = args.any(|arg| arg == "--all");
    let agents = agents_of(&root);
    let mut report = Report {
        agents: agents.len(),
        ..Report::default()
    };
    match orphan_findings(&root) {
        Ok(findings) => report.add_findings(&findings),
        Err(error) => {
            eprintln!("conversation audit failed: {error}");
            report.failed += 1;
        }
    }
    for agent in &agents {
        report_agent(&root, agent, all, &mut report);
    }
    report.print();
    if report.passes() {
        ExitCode::SUCCESS
    } else {
        ExitCode::from(1)
    }
}

/// Exports `agent` and adds it to `report`; with `all`, prints its findings.
fn report_agent(root: &Path, agent: &str, all: bool, report: &mut Report) {
    let mut exporter = StreamingExporter::new(root, Gitoxide, agent, SecretScanner::default());
    if let Err(error) = report.scan(&mut exporter) {
        eprintln!("{agent}: scan failed: {error}");
        report.failed += 1;
        return;
    }
    let findings = exporter.findings();
    report.add_findings(&findings);
    if all && !findings.is_empty() {
        println!("{agent}:\n  {}", findings.join("\n  "));
    }
}

/// The agents whose records are in the backend, sorted.
fn agents_of(root: &Path) -> Vec<String> {
    let Ok(entries) = std::fs::read_dir(root.join(AGENTS_DIR)) else {
        return Vec::new();
    };
    let mut agents: Vec<String> = entries
        .flatten()
        .filter_map(|entry| {
            let name = entry.file_name().to_string_lossy().into_owned();
            agent_of_record(&format!("{AGENTS_DIR}/{name}"))
        })
        .collect();
    agents.sort();
    agents
}

fn content_len(payload: &Payload) -> usize {
    match payload {
        Payload::FilePut { content, .. } => content.len(),
        Payload::FileAppend { bytes, .. } => bytes.len(),
        _ => 0,
    }
}
