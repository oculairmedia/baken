use super::*;

#[test]
fn kept_files_are_flushed_before_success() {
    let stage = tempfile::tempdir().expect("stage");
    let live = tempfile::tempdir().expect("live");
    let projection = fixture(stage.path());
    // If a matching live file disappears after comparison, its sync must fail.
    let result = super::super::super::install_preserving(
        stage.path(),
        live.path(),
        &projection,
        |relative, _| Ok(relative == REPO),
    );
    assert!(result.is_err());
}

#[cfg(windows)]
#[test]
fn preserving_install_copies_readonly_sources() {
    let stage = tempfile::tempdir().expect("stage");
    let live = tempfile::tempdir().expect("live");
    let projection = fixture(stage.path());
    let paths = [
        layout::agent_record_path("agent-one"),
        format!("{REPO}/{OBJECT}"),
    ];
    let writable = fs::metadata(stage.path().join(&paths[0]))
        .expect("record")
        .permissions();
    for path in &paths {
        let file = stage.path().join(path);
        let mut permissions = fs::metadata(&file).expect("metadata").permissions();
        permissions.set_readonly(true);
        fs::set_permissions(file, permissions).expect("readonly");
    }
    super::super::super::install_preserving(stage.path(), live.path(), &projection, |_, _| {
        Ok(true)
    })
    .expect("install");
    for path in paths {
        let source = stage.path().join(&path);
        let target = live.path().join(&path);
        fs::set_permissions(source, writable.clone()).expect("change source");
        assert!(
            fs::metadata(target)
                .expect("independent copy")
                .permissions()
                .readonly()
        );
    }
}

#[cfg(windows)]
#[test]
fn readonly_repository_installs_twice() {
    let tmp = tempfile::tempdir().expect("root");
    let live = tmp.path().join("live");
    fixture(&live);
    let repo = live.join(REPO);
    let objects = repo.join(".git/objects/ef");
    for n in 0_u8..16 {
        let file = objects.join(format!("{n:038x}"));
        fs::write(&file, [n]).expect("object");
        let mut permissions = file.metadata().expect("metadata").permissions();
        permissions.set_readonly(true);
        fs::set_permissions(file, permissions).expect("readonly");
    }
    for n in 0..2 {
        let stage = tmp.path().join(format!("stage-{n}"));
        let projection = fixture(&stage);
        for item in fs::read_dir(&objects).expect("objects") {
            let item = item.expect("entry");
            fs::copy(
                item.path(),
                stage
                    .join(REPO)
                    .join(".git/objects/ef")
                    .join(item.file_name()),
            )
            .expect("stage");
        }
        let old = tmp.path().join("retired");
        let original = fs::File::open(objects.join(format!("{:038x}", 0))).expect("open");
        let install = || {
            super::super::super::install_preserving(&stage, &live, &projection, |_, to| {
                if !super::super::super::needs_republication(to)? {
                    return Ok(false);
                }
                fs::rename(to, &old)?;
                Ok(true)
            })
        };
        // Windows refuses to rename a directory while a file below it is open. The install
        // must fail without touching the live repository, and succeed once the file is closed.
        assert!(install().is_err());
        assert!(!old.exists());
        assert_eq!(fs::read_dir(&objects).expect("live objects").count(), 17);
        assert!(
            original
                .metadata()
                .expect("original")
                .permissions()
                .readonly()
        );
        drop(original);
        install().expect("install");
        let retired = old.join(".git/objects/ef").join(format!("{:038x}", 0));
        assert!(
            retired
                .metadata()
                .expect("retired")
                .permissions()
                .readonly()
        );
        assert!(
            objects
                .join(format!("{:038x}", 0))
                .metadata()
                .expect("live")
                .permissions()
                .readonly()
        );
        fs::remove_dir_all(old).expect("retired");
    }
}
