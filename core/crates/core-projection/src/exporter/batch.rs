//! Anonymous staging keeps disk reads, validation and git traversal outside the log transaction.
//! Only offsets and lengths survive between parts. A blocked file or repository can be discarded
//! before any of its entries become visible to the log.

use std::fs::File;
use std::io::{Read, Seek, SeekFrom, Write};

use core_log::payload::Payload;

use super::{Blocked, ProjectionError};

enum Part {
    File { path: String, offset: Option<u64> },
    Encoded(u16),
}

/// A single scan ready for one atomic log append. Dropping it closes the anonymous scratch file.
#[derive(Default)]
pub struct StagedBatch {
    scratch: Option<File>,
    parts: Vec<(Part, usize)>,
    /// Changes excluded by the export rules.
    pub blocked: Vec<Blocked>,
}

impl StagedBatch {
    /// Whether the scan needs a transaction.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.parts.is_empty()
    }

    /// Reads one payload at a time in append order, without reopening the live backend.
    ///
    /// # Errors
    ///
    /// Staging I/O or decoding failed. The caller must abort the entire transaction.
    pub fn payloads(
        &mut self,
    ) -> Result<impl Iterator<Item = Result<Payload, ProjectionError>> + '_, ProjectionError> {
        if let Some(file) = &mut self.scratch {
            file.rewind().map_err(io)?;
        }
        let file = &mut self.scratch;
        Ok(self.parts.iter().map(move |(part, size)| {
            let mut bytes = vec![0; *size];
            file.as_mut()
                .ok_or_else(|| ProjectionError::Io("missing staged file".into()))?
                .read_exact(&mut bytes)
                .map_err(io)?;
            match part {
                Part::File { path, offset: None } => Ok(Payload::file_put(path, bytes, false)),
                Part::File {
                    path,
                    offset: Some(offset),
                } => Ok(Payload::FileAppend {
                    path: path.clone(),
                    offset: *offset,
                    bytes,
                }),
                Part::Encoded(kind) => Payload::decode(*kind, &bytes)
                    .map_err(|e| ProjectionError::Io(format!("invalid staged payload: {e}"))),
            }
        }))
    }

    /// Inspect the exact bytes about to be exported, even if the live file changed during staging.
    pub(super) fn lint_record(
        &mut self,
        path: &str,
        mark: usize,
    ) -> Result<Vec<String>, ProjectionError> {
        let file = self
            .scratch
            .as_mut()
            .ok_or_else(|| ProjectionError::Io("missing staged record".into()))?;
        let end = file.stream_position().map_err(io)?;
        let len: u64 = self.parts[mark..]
            .iter()
            .map(|(_, size)| *size as u64)
            .sum();
        file.seek(SeekFrom::Start(end - len)).map_err(io)?;
        let findings =
            crate::lint::record_lint(path, std::io::BufReader::new(&mut *file)).map_err(io)?;
        file.seek(SeekFrom::Start(end)).map_err(io)?;
        Ok(findings)
    }

    pub(super) fn mark(&self) -> usize {
        self.parts.len()
    }

    pub(super) fn discard_since(&mut self, mark: usize) -> Result<(), ProjectionError> {
        self.parts.truncate(mark);
        let end = self.parts.iter().map(|(_, size)| *size as u64).sum();
        if let Some(file) = &mut self.scratch {
            file.set_len(end).map_err(io)?;
            file.seek(SeekFrom::Start(end)).map_err(io)?;
        }
        Ok(())
    }

    pub(super) fn push(&mut self, payload: &Payload) -> Result<(), ProjectionError> {
        self.write(Part::Encoded(payload.kind()), &payload.encode())
    }

    pub(super) fn file(
        &mut self,
        path: &str,
        offset: Option<u64>,
        bytes: &[u8],
    ) -> Result<(), ProjectionError> {
        self.write(
            Part::File {
                path: path.to_owned(),
                offset,
            },
            bytes,
        )
    }

    fn write(&mut self, part: Part, bytes: &[u8]) -> Result<(), ProjectionError> {
        if self.scratch.is_none() {
            let root = crate::native::directory(&std::env::temp_dir()).map_err(io)?;
            self.scratch = Some(tempfile::tempfile_in(root).map_err(io)?);
        }
        let file = self
            .scratch
            .as_mut()
            .ok_or_else(|| ProjectionError::Io("missing scratch file".into()))?;
        file.write_all(bytes).map_err(io)?;
        self.parts.push((part, bytes.len()));
        Ok(())
    }
}

fn io(error: impl std::fmt::Display) -> ProjectionError {
    ProjectionError::Io(format!("export staging: {error}"))
}

#[cfg(test)]
mod tests {
    use core_store::{MemoryStore, Namespace, Store, StoreError};

    use super::StagedBatch;

    #[test]
    fn interrupted_staging_read_rolls_back_earlier_parts() {
        let mut batch = StagedBatch::default();
        batch.file("a", None, b"one").expect("part 1");
        batch.file("a", Some(3), b"two").expect("part 2");
        batch
            .scratch
            .as_ref()
            .expect("scratch")
            .set_len(4)
            .expect("truncate");
        let store = MemoryStore::new();
        let ns = Namespace::new("parts");
        let mut processed = 0;
        let written = store.write(|txn| {
            for item in batch.payloads().expect("rewind") {
                let payload = item.map_err(|e| StoreError::Corrupt(e.to_string()))?;
                txn.kv_put(ns, b"part", &payload.encode())?;
                processed += 1;
            }
            Ok::<_, StoreError>(())
        });
        assert_eq!(processed, 1);
        assert!(written.is_err());
        assert!(
            store
                .read(|txn| txn.kv_get(ns, b"part"))
                .expect("read")
                .is_none()
        );
    }
}
