//! The exporter's checks before a payload is appended: the H1 lint (E5) and the secret
//! deny-scanner (E6).

use std::sync::LazyLock;

use regex::Regex;
use regex::bytes::Regex as BytesRegex;
use regex_automata::dfa::{Automaton, dense};
use regex_automata::util::{primitives::StateID, syntax};
use serde_json::Value;

use crate::layout::{AGENTS_DIR, CONVERSATIONS_DIR};

static ABSOLUTE_PATH: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(^|[\s(\x22'=])([A-Za-z]:[\\/]|/(home|Users|root|tmp)/)").expect("valid regex")
});

/// The deny-scanner's shapes (E6). A provider key shape counts only at the start of a token: at the
/// start of the bytes or after a byte that is not a letter, digit, `_` or `-`, so the `sk-` inside
/// `task-…` or `ask-…`, or an `AKIA` inside a base64 run, is not a key.
static SECRET: LazyLock<BytesRegex> = LazyLock::new(|| {
    BytesRegex::new(concat!(
        r"(?:^|(?-u:[^A-Za-z0-9_-]))(?:",
        r"sk-ant-[A-Za-z0-9_-]{16,}",
        r"|sk-(proj-)?[A-Za-z0-9_-]{32,}",
        r"|ghp_[A-Za-z0-9]{30,}",
        r"|xox[abp]-[A-Za-z0-9-]{10,}",
        r"|AKIA[0-9A-Z]{16}",
        r")",
        r"|-----BEGIN [A-Z ]*PRIVATE KEY-----",
        r"|(?i-u:authorization:\s*(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,})",
    ))
    .expect("valid regex")
});

/// Bindings shorter than this are not scanned for (they would match ordinary text).
const MIN_BINDING_LEN: usize = 8;

/// The H1 lint of an agent record or conversation record about to be exported (E5, A1-6). Returns
/// one finding per broken rule, as `I<n>:<path>:<field>`: I2 for a model that is not a profile, I5
/// for an absolute host path in a path field. `system` and transcripts are content and are never
/// linted, and conversation ids are not linted (A1-5): a counter id is a path-collision hazard the
/// move refuses as a path conflict.
#[must_use]
pub fn h1_lint(path: &str, content: &[u8]) -> Vec<String> {
    let is_agent = path.starts_with(&format!("{AGENTS_DIR}/"));
    let is_conversation =
        path.starts_with(&format!("{CONVERSATIONS_DIR}/")) && path.ends_with("/conversation.json");
    if !is_agent && !is_conversation {
        return Vec::new();
    }
    record_lint(path, content).unwrap_or_default()
}

const PATH_FIELDS: [&str; 5] = [
    "cwd",
    "description",
    "memory_dir",
    "memoryDir",
    "MEMORY_DIR",
];

// A record can cross operating systems. Recognize POSIX roots and UNC paths even when
// the exporter runs elsewhere, but keep the narrower prose matcher for descriptions.
fn has_host_path(field: &str, text: &str) -> bool {
    let path = text.trim_start();
    (field != "description" && (path.starts_with('/') || path.starts_with(r"\\")))
        || ABSOLUTE_PATH.is_match(text)
}

/// Skip system prompts and other unrelated record data without copying it into a JSON tree.
struct LintFields;

impl<'de> serde::de::Visitor<'de> for LintFields {
    type Value = serde_json::Map<String, Value>;

    fn expecting(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("a backend record")
    }

    fn visit_map<M: serde::de::MapAccess<'de>>(
        self,
        mut fields: M,
    ) -> Result<Self::Value, M::Error> {
        let mut record = serde_json::Map::new();
        while let Some(key) = fields.next_key::<String>()? {
            if key == "model" || PATH_FIELDS.contains(&key.as_str()) {
                record.insert(key, fields.next_value()?);
            } else {
                fields.next_value::<serde::de::IgnoredAny>()?;
            }
        }
        Ok(record)
    }
}

