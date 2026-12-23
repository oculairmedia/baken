use std::collections::BTreeMap;
use std::sync::{Mutex, MutexGuard, PoisonError};

use crate::bindings::{BindingKey, BindingsStore};
use crate::error::StoreError;

/// In-memory node-local bindings.
#[derive(Default)]
pub(super) struct MemoryBindings {
    values: Mutex<BTreeMap<String, String>>,
}

impl MemoryBindings {
    fn lock(&self) -> MutexGuard<'_, BTreeMap<String, String>> {
        self.values.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

impl BindingsStore for MemoryBindings {
    fn binding(&self, key: &BindingKey) -> Result<Option<String>, StoreError> {
        Ok(self.lock().get(&key.encode()?).cloned())
    }

    fn set_binding(&self, key: &BindingKey, value: &str) -> Result<(), StoreError> {
        self.lock().insert(key.encode()?, value.to_string());
        Ok(())
    }

    fn remove_binding(&self, key: &BindingKey) -> Result<bool, StoreError> {
        Ok(self.lock().remove(&key.encode()?).is_some())
    }

    fn replace_bindings(&self, values: &BTreeMap<BindingKey, String>) -> Result<(), StoreError> {
        let next = values
            .iter()
            .map(|(key, value)| Ok((key.encode()?, value.clone())))
            .collect::<Result<BTreeMap<_, _>, StoreError>>()?;
        *self.lock() = next;
        Ok(())
    }

    fn bindings(&self) -> Result<Vec<(BindingKey, String)>, StoreError> {
        self.lock()
            .iter()
            .map(|(key, value)| Ok((BindingKey::decode(key)?, value.clone())))
            .collect()
    }
}
