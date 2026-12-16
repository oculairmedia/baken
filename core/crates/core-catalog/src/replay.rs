//! The agent document's grow-only set of retired deterministic divergence IDs.
//! The journal can replay older signed recordings long after ordinary tombstones expire.

use automerge::ReadDoc;
use serde_json::{Map, Value};

use crate::canonical::root_field;
use crate::error::CatalogError;
use crate::ids::DocClass;
use crate::view::KNOWN_MINOR;

pub(crate) const KEY: &str = "deletedForks";
const RECEIPT_MINOR: i64 = 2;

fn fork_id(id: &str) -> bool {
    uuid::Uuid::try_parse(id).is_ok_and(|uuid| {
        uuid.get_version_num() == 8
            && uuid.get_variant() == uuid::Variant::RFC4122
            && uuid.hyphenated().to_string() == id
    })
}

fn supported(class: DocClass, v: &Value, receipts: Option<&Value>) -> bool {
    match (class, v.as_i64(), receipts) {
        (_, Some(KNOWN_MINOR), None) => true,
        (DocClass::Agent, Some(RECEIPT_MINOR), Some(Value::Object(ids))) => ids
            .iter()
            .all(|(id, flag)| fork_id(id) && flag.as_bool() == Some(true)),
        _ => false,
    }
}

/// Whether the exact schema, minor and receipt representation can be written by this client.
/// Unknown additive versions remain readable. A conflicting version never authorizes a write.
#[must_use]
pub fn supports_writes(class: DocClass, root: &Value) -> bool {
    class.is_catalog()
        && root["schema"].as_str() == class.schema_v1()
        && supported(class, &root["v"], root.get(KEY))
}

// Read just the header and receipts. A full tree scan on every node edit is quadratic.
pub(crate) fn check<D: ReadDoc>(doc: &D) -> Result<DocClass, CatalogError> {
    let schema = root_field(doc, "schema");
    let class = DocClass::ALL
        .into_iter()
        .find(|c| c.is_catalog() && c.schema_v1() == schema.as_str());
    let receipts = doc.get(automerge::ROOT, KEY)?.map(|_| root_field(doc, KEY));
    class
        .filter(|c| supported(*c, &root_field(doc, "v"), receipts.as_ref()))
        .ok_or_else(|| CatalogError::Schema("unsupported catalog revision".into()))
}

// Only a new successor needs this minor. The predecessor and v1 genesis stay byte-for-byte intact.
// A tombstone can precede the signed recording, so its node need never have existed here.
pub(crate) fn carry(root: &mut Map<String, Value>, deleted: &Map<String, Value>) {
    let mut retired = deleted.keys().filter(|id| fork_id(id)).peekable();
    if retired.peek().is_none() {
        return;
    }
    root.insert("v".into(), Value::from(RECEIPT_MINOR));
    let ids = root.entry(KEY).or_insert_with(|| Value::Object(Map::new()));
    if let Some(map) = ids.as_object_mut() {
        for id in retired {
            map.insert(id.clone(), Value::Bool(true));
        }
    }
}
