use std::ops::Bound;

use super::MemoryTxn;
use crate::error::StoreError;
use crate::kv::{KvEntry, KvStore, Namespace};

impl KvStore for MemoryTxn<'_> {
    fn kv_get(&self, namespace: Namespace, key: &[u8]) -> Result<Option<Vec<u8>>, StoreError> {
        Ok(self.state.kv.get(&(namespace, key.to_vec())).cloned())
    }

    fn kv_scan_prefix(
        &self,
        namespace: Namespace,
        prefix: &[u8],
    ) -> Result<Vec<KvEntry>, StoreError> {
        let start = (namespace, prefix.to_vec());
        Ok(self
            .state
            .kv
            .range((Bound::Included(start), Bound::Unbounded))
            .take_while(|((space, key), _)| *space == namespace && key.starts_with(prefix))
            .map(|((_, key), value)| (key.clone(), value.clone()))
            .collect())
    }

    fn kv_put(&mut self, namespace: Namespace, key: &[u8], value: &[u8]) -> Result<(), StoreError> {
        self.state_mut()
            .kv
            .insert((namespace, key.to_vec()), value.to_vec());
        Ok(())
    }

    fn kv_delete(&mut self, namespace: Namespace, key: &[u8]) -> Result<bool, StoreError> {
        let key = (namespace, key.to_vec());
        if !self.state.kv.contains_key(&key) {
            return Ok(false);
        }
        Ok(self.state_mut().kv.remove(&key).is_some())
    }
}