pub(crate) fn record_lint(path: &str, reader: impl std::io::Read) -> std::io::Result<Vec<String>> {
    use serde::Deserializer as _;
    let mut decoder = serde_json::Deserializer::from_reader(reader);
    let record = match decoder
        .deserialize_map(LintFields)
        .and_then(|fields| decoder.end().map(|()| fields))
    {
        Ok(record) => record,
        Err(error) if error.is_io() => return Err(error.into()),
        Err(_) => return Ok(Vec::new()),
    };
    let mut findings = Vec::new();
    if let Some(Value::String(model)) = record.get("model")
        && !model.is_empty()
        && !model.starts_with("profile/")
    {
        findings.push(format!("I2:{path}:model"));
    }
    for field in PATH_FIELDS {
        if let Some(Value::String(text)) = record.get(field)
            && has_host_path(field, text)
        {
            findings.push(format!("I5:{path}:{field}"));
        }
    }
    Ok(findings)
}

/// The secret deny-scanner (E6): provider key shapes, `Authorization:` headers, PEM private keys,
/// and the node's own binding values.
#[derive(Clone, Debug, Default)]
pub struct SecretScanner {
    bindings: Vec<Vec<u8>>,
}

impl SecretScanner {
    /// A scanner that also refuses any of `bindings` (the node's binding values).
    #[must_use]
    pub fn new(bindings: impl IntoIterator<Item = String>) -> Self {
        Self {
            bindings: bindings
                .into_iter()
                .filter(|value| value.len() >= MIN_BINDING_LEN)
                .map(String::into_bytes)
                .collect(),
        }
    }

    /// The rule a payload's bytes break, if any.
    #[must_use]
    pub fn check(&self, bytes: &[u8]) -> Option<&'static str> {
        if SECRET.is_match(bytes) {
            return Some("secret_pattern");
        }
        self.bindings
            .iter()
            .any(|value| {
                bytes
                    .windows(value.len())
                    .any(|window| window == value.as_slice())
            })
            .then_some("binding_value")
    }
}

// The header and PEM expressions have unbounded whitespace. A fixed overlap at
// part boundaries cannot reproduce a whole-change scan. Carry the DFA state instead.
static STREAM_SECRET: LazyLock<dense::DFA<Vec<u32>>> = LazyLock::new(|| {
    dense::Builder::new()
        .syntax(syntax::Config::new().utf8(false))
        .thompson(regex_automata::nfa::thompson::Config::new().utf8(false))
        .build(SECRET.as_str())
        .expect("the byte scanner's regular expression")
});

/// The state of one deny scan across arbitrarily split bytes, including token boundaries.
pub(crate) struct StreamCheck<'a> {
    scanner: &'a SecretScanner,
    state: StateID,
    secret: bool,
    binding: bool,
    suffix: Vec<u8>,
}

impl<'a> StreamCheck<'a> {
    pub(crate) fn new(scanner: &'a SecretScanner) -> Self {
        Self {
            scanner,
            state: STREAM_SECRET
                .start_state_forward(&regex_automata::Input::new(b""))
                .expect("start"),
            secret: false,
            binding: false,
            suffix: Vec::new(),
        }
    }

    pub(crate) fn update(&mut self, bytes: &[u8]) {
        for &byte in bytes {
            self.state = STREAM_SECRET.next_state(self.state, byte);
            if STREAM_SECRET.is_match_state(self.state) {
                self.secret = true;
                return;
            }
        }
        self.check_bindings(bytes);
    }

    fn check_bindings(&mut self, bytes: &[u8]) {
        if self.binding || self.scanner.bindings.is_empty() {
            return;
        }
        self.suffix.extend_from_slice(bytes);
        let mut overlap = 0;
        for value in &self.scanner.bindings {
            if self
                .suffix
                .windows(value.len())
                .any(|candidate| candidate == value.as_slice())
            {
                self.binding = true;
                return;
            }
            overlap = overlap.max(value.len() - 1);
        }
        self.suffix
            .drain(..self.suffix.len().saturating_sub(overlap));
    }

    pub(crate) fn finish(self) -> Option<&'static str> {
        if self.secret || STREAM_SECRET.is_match_state(STREAM_SECRET.next_eoi_state(self.state)) {
            Some("secret_pattern")
        } else {
            self.binding.then_some("binding_value")
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn structured_paths_are_checked_independently_of_the_exporting_os() {
        let record = br#"{
            "cwd":"/srv/team",
            "memory_dir":"\\\\server\\share",
            "memoryDir":"/",
            "MEMORY_DIR":"D:\\data",
            "description":"/work is a slash command",
            "system":"see /home/example"
        }"#;
        assert_eq!(
            h1_lint("agents/YQ.json", record),
            [
                "I5:agents/YQ.json:cwd",
                "I5:agents/YQ.json:memory_dir",
                "I5:agents/YQ.json:memoryDir",
                "I5:agents/YQ.json:MEMORY_DIR",
            ]
        );
        assert!(h1_lint("conversations/x/messages.jsonl", record).is_empty());
        let relative =
            br#"{"cwd":"work/repo","memoryDir":"C:relative","memory_dir":"workspace:alpha"}"#;
        assert!(h1_lint("agents/YQ.json", relative).is_empty());
    }

