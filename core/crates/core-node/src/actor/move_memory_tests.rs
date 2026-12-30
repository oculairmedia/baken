use super::checkpoint_scope_memory;
use core_projection::{GitBackend as _, Gitoxide, NodeGitConfig};
use std::{fs, path::Path};

fn write(root: &Path, path: &str, data: &str) {
    let path = root.join(path);
    fs::create_dir_all(path.parent().unwrap()).unwrap();
    fs::write(path, data).unwrap();
}

fn init(path: &Path) {
    Gitoxide.init(path, &NodeGitConfig::default()).unwrap();
}

fn run(root: &Path, agents: &[&str]) -> Result<(), core_projection::ProjectionError> {
    checkpoint_scope_memory(
        root,
        agents.iter().map(|a| (*a).into()).collect(),
        &[7; 32],
        2,
    )
}

#[test]
fn refuses_memory_without_repository() {
    for file in ["memory/system/identity.md", "system/identity.md"] {
        let temp = tempfile::tempdir().unwrap();
        write(&temp.path().join("memfs/agent-b"), file, "memory");
        let err = run(temp.path(), &["agent-b"]).unwrap_err().to_string();
        assert!(err.contains("memory checkpoint for agent agent-b: Markdown memory has no Git repository; initialize the memory repository and commit the files before retrying"), "{err}");
    }
}

#[test]
fn refuses_ignored_untracked_markdown() {
    let temp = tempfile::tempdir().unwrap();
    let repo = temp.path().join("memfs/agent-b/memory");
    init(&repo);
    write(&repo, ".gitignore", "local/\n");
    write(&repo, "local/identity.md", "memory");
    let err = run(temp.path(), &["agent-b"]).unwrap_err().to_string();
    assert!(
        err.contains(
            "ignored Markdown local/identity.md; unignore it or force-add it before retrying"
        ),
        "{err}"
    );
}

#[test]
fn refuses_hidden_system_markdown() {
    let temp = tempfile::tempdir().unwrap();
    let repo = temp.path().join("memfs/agent-b/memory");
    init(&repo);
    write(&repo, "MEMORY.md", "root");
    write(&repo, "system/sub/identity.md", "system");
    let err = run(temp.path(), &["agent-b"]).unwrap_err().to_string();
    assert!(err.contains("MEMORY.md hides system/ Markdown; remove MEMORY.md or move system/ memory to the root before retrying"), "{err}");
}

#[test]
fn second_refusal_leaves_first_untouched() {
    let temp = tempfile::tempdir().unwrap();
    let first = temp.path().join("memfs/agent-a/memory");
    init(&first);
    write(&first, "identity.md", "before");
    Gitoxide.commit_memory(&first, &[7; 32], 1).unwrap();
    write(&first, "identity.md", "after");
    write(&first, "new.md", "new");
    write(
        &temp.path().join("memfs/agent-b"),
        "memory/new.md",
        "second",
    );
    let snapshot = || {
        (
            Gitoxide.refs(&first).unwrap(),
            [".git/HEAD", ".git/index", "identity.md", "new.md"]
                .map(|path| fs::read(first.join(path)).unwrap()),
        )
    };
    let before = snapshot();
    let result = run(temp.path(), &["agent-a", "agent-b"]);
    assert_eq!(snapshot(), before);
    assert!(result.unwrap_err().to_string().contains("agent-b"));
}

#[test]
fn healthy_flat_move_preserves_commit_and_files() {
    let temp = tempfile::tempdir().unwrap();
    let baseline = temp.path().join("baseline");
    let flat = temp.path().join("memfs/agent-a");
    let files = [
        "backup-policy.md",
        "memory-backup-plan.md",
        "research.log/notes.md",
        "MEMORY.md",
        "system/notes.MD",
    ];
    for repo in [&baseline, &flat] {
        init(repo);
        for file in files {
            write(repo, file, "raw\r\n");
        }
        write(repo, ".gitignore", "scratch.txt\n");
        write(repo, "scratch.txt", "ignored");
    }
    Gitoxide.commit_memory(&baseline, &[7; 32], 2).unwrap();
    run(temp.path(), &["agent-a"]).unwrap();
    assert_eq!(
        Gitoxide.refs(&flat).unwrap(),
        Gitoxide.refs(&baseline).unwrap()
    );
    for file in files {
        fs::remove_file(flat.join(file)).unwrap();
    }
    Gitoxide.checkout_head(&flat).unwrap();
    for file in files {
        assert_eq!(fs::read(flat.join(file)).unwrap(), b"raw\r\n");
    }
}

