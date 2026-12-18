//! The shell-state v1 and pins v1 wire over the catalog shell document (catalog-v1 §3.3, §6.5).
//!
//! The constellation's genesis node is the shell document's only writer (§4), so every write here
//! runs against the one copy that writer holds, inside one document transaction: a proposal is
//! checked whole (keys in the allowed namespaces, per-entry compare-and-set, the entry and document
//! limits) before anything is written, and then applied whole. Revisions are the document's
//! counters: `docRev` is shell-state v1 `document_revision` and `pinsRev` is pins v1 `revision`.
//!
//! A proposal that changes nothing writes nothing, so its revision stays. Every entry a proposal
//! writes takes that proposal's single new `docRev`, however many entries it writes.

use automerge::transaction::Transactable;
use serde::Deserialize;
use serde_json::{Map, Value, json};

use crate::canonical::canonical_view;
use crate::error::CatalogError;
use crate::ids::DocClass;
use crate::model::{ActorKind, ActorRef, Entry, Pin};
use crate::view::{CatalogView, ShellView, ViewContext, view};
use crate::write::{
    bump, check_key, container, ensure_live, refuse_findings, to_map, write_checked_map,
};

/// Most entries the document may hold.
pub const MAX_ENTRIES: usize = 512;
/// Most encoded bytes of the whole v1 document.
pub const MAX_DOCUMENT_BYTES: usize = 262_144;
/// Most encoded bytes of one entry's value.
pub const MAX_VALUE_BYTES: usize = 8192;
/// Most changes in one proposal.
pub const MAX_CHANGES: usize = 64;
/// Longest key.
pub const MAX_KEY_CHARS: usize = 128;
/// Most pinned agents.
pub const MAX_PINS: usize = 200;
/// Longest pinned agent id.
pub const MAX_AGENT_ID_CHARS: usize = 256;
/// The namespaces a key may lie in (shell-state v1 "Allowed key namespaces").
pub const KEY_NAMESPACES: [&str; 2] = ["appearance.", "composer_draft."];
/// The v1 schema version.
pub const SCHEMA_VERSION: i64 = 1;

/// A v1 refusal, by its wire code.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Refusal {
    /// `revision_conflict`.
    RevisionConflict,
    /// `invalid_request`.
    InvalidRequest,
    /// `too_large`.
    TooLarge,
    /// `state_unreadable`: the stored document is not one this build may write.
    StateUnreadable,
}

impl Refusal {
    /// The wire code.
    #[must_use]
    pub const fn code(self) -> &'static str {
        match self {
            Self::RevisionConflict => "revision_conflict",
            Self::InvalidRequest => "invalid_request",
            Self::TooLarge => "too_large",
            Self::StateUnreadable => "state_unreadable",
        }
    }

    fn into_error(self) -> CatalogError {
        CatalogError::Schema(format!("shell v1: {}", self.code()))
    }

    /// The refusal a [`CatalogError`] from this module carries, if it is one.
    #[must_use]
    pub fn of(error: &CatalogError) -> Option<Self> {
        let CatalogError::Schema(text) = error else {
            return None;
        };
        let code = text.strip_prefix("shell v1: ")?;
        [
            Self::RevisionConflict,
            Self::InvalidRequest,
            Self::TooLarge,
            Self::StateUnreadable,
        ]
        .into_iter()
        .find(|refusal| refusal.code() == code)
    }
}

/// One change of a `shell.state.propose`.
#[derive(Clone, Debug, PartialEq, Eq, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Change {
    /// The entry key.
    pub key: String,
    /// The new value; absent or null removes the entry.
    #[serde(default)]
    pub value: Option<Value>,
    /// The entry's revision in the caller's copy, 0 when it has none.
    pub expected_revision: i64,
}

/// `shell.state.propose` params.
#[derive(Clone, Debug, PartialEq, Eq, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Proposal {
    /// The changes, applied all or none.
    pub changes: Vec<Change>,
}

/// `pins.set` params.
#[derive(Clone, Debug, PartialEq, Eq, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct PinsRequest {
    /// The whole ordered list.
    pub agent_ids: Vec<String>,
    /// The revision the caller's list was based on.
    pub expected_revision: i64,
}

/// Who asked, and when: the serving connection's endpoint (or `host-local`) and the node's clock.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Asker {
    /// The writing node, hex.
    pub node_id: String,
    /// The authenticated endpoint of the shell that asked.
    pub client_id: String,
    /// The node's wall clock.
    pub at_ms: i64,
}

impl Asker {
    fn actor(&self) -> ActorRef {
        ActorRef {
            t: ActorKind::User,
            node_id: self.node_id.clone(),
            client_id: Some(self.client_id.clone()),
            agent_id: None,
        }
    }
}

