//! Path rules and the store_format 1 replicated allowlist (C1 §3.5, H1).

/// The store format this build exports and materializes.
pub const STORE_FORMAT: u64 = 1;
/// Maximum path length in bytes.
pub const MAX_PATH: usize = 512;

/// Whether `path` is well formed: relative, `/`-separated, non-empty segments, no `.` or `..`
/// segment, no backslash or NUL, at most [`MAX_PATH`] bytes.
#[must_use]
pub fn is_well_formed(path: &str) -> bool {
    !path.is_empty()
        && path.len() <= MAX_PATH
        && !path.contains(['\\', '\0'])
        && path
            .split('/')
            .all(|segment| !segment.is_empty() && segment != "." && segment != "..")
}

/// Whether `path` is on the store_format 1 allowlist: an agent record, a conversation record, a
/// transcript, an attachment, or an agent's reflection settings or metadata (projection-v1 A1-1).
/// Memfs travels as git objects and refs, never as paths, and an operating-system metadata file
/// is never an attachment.
#[must_use]
pub fn is_replicated(path: &str) -> bool {
    if !is_well_formed(path) {
        return false;
    }
    let segments: Vec<&str> = path.split('/').collect();
    match segments.as_slice() {
        ["agents" | "reflection-settings", file] | ["meridian", "agent-metadata", file] => {
            is_json_name(file)
        }
        ["conversations", _, "conversation.json" | "messages.jsonl"] => true,
        ["conversations", _, "blobs", file] => !is_os_metadata(file),
        _ => false,
    }
}

/// Whether a file name is metadata an operating system's file browser leaves in any directory
/// (`.DS_Store`, `Thumbs.db`, `desktop.ini`, compared without case): never agent state.
#[must_use]
pub fn is_os_metadata(name: &str) -> bool {
    [".DS_Store", "Thumbs.db", "desktop.ini"]
        .iter()
        .any(|metadata| name.eq_ignore_ascii_case(metadata))
}

/// Whether a file name is `<stem>.json` with a non-empty stem. Names are compared exactly.
fn is_json_name(file: &str) -> bool {
    file.strip_suffix(".json")
        .is_some_and(|stem| !stem.is_empty())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn allowlist() {
        assert!(is_replicated("agents/YWdlbnQ.json"));
        assert!(is_replicated("conversations/abc/messages.jsonl"));
        assert!(is_replicated("conversations/abc/conversation.json"));
        assert!(is_replicated("conversations/abc/blobs/img.png"));
        assert!(!is_replicated("conversations/abc/blobs/Thumbs.db"));
        assert!(!is_replicated("conversations/abc/blobs/.DS_Store"));
        assert!(!is_replicated("conversations/abc/blobs/Desktop.ini"));
        assert!(is_replicated("reflection-settings/YWdlbnQ.json"));
        assert!(is_replicated("meridian/agent-metadata/YWdlbnQ.json"));
        assert!(!is_replicated("reflection-settings/.json"));
        assert!(!is_replicated("meridian/agent-metadata/YWdlbnQ.json.tmp"));
        assert!(!is_replicated("meridian/other/YWdlbnQ.json"));
        assert!(!is_replicated("agents/.json"));
        assert!(!is_replicated("agents/YWdlbnQ.JSON"));
        assert!(!is_replicated("settings.json"));
        assert!(!is_replicated("variables-x.json"));
        assert!(!is_replicated("secrets/local-agent-secrets.json"));
        assert!(!is_replicated("secrets/mcp-oauth/0123abcd/key"));
        assert!(!is_replicated("secrets/mcp-oauth/0123abcd/key.backend"));
        assert!(!is_replicated("secrets/mcp-oauth/0123abcd/key.lock"));
        assert!(!is_replicated("secrets/agents/x.json"));
        assert!(!is_replicated("memfs/agent/.git/config"));
        assert!(!is_replicated("conversations/abc/system-prompt.json"));
        assert!(!is_well_formed("/agents/a.json"));
        assert!(!is_well_formed("agents/../x"));
        assert!(!is_well_formed("agents//x"));
        assert!(!is_well_formed(&"a".repeat(513)));
    }
}
