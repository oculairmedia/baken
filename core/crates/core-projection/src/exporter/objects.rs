//! Stage a repository one object at a time. A refusal discards all its prior parts and refs.

use core_log::hashes::GitAlgo;
use core_log::payload::{GitObject, Payload};

use super::{PART_BYTES, SecretScanner, StagedBatch, TOO_LARGE};
use crate::GitError;

type Refusal = (&'static str, &'static str);

pub(super) struct ObjectBatch<'a> {
    batch: &'a mut StagedBatch,
    repo: &'a str,
    algo: GitAlgo,
    scanner: &'a SecretScanner,
    objects: Vec<GitObject>,
    bytes: usize,
    refusal: Option<Refusal>,
}

impl<'a> ObjectBatch<'a> {
    pub(super) fn new(
        batch: &'a mut StagedBatch,
        repo: &'a str,
        algo: GitAlgo,
        scanner: &'a SecretScanner,
    ) -> Self {
        Self {
            batch,
            repo,
            algo,
            scanner,
            objects: Vec::new(),
            bytes: 0,
            refusal: None,
        }
    }

    pub(super) fn add(&mut self, object: GitObject) -> Result<(), GitError> {
        if self.refusal.is_some_and(|(code, _)| code == "E6") {
            return Ok(());
        }
        if let Some(rule) = self.scanner.check(&object.content) {
            self.refusal = Some(("E6", rule));
        } else if object.content.len() > PART_BYTES {
            self.refusal = Some(("E8", TOO_LARGE));
        }
        if self.refusal.is_none() {
            if self.bytes + object.content.len() > PART_BYTES {
                self.flush()?;
            }
            self.bytes += object.content.len();
            self.objects.push(object);
        }
        Ok(())
    }

    fn flush(&mut self) -> Result<(), GitError> {
        if !self.objects.is_empty() {
            self.batch
                .push(&Payload::GitObjects {
                    repo: self.repo.to_owned(),
                    algo: self.algo,
                    objects: std::mem::take(&mut self.objects),
                })
                .map_err(|e| GitError::Operation(e.to_string()))?;
            self.bytes = 0;
        }
        Ok(())
    }

    pub(super) fn finish(mut self, oversized: bool) -> Result<Option<Refusal>, GitError> {
        if oversized && self.refusal.is_none() {
            self.refusal = Some(("E8", TOO_LARGE));
        }
        if self.refusal.is_none() {
            self.flush()?;
        }
        Ok(self.refusal)
    }
}
