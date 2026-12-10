//! E8: no payload carries more than [`PART_BYTES`] of content. A longer file change goes out as a
//! `file_put` and then `file_append`s (a transcript is cut after a `\n`), and git objects go in
//! batches of at most a part.

use core_log::hashes::GitAlgo;
use core_log::payload::{GitObject, Payload};

use super::{ExportBatch, PART_BYTES};

/// What a file's bytes on disk add to the log's copy.
pub(super) enum Change {
    /// The whole file, from offset 0.
    Put(Vec<u8>),
    /// New bytes at the exported length.
    Append { offset: u64, bytes: Vec<u8> },
}

impl Change {
    pub(super) fn bytes(&self) -> &[u8] {
        match self {
            Self::Put(bytes) | Self::Append { bytes, .. } => bytes,
        }
    }

    const fn offset(&self) -> u64 {
        match self {
            Self::Put(_) => 0,
            Self::Append { offset, .. } => *offset,
        }
    }
}

/// Pushes `change` for `path` as payloads of at most [`PART_BYTES`] of content. With `lines` (a
/// transcript) each part ends after a `\n`; when one line is longer than a part, the parts before
/// it are pushed and `true` is returned.
pub(super) fn push_parts(
    batch: &mut ExportBatch,
    path: &str,
    change: &Change,
    lines: bool,
) -> bool {
    let bytes = change.bytes();
    let (cuts, too_large) = if lines {
        line_cuts(bytes)
    } else {
        (byte_cuts(bytes.len()), false)
    };
    let mut start = 0;
    for (index, end) in cuts.into_iter().enumerate() {
        let part = bytes[start..end].to_vec();
        batch.payloads.push(match change {
            Change::Put(_) if index == 0 => Payload::file_put(path, part, false),
            _ => Payload::FileAppend {
                path: path.to_owned(),
                offset: change.offset() + start as u64,
                bytes: part,
            },
        });
        start = end;
    }
    too_large
}

/// Part ends for a file cut at [`PART_BYTES`]; an empty file is one empty part.
fn byte_cuts(len: usize) -> Vec<usize> {
    if len == 0 {
        return vec![0];
    }
    (1..=len.div_ceil(PART_BYTES))
        .map(|n| (n * PART_BYTES).min(len))
        .collect()
}

/// Part ends for complete transcript lines, each part at most [`PART_BYTES`], and whether a line
/// longer than a part stopped the cut there. Empty bytes are one empty part.
fn line_cuts(bytes: &[u8]) -> (Vec<usize>, bool) {
    if bytes.is_empty() {
        return (vec![0], false);
    }
    let mut cuts = Vec::new();
    let mut start = 0;
    while start < bytes.len() {
        let window = &bytes[start..bytes.len().min(start + PART_BYTES)];
        let end = if start + window.len() == bytes.len() {
            bytes.len()
        } else if let Some(newline) = window.iter().rposition(|b| *b == b'\n') {
            start + newline + 1
        } else {
            return (cuts, true);
        };
        cuts.push(end);
        start = end;
    }
    (cuts, false)
}

/// Pushes `objects` as `git_objects` payloads of at most [`PART_BYTES`] of content each (one
/// object over a part goes alone; the exporter refuses those before calling this).
pub(super) fn push_objects(
    batch: &mut ExportBatch,
    repo: &str,
    algo: GitAlgo,
    objects: Vec<GitObject>,
) {
    let mut chunk: Vec<GitObject> = Vec::new();
    let mut bytes = 0;
    for object in objects {
        if bytes + object.content.len() > PART_BYTES && !chunk.is_empty() {
            batch.payloads.push(Payload::GitObjects {
                repo: repo.to_owned(),
                algo,
                objects: std::mem::take(&mut chunk),
            });
            bytes = 0;
        }
        bytes += object.content.len();
        chunk.push(object);
    }
    if !chunk.is_empty() {
        batch.payloads.push(Payload::GitObjects {
            repo: repo.to_owned(),
            algo,
            objects: chunk,
        });
    }
}