    #[test]
    fn the_lint_flags_each_rule() {
        let agent = br#"{"model":"anthropic/claude","description":"created in /tmp/x0"}"#;
        assert_eq!(
            h1_lint("agents/YQ.json", agent),
            vec!["I2:agents/YQ.json:model", "I5:agents/YQ.json:description"]
        );
        let clean = br#"{"model":"profile/main","description":"a helper"}"#;
        assert!(h1_lint("agents/YQ.json", clean).is_empty());
        let conversation = br#"{"id":"local-conv-12","model":null,"system":"see /home/x"}"#;
        assert!(
            h1_lint("conversations/x/conversation.json", conversation).is_empty(),
            "counter ids and system prompts are not linted"
        );
        let override_model = br#"{"id":"local-conv-7","model":"lmstudio/a-fast"}"#;
        assert_eq!(
            h1_lint("conversations/x/conversation.json", override_model),
            vec!["I2:conversations/x/conversation.json:model"]
        );
        assert!(h1_lint("conversations/x/messages.jsonl", agent).is_empty());
    }

    #[test]
    fn secrets_and_bindings_are_refused() {
        let scanner = SecretScanner::new(["lmstudio/a-main-key".to_owned(), "short".to_owned()]);
        assert_eq!(
            scanner.check(b"key sk-ant-abcdefghijklmnopqrstu"),
            Some("secret_pattern")
        );
        assert_eq!(
            scanner.check(b"Authorization: Bearer abcdefghij"),
            Some("secret_pattern")
        );
        assert_eq!(
            scanner.check(b"-----BEGIN OPENSSH PRIVATE KEY-----"),
            Some("secret_pattern")
        );
        assert_eq!(
            scanner.check(b"routed to lmstudio/a-main-key"),
            Some("binding_value")
        );
        assert_eq!(scanner.check(b"a short note about Bearer tokens"), None);
    }

    #[test]
    fn provider_keys_count_only_at_a_token_start() {
        let scanner = SecretScanner::default();
        for text in [
            "OPENAI_API_KEY=sk-proj-0123456789abcdefghijABCDEFGHIJ0123456789",
            "{\"key\":\"sk-ant-api03-abcdefghijklmnop\"}",
            "sk-0123456789abcdefghijABCDEFGHIJ012345 at the start",
            "a line\nghp_0123456789abcdefghijABCDEFGHIJ01",
            "id AKIA0123456789ABCDEF",
        ] {
            assert_eq!(
                scanner.check(text.as_bytes()),
                Some("secret_pattern"),
                "{text}"
            );
        }
        for text in [
            "task-0123456789abcdef0123456789abcdef01",
            "ask-the-user-for-permission-before-running-it",
            "desk-0123456789abcdef0123456789abcdef0123",
            "a base64 run QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo-sk-0123456789abcdefghijABCDEFGHIJ0123",
            "xghp_0123456789abcdefghijABCDEFGHIJ01",
            "MAKIA0123456789ABCDEF",
        ] {
            assert_eq!(scanner.check(text.as_bytes()), None, "{text}");
        }
    }
}

#[cfg(test)]
mod streaming_tests {
    use super::{SecretScanner, StreamCheck};

    #[test]
    fn every_byte_split_agrees_with_the_whole_change() {
        let scanner = SecretScanner::new(["my-local-binding".into()]);
        for bytes in [
            b"my-local-binding".as_slice(),
            b"Authorization:       Bearer    a1234567",
            b"\xff-----BEGIN A VERY LONG PRIVATE KEY-----",
            b"task-ant-0123456789abcdef",
            b"sk-ant-0123456789abcdef",
            b"my-local-binding Authorization: Basic abcdefgh",
        ] {
            for cut in 0..=bytes.len() {
                let mut stream = StreamCheck::new(&scanner);
                stream.update(&bytes[..cut]);
                stream.update(&bytes[cut..]);
                assert_eq!(stream.finish(), scanner.check(bytes));
            }
        }
    }
}
