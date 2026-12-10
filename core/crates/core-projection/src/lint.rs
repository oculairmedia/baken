//! The exporter's checks before a payload is appended: the H1 lint (E5) and the secret
//! deny-scanner (E6).

use std::sync::LazyLock;

use regex::Regex;
use regex::bytes::Regex as BytesRegex;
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
    let Ok(Value::Object(record)) = serde_json::from_slice::<Value>(content) else {
        return Vec::new();
    };
    let mut findings = Vec::new();
    if let Some(Value::String(model)) = record.get("model")
        && !model.is_empty()
        && !model.starts_with("profile/")
    {
        findings.push(format!("I2:{path}:model"));
    }
    for field in [
        "cwd",
        "description",
        "memory_dir",
        "memoryDir",
        "MEMORY_DIR",
    ] {
        if let Some(Value::String(text)) = record.get(field)
            && ABSOLUTE_PATH.is_match(text)
        {
            findings.push(format!("I5:{path}:{field}"));
        }
    }
    findings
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

#[cfg(test)]
mod tests {
    use super::*;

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
