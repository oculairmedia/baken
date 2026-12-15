//! E1, E6, E8. Compare exported prefixes and stage complete parts without retaining the file.

use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};

use core_log::fold::FoldError;
use core_log::payload::ManifestEntry;
use sha2::{Digest, Sha256};

use super::{PART_BYTES, ProjectionError, StagedBatch};
use crate::lint::{SecretScanner, StreamCheck};

/// Incremental manifest state of the bytes actually exported, never the torn tail.
#[derive(Default)]
pub(super) struct FileStamp {
    len: u64,
    sha: Sha256,
    prefix: Option<Box<blake3::Hasher>>,
}

impl FileStamp {
    pub(super) fn append(
        &mut self,
        path: &str,
        offset: u64,
        bytes: &[u8],
    ) -> Result<(), FoldError> {
        if self.len != offset {
            return Err(FoldError::OffsetMismatch {
                path: path.to_owned(),
                offset,
                len: self.len,
            });
        }
        self.len += bytes.len() as u64;
        self.sha.update(bytes);
        if super::is_transcript(path) {
            self.prefix.get_or_insert_with(Box::default).update(bytes);
        }
        Ok(())
    }

    pub(super) fn manifest(&self, path: &str) -> ManifestEntry {
        ManifestEntry {
            path: path.to_owned(),
            len: self.len,
            sha256: self.sha.clone().finalize().into(),
        }
    }

    fn matches(&self, file: &mut File) -> io::Result<bool> {
        let mut bytes = file.take(self.len);
        let mut prefix = blake3::Hasher::new();
        let mut sha = Sha256::new();
        let mut buffer = vec![0; 64 * 1024];
        while bytes.limit() != 0 {
            let n = bytes.read(&mut buffer)?;
            if n == 0 {
                return Err(io::ErrorKind::UnexpectedEof.into());
            }
            if self.prefix.is_some() {
                prefix.update(&buffer[..n]);
            } else {
                sha.update(&buffer[..n]);
            }
        }
        Ok(match &self.prefix {
            Some(expected) => expected.finalize() == prefix.finalize(),
            None => self.sha.clone().finalize() == sha.finalize(),
        })
    }
}

/// E1. Locate the last complete line without retaining a possibly very long torn tail.
fn complete_length(file: &mut File, mut end: u64) -> io::Result<u64> {
    let mut buffer = vec![0; 64 * 1024];
    while end > 0 {
        let n = usize::try_from(end).unwrap_or(usize::MAX).min(buffer.len());
        end -= n as u64;
        file.seek(SeekFrom::Start(end))?;
        file.read_exact(&mut buffer[..n])?;
        if let Some(i) = buffer[..n].iter().rposition(|&b| b == b'\n') {
            return Ok(end + i as u64 + 1);
        }
    }
    Ok(0)
}

pub(super) struct Change {
    offset: Option<u64>,
    remaining: u64,
    lines: bool,
}

impl Change {
    /// Leave the reader at the start of the change, whether a rewrite or an append.
    pub(super) fn detect(
        file: &mut File,
        path: &str,
        prior: Option<&FileStamp>,
    ) -> io::Result<Option<Self>> {
        let lines = super::is_transcript(path);
        let len = file.metadata()?.len();
        let end = if lines {
            complete_length(file, len)?
        } else {
            len
        };
        if lines && prior.is_none() && end == 0 {
            return Ok(None);
        }
        file.rewind()?;
        if let Some(old) = prior
            && (old.len == end || (lines && old.len < end))
            && old.matches(file)?
        {
            return Ok((end > old.len).then_some(Self {
                offset: Some(old.len),
                remaining: end - old.len,
                lines,
            }));
        }
        file.rewind()?;
        Ok(Some(Self {
            offset: None,
            remaining: end,
            lines,
        }))
    }

    /// A file is accepted only after the *whole* change passes the scanner, even across
    /// part boundaries or past an oversize line. No part is yet visible to a log reader.
    pub(super) fn stage(
        mut self,
        file: &mut File,
        path: &str,
        batch: &mut StagedBatch,
        scanner: &SecretScanner,
    ) -> Result<(Option<&'static str>, bool), ProjectionError> {
        let mut check = (self.remaining > PART_BYTES as u64).then(|| StreamCheck::new(scanner));
        let mut bytes = Vec::new();
        let mut too_large = false;
        loop {
            let carried = bytes.len();
            let take = usize::try_from(self.remaining)
                .unwrap_or(usize::MAX)
                .min(PART_BYTES - carried);
            bytes.resize(carried + take, 0);
            let chunk = &mut bytes[carried..];
            file.read_exact(chunk)
                .map_err(|e| ProjectionError::io(std::path::Path::new(path), &e))?;
            self.remaining -= take as u64;
            if let Some(scan) = &mut check {
                scan.update(chunk);
            } else if let Some(rule) = scanner.check(chunk) {
                return Ok((Some(rule), false));
            }
            if self.lines
                && self.remaining == 0
                && !bytes.is_empty()
                && bytes.last() != Some(&b'\n')
            {
                return Err(ProjectionError::Io(format!(
                    "{path} changed while scanning"
                )));
            }
            if !too_large {
                let end = if self.lines && self.remaining != 0 {
                    bytes.iter().rposition(|&b| b == b'\n').map_or(0, |i| i + 1)
                } else {
                    bytes.len()
                };
                if end == 0 && !bytes.is_empty() {
                    too_large = true;
                } else {
                    batch.file(path, self.offset, &bytes[..end])?;
                    self.offset = Some(self.offset.unwrap_or_default() + end as u64);
                    bytes.drain(..end);
                }
            }
            if self.remaining == 0 {
                break;
            }
            if too_large {
                bytes.clear();
            }
        }
        Ok((check.and_then(StreamCheck::finish), too_large))
    }
}
