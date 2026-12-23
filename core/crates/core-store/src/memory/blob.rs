use std::sync::Arc;

use super::MemoryTxn;
use crate::blob::BlobStore;
use crate::error::StoreError;
use crate::ids::BlobHash;

impl BlobStore for MemoryTxn<'_> {
    fn blob(&self, hash: &BlobHash) -> Result<Option<Vec<u8>>, StoreError> {
        Ok(self.state.blobs.get(hash).map(|bytes| bytes.to_vec()))
    }

    fn blob_len(&self, hash: &BlobHash) -> Result<Option<u64>, StoreError> {
        Ok(self.state.blobs.get(hash).map(|bytes| bytes.len() as u64))
    }

    fn blob_range(
        &self,
        hash: &BlobHash,
        range: std::ops::Range<usize>,
    ) -> Result<Option<Vec<u8>>, StoreError> {
        Ok(self
            .state
            .blobs
            .get(hash)
            .and_then(|bytes| bytes.get(range))
            .map(<[u8]>::to_vec))
    }

    fn put_blob(&mut self, hash: &BlobHash, bytes: &[u8]) -> Result<bool, StoreError> {
        if let Some(existing) = self.state.blobs.get(hash) {
            return if existing.len() == bytes.len() {
                Ok(false)
            } else {
                Err(StoreError::Conflict(format!(
                    "blob {hash:?} is stored with another length"
                )))
            };
        }
        self.state_mut().blobs.insert(*hash, Arc::from(bytes));
        Ok(true)
    }

    fn delete_blob(&mut self, hash: &BlobHash) -> Result<bool, StoreError> {
        if !self.state.blobs.contains_key(hash) {
            return Ok(false);
        }
        Ok(self.state_mut().blobs.remove(hash).is_some())
    }
}