/// The v1 document of a shell view: `{schema_version, document_revision, entries}`.
#[must_use]
pub fn shell_state_document(shell: &ShellView) -> Value {
    let entries: Map<String, Value> = shell
        .entries
        .iter()
        .filter_map(|(key, entry)| Some((key.clone(), wire_entry(entry)?)))
        .collect();
    json!({
        "schema_version": SCHEMA_VERSION,
        "document_revision": shell.doc_rev,
        "entries": entries,
    })
}

/// The v1 list of a shell view: `{revision, agent_ids}` in pin order.
#[must_use]
pub fn pins_document(shell: &ShellView) -> Value {
    let ids: Vec<&str> = shell.pins.iter().map(|pin| pin.agent_id.as_str()).collect();
    json!({ "revision": shell.pins_rev, "agent_ids": ids })
}

fn wire_entry(entry: &Entry) -> Option<Value> {
    let value: Value = serde_json::from_str(&entry.value_json).ok()?;
    let by = match entry.updated_by.t {
        ActorKind::Agent => json!({ "type": "agent", "agent_id": entry.updated_by.agent_id }),
        _ => json!({
            "type": "user",
            "client_id": entry.updated_by.client_id.as_deref().unwrap_or("host-local"),
        }),
    };
    Some(json!({
        "value": value,
        "revision": entry.rev,
        "updated_by": by,
        "updated_at_ms": entry.updated_at_ms,
    }))
}

/// The writable shell view of `doc`.
fn shell_of<T: Transactable>(doc: &T) -> Result<ShellView, CatalogError> {
    match view(
        DocClass::Shell,
        &canonical_view(doc),
        &ViewContext::default(),
    ) {
        CatalogView::Shell(shell) if shell.header.writable => Ok(shell),
        _ => Err(Refusal::StateUnreadable.into_error()),
    }
}

/// Whether `key` is a v1 key in an allowed namespace.
#[must_use]
pub fn allowed_key(key: &str) -> bool {
    let shaped = !key.is_empty()
        && key.len() <= MAX_KEY_CHARS
        && key
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"._-".contains(&b))
        && key.as_bytes()[0].is_ascii_alphanumeric();
    shaped
        && KEY_NAMESPACES
            .iter()
            .any(|ns| key.len() > ns.len() && key.starts_with(ns))
}

fn check_proposal(proposal: &Proposal) -> Result<(), Refusal> {
    let changes = &proposal.changes;
    if changes.is_empty() || changes.len() > MAX_CHANGES {
        return Err(Refusal::InvalidRequest);
    }
    let mut keys = std::collections::BTreeSet::new();
    for change in changes {
        let repeated = !keys.insert(&change.key);
        if repeated || !well_formed(change) {
            return Err(Refusal::InvalidRequest);
        }
        if encoded(change.value.as_ref()).is_some_and(|text| text.len() > MAX_VALUE_BYTES) {
            return Err(Refusal::TooLarge);
        }
    }
    Ok(())
}

/// A change of an allowed key, based on a revision that can exist.
fn well_formed(change: &Change) -> bool {
    allowed_key(&change.key) && change.expected_revision >= 0
}

fn encoded(value: Option<&Value>) -> Option<String> {
    value.filter(|value| !value.is_null()).map(Value::to_string)
}

/// Applies `proposal` all or none, as shell-state v1 `shell.state.propose`. Returns the v1 document
/// after it and whether it changed.
///
/// # Errors
///
/// A [`Refusal`] (read it back with [`Refusal::of`]), a value the secrets and paths check refuses,
/// or an Automerge error.
pub fn propose<T: Transactable>(
    doc: &mut T,
    proposal: &Proposal,
    asker: &Asker,
) -> Result<(Value, bool), CatalogError> {
    ensure_live(doc)?;
    check_proposal(proposal).map_err(Refusal::into_error)?;
    let shell = shell_of(doc)?;
    let current = |key: &str| shell.entries.get(key).map_or(0, |entry| entry.rev);
    if proposal
        .changes
        .iter()
        .any(|change| current(&change.key) != change.expected_revision)
    {
        return Err(Refusal::RevisionConflict.into_error());
    }
    let effective: Vec<&Change> = proposal
        .changes
        .iter()
        .filter(|change| {
            let stored = shell
                .entries
                .get(&change.key)
                .map(|e| e.value_json.as_str());
            stored.and_then(|s| serde_json::from_str::<Value>(s).ok())
                != change.value.clone().filter(|v| !v.is_null())
        })
        .collect();
    if effective.is_empty() {
        return Ok((shell_state_document(&shell), false));
    }
    let next_rev = shell.doc_rev + 1;
    let planned = planned_entries(&effective, asker, next_rev)?;
    check_size(&shell, &planned)?;
    let rev = bump(doc, "docRev")?;
    let entries = container(doc, "entries")?;
    for (key, entry) in planned {
        match entry {
            Some(mut entry) => {
                entry.rev = rev;
                write_checked_map(doc, &entries, &key, &to_map(&entry))?;
            }
            None => doc.delete(&entries, key.as_str())?,
        }
    }
    Ok((shell_state_document(&shell_of(doc)?), true))
}

