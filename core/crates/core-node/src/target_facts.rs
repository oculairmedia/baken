//! What a target knows when it checks a prepare (placement-v1 P-31) or a move check (A2-3).

use core_log::Pos;
use core_log::payload::{Checkpoint, Payload};
use core_placement::pipeline::TargetFacts;
use core_store::{BindingKey, LogId, Store};

use crate::node::{Inner, NodeError};

impl<S: Store + 'static> Inner<S> {
    /// What a target knows when it checks a prepare or a move check (P-31, A2-3), from its replica of `log_id`. A move
    /// check reuses it per canonical tip (A2-7); a real prepare always derives it afresh.
    pub(crate) fn target_facts(
        &self,
        log_id: LogId,
        replica: Option<Pos>,
    ) -> Result<TargetFacts, NodeError> {
        let line = self.canonical(log_id, None)?;
        let mut fold = core_log::fold::StateFold::new();
        let mut latest: Option<Checkpoint> = None;
        for (_, payload) in &line {
            fold.apply(payload)
                .map_err(core_projection::ProjectionError::from)?;
            if let Payload::Checkpoint(checkpoint) = payload {
                latest = Some(checkpoint.clone());
            }
        }
        let manifest = fold.manifest();
        let path_conflicts = core_projection::materialize::conflicts(
            &self.config.backend_dir,
            manifest.iter().map(|entry| entry.path.as_str()),
        )?;
        let mut profiles = std::collections::BTreeSet::new();
        for entry in manifest {
            let is_record =
                entry.path.starts_with("agents/") || entry.path.ends_with("/conversation.json");
            if !is_record {
                continue;
            }
            if let Some(model) = fold
                .file(&entry.path)
                .and_then(|b| serde_json::from_slice::<serde_json::Value>(b).ok())
                .and_then(|v| v.get("model").and_then(|m| m.as_str()).map(str::to_owned))
                && model.starts_with("profile/")
            {
                profiles.insert(model);
            }
        }
        let bindings = self.store.bindings();
        let missing_profiles = profiles
            .into_iter()
            .filter(|p| {
                bindings
                    .binding(&BindingKey::ModelProfile(p.clone()))
                    .ok()
                    .flatten()
                    .is_none()
            })
            .collect();
        Ok(TargetFacts {
            path_conflicts,
            store_format: core_log::allowlist::STORE_FORMAT,
            runtime_parity: self.parity.clone(),
            missing_profiles,
            h1_violations: latest.map(|c| c.h1_violations).unwrap_or_default(),
            replica,
        })
    }
}