#[test]
fn empty_nested_folder_does_not_hide_flat_memory() {
    let temp = tempfile::tempdir().unwrap();
    let flat = temp.path().join("memfs/agent-b");
    fs::create_dir_all(flat.join("memory")).unwrap();
    write(&flat, "identity.md", "memory");
    let err = run(temp.path(), &["agent-b"]).unwrap_err().to_string();
    assert!(err.contains("identity.md"), "{err}");
}

#[test]
fn refuses_flat_markdown_beside_nested_repository() {
    let temp = tempfile::tempdir().unwrap();
    let flat = temp.path().join("memfs/agent-b");
    init(&flat.join("memory"));
    write(&flat, "system/topic/identity.md", "memory");
    assert_ambiguous(temp.path());
}

#[test]
fn flat_repository_includes_memory_subdirectory() {
    let temp = tempfile::tempdir().unwrap();
    let flat = temp.path().join("memfs/agent-b");
    let baseline = temp.path().join("baseline");
    // Without its own repository, memory/ is part of the flat snapshot.
    for repo in [&flat, &baseline] {
        init(repo);
        write(repo, "memory/notes.md", "tracked");
        Gitoxide.commit_memory(repo, &[7; 32], 1).unwrap();
        write(repo, "memory/new.md", "untracked");
    }
    Gitoxide.commit_memory(&baseline, &[7; 32], 2).unwrap();
    run(temp.path(), &["agent-b"]).unwrap();
    assert_eq!(
        Gitoxide.refs(&flat).unwrap(),
        Gitoxide.refs(&baseline).unwrap()
    );
    for path in ["memory/notes.md", "memory/new.md"] {
        fs::remove_file(flat.join(path)).unwrap();
    }
    Gitoxide.checkout_head(&flat).unwrap();
    assert_eq!(fs::read(flat.join("memory/notes.md")).unwrap(), b"tracked");
    assert_eq!(fs::read(flat.join("memory/new.md")).unwrap(), b"untracked");
}

#[test]
fn refuses_two_repositories() {
    let temp = tempfile::tempdir().unwrap();
    let flat = temp.path().join("memfs/agent-b");
    init(&flat);
    init(&flat.join("memory"));
    assert_ambiguous(temp.path());
}

fn assert_ambiguous(root: &Path) {
    let err = run(root, &["agent-b"]).unwrap_err().to_string();
    assert!(err.contains("ambiguous memory in ./ and memory/"), "{err}");
}

#[test]
fn directory_name_does_not_prove_markdown_is_a_backup() {
    let temp = tempfile::tempdir().unwrap();
    let path = "memory-backup-plan/identity.md";
    write(&temp.path().join("memfs/agent-b"), path, "memory");
    let err = run(temp.path(), &["agent-b"]).unwrap_err().to_string();
    assert!(err.contains(path), "{err}");
}

#[test]
fn nested_repository_keeps_existing_commit_with_auxiliary_siblings() {
    let temp = tempfile::tempdir().unwrap();
    let flat = temp.path().join("memfs/agent-b");
    let nested = flat.join("memory");
    let baseline = temp.path().join("baseline");
    for repo in [&nested, &baseline] {
        init(repo);
        write(repo, "system/identity.md", "memory");
    }
    for path in [
        "memory-worktrees/topic/readme.md",
        "memory-backup-20260822-195923/system/identity.md",
        "stray.log",
    ] {
        write(&flat, path, "auxiliary");
    }
    Gitoxide.commit_memory(&baseline, &[7; 32], 2).unwrap();
    run(temp.path(), &["agent-b"]).unwrap();
    assert_eq!(
        Gitoxide.refs(&nested).unwrap(),
        Gitoxide.refs(&baseline).unwrap()
    );
}