/// Each effective change's new entry (None removes it), checked before anything is written.
fn planned_entries(
    effective: &[&Change],
    asker: &Asker,
    rev: i64,
) -> Result<Vec<(String, Option<Entry>)>, CatalogError> {
    effective
        .iter()
        .map(|change| {
            check_key("/entries", &change.key)?;
            let entry = encoded(change.value.as_ref()).map(|value_json| Entry {
                value_json,
                rev,
                updated_by: asker.actor(),
                updated_at_ms: asker.at_ms,
            });
            if let Some(entry) = &entry {
                refuse_findings(&format!("/entries/{}", change.key), &json!(entry))?;
            }
            Ok((change.key.clone(), entry))
        })
        .collect()
}

/// Refuses `too_large` when the v1 document after `planned` would pass the entry or byte limit.
fn check_size(shell: &ShellView, planned: &[(String, Option<Entry>)]) -> Result<(), CatalogError> {
    let mut after = shell.clone();
    for (key, entry) in planned {
        match entry {
            Some(entry) => {
                after.entries.insert(key.clone(), entry.clone());
            }
            None => {
                after.entries.remove(key);
            }
        }
    }
    after.doc_rev += 1;
    let bytes = shell_state_document(&after).to_string().len();
    if after.entries.len() > MAX_ENTRIES || bytes > MAX_DOCUMENT_BYTES {
        return Err(Refusal::TooLarge.into_error());
    }
    Ok(())
}

/// Replaces the pinned agents with `request.agent_ids` (in order) when `expected_revision` is
/// current, as pins v1 `pins.set`. Returns the v1 list after it and whether it changed.
///
/// # Errors
///
/// A [`Refusal`], a refused value, or an Automerge error.
pub fn set_pins<T: Transactable>(
    doc: &mut T,
    request: &PinsRequest,
    asker: &Asker,
) -> Result<(Value, bool), CatalogError> {
    ensure_live(doc)?;
    let ids = pin_ids(request).map_err(Refusal::into_error)?;
    let shell = shell_of(doc)?;
    if shell.pins_rev != request.expected_revision {
        return Err(Refusal::RevisionConflict.into_error());
    }
    let held: Vec<&str> = shell.pins.iter().map(|pin| pin.agent_id.as_str()).collect();
    if held == ids.iter().map(String::as_str).collect::<Vec<_>>() {
        return Ok((pins_document(&shell), false));
    }
    let pins: Vec<(String, Pin)> = ids
        .iter()
        .enumerate()
        .map(|(index, id)| {
            let pin = Pin {
                pos: format!("{index:04}"),
                pinned_at_ms: asker.at_ms,
                by: asker.actor(),
            };
            check_key("/pins", id)?;
            refuse_findings(&format!("/pins/{id}"), &json!(&pin))?;
            Ok((id.clone(), pin))
        })
        .collect::<Result<_, CatalogError>>()?;
    bump(doc, "pinsRev")?;
    let container = container(doc, "pins")?;
    for id in held.iter().filter(|id| !ids.iter().any(|kept| kept == *id)) {
        doc.delete(&container, *id)?;
    }
    for (id, pin) in pins {
        write_checked_map(doc, &container, &id, &to_map(&pin))?;
    }
    Ok((pins_document(&shell_of(doc)?), true))
}

/// The ordered, de-duplicated, trimmed ids of `request`, or `invalid_request`.
fn pin_ids(request: &PinsRequest) -> Result<Vec<String>, Refusal> {
    if request.expected_revision < 0 {
        return Err(Refusal::InvalidRequest);
    }
    let mut ids: Vec<String> = Vec::new();
    for raw in &request.agent_ids {
        let id = raw.trim();
        if id.is_empty() || id.chars().count() > MAX_AGENT_ID_CHARS {
            return Err(Refusal::InvalidRequest);
        }
        if !ids.iter().any(|held| held == id) {
            ids.push(id.to_owned());
        }
    }
    if ids.len() > MAX_PINS {
        return Err(Refusal::InvalidRequest);
    }
    Ok(ids)
}
