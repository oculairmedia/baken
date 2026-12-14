//! RH-7b: deterministic, hook-free snapshots include uncommitted edits and respect ignores.

use std::fs;
use std::path::Path;

use core_projection::{GitBackend, Gitoxide, NodeGitConfig};

fn snapshot(dir: &Path) -> Vec<u8> {
    Gitoxide.init(dir, &NodeGitConfig::default()).expect("init");
    let hook = dir.join(".git/hooks/pre-commit");
    fs::create_dir_all(hook.parent().expect("hooks")).expect("hooks directory");
    fs::write(&hook, "#!/bin/sh\nexit 1\n").expect("hook");
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt as _;
        fs::set_permissions(&hook, fs::Permissions::from_mode(0o755)).expect("chmod");
    }
    let save = || {
        Gitoxide
            .commit_memory(dir, &[7; 32], 123_456)
            .expect("commit")
    };
    fs::write(dir.join("tracked.md"), "old").expect("tracked");
    fs::write(dir.join("delete.md"), "delete").expect("deleted later");
    save().expect("first commit");
    fs::write(dir.join(".gitignore"), "ignored.md\ntracked.md\n").expect("ignore");
    fs::write(dir.join("tracked.md"), "changed").expect("edit");
    fs::write(dir.join("ignored.md"), "local").expect("ignored");
    fs::write(dir.join("new.md"), "added").expect("new");
    fs::remove_file(dir.join("delete.md")).expect("remove");
    let id = save().expect("dirty");
    let refs = Gitoxide.refs(dir).expect("refs");
    assert_eq!(save(), None);
    assert_eq!(Gitoxide.refs(dir).expect("clean refs"), refs);
    for name in ["new.md", "tracked.md", "ignored.md"] {
        fs::remove_file(dir.join(name)).expect("remove working copy");
    }
    Gitoxide
        .checkout_head(dir)
        .expect("restore from committed objects");
    assert_eq!(
        fs::read_to_string(dir.join("new.md")).expect("new"),
        "added"
    );
    assert_eq!(
        fs::read_to_string(dir.join("tracked.md")).expect("edit"),
        "changed"
    );
    assert!(!dir.join("delete.md").exists());
    assert!(!dir.join("ignored.md").exists());
    id
}

#[test]
fn memory_commit() {
    let a = tempfile::tempdir().expect("first");
    let b = tempfile::tempdir().expect("second");
    assert_eq!(snapshot(a.path()), snapshot(b.path()));
}
