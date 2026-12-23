use super::{MemoryTxn, fits_i64};
use crate::error::StoreError;
use crate::ids::DocId;
use crate::registry::{CatalogDoc, DocRegistry, DocState};

impl DocRegistry for MemoryTxn<'_> {
    fn catalog_doc(&self, doc_id: &DocId) -> Result<Option<CatalogDoc>, StoreError> {
        Ok(self.state.docs.get(doc_id).cloned())
    }

    fn catalog_docs(&self) -> Result<Vec<CatalogDoc>, StoreError> {
        Ok(self.state.docs.values().cloned().collect())
    }

    fn register_doc(&mut self, doc: &CatalogDoc) -> Result<(), StoreError> {
        fits_i64(doc.registered_at_ms, "registered_at_ms")?;
        self.state_mut().docs.insert(doc.doc_id, doc.clone());
        Ok(())
    }

    fn set_doc_state(&mut self, doc_id: &DocId, doc_state: DocState) -> Result<(), StoreError> {
        if !self.state.docs.contains_key(doc_id) {
            return Err(StoreError::NotFound(format!("catalog doc {doc_id:?}")));
        }
        if let Some(doc) = self.state_mut().docs.get_mut(doc_id) {
            doc.state = doc_state;
        }
        Ok(())
    }

    fn remove_doc(&mut self, doc_id: &DocId) -> Result<bool, StoreError> {
        if !self.state.docs.contains_key(doc_id) {
            return Ok(false);
        }
        Ok(self.state_mut().docs.remove(doc_id).is_some())
    }
}
