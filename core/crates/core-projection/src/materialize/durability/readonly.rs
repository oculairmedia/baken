//! One adjacent journal per destination. Restore a missing object before
//! inspecting a live repository so an interrupted refresh is not a late edit.
use super::{linked, sync};
use std::fs::{self, File};
use std::io::{self, Write};
use std::path::{Path, PathBuf};

pub(in crate::materialize) struct Swap {
    root: PathBuf,
    slot: PathBuf,
}

impl Swap {
    pub(in crate::materialize) fn new(root: &Path) -> io::Result<Self> {
        let parent = root.parent().ok_or(io::ErrorKind::InvalidInput)?;
        let name = root.file_name().ok_or(io::ErrorKind::InvalidInput)?;
        let digest = core_log::hashes::sha256(name.as_encoded_bytes());
        let slot = parent.join(format!(".baken-refresh-{}", hex::encode(digest)));
        Ok(Self {
            root: root.to_owned(),
            slot,
        })
    }

    pub(super) fn original(&self) -> PathBuf {
        self.slot.join("original")
    }

    pub(super) fn prepare(&self, path: &Path) -> io::Result<()> {
        let relative = path.strip_prefix(&self.root).map_err(io::Error::other)?;
        let text = relative.to_str().ok_or(io::ErrorKind::InvalidInput)?;
        fs::create_dir(&self.slot)?;
        let mut marker = File::create_new(self.slot.join("path"))?;
        marker.write_all(text.as_bytes())?;
        marker.sync_all()?;
        sync(&self.slot)?;
        sync(self.slot.parent().ok_or(io::ErrorKind::InvalidInput)?)
    }

    pub(super) fn replace(&self, path: &Path) -> io::Result<()> {
        self.prepare(path)?;
        let old = self.original();
        let new = self.slot.join("new");
        let mut source = File::open(path)?;
        let mut copy = File::create_new(&new)?;
        let metadata = source.metadata()?;
        if io::copy(&mut source, &mut copy)? != metadata.len() {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        copy.set_permissions(metadata.permissions())?;
        copy.sync_all()?;
        drop(copy);
        drop(source);
        fs::rename(path, &old)?;
        sync(&self.slot)?;
        // The destination is free and the source is on the same volume.
        if path.try_exists()? {
            return Err(io::ErrorKind::AlreadyExists.into());
        }
        fs::rename(&new, path)?;
        sync(path.parent().ok_or(io::ErrorKind::InvalidInput)?)?;
        self.recover()
    }

    pub(in crate::materialize) fn recover(&self) -> io::Result<()> {
        if !self.slot.try_exists()? {
            return Ok(());
        }
        if linked(&self.slot.symlink_metadata()?) {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let marker = self.slot.join("path");
        let old = self.original();
        if old.try_exists()? {
            if linked(&old.symlink_metadata()?) || linked(&marker.symlink_metadata()?) {
                return Err(io::ErrorKind::InvalidInput.into());
            }
            let relative = fs::read_to_string(&marker)?;
            let path = self.destination(&relative)?;
            self.resolve(&old, &path)?;
        }
        let new = self.slot.join("new");
        if new.try_exists()? {
            remove_retired(&new, &marker)?;
        }
        if marker.try_exists()? {
            fs::remove_file(marker)?;
        }
        if let Err(error) = fs::remove_dir(&self.slot) {
            // A delete-pending retired object may have another reader. Do not
            // allocate a second slot; retry cleanup before the next refresh.
            if error.kind() != io::ErrorKind::DirectoryNotEmpty {
                return Err(error);
            }
        }
        sync(self.slot.parent().ok_or(io::ErrorKind::InvalidInput)?)
    }

    fn destination(&self, relative: &str) -> io::Result<PathBuf> {
        let mut path = self.root.clone();
        for part in Path::new(relative).components() {
            let std::path::Component::Normal(name) = part else {
                return Err(io::ErrorKind::InvalidInput.into());
            };
            path.push(name);
            if path.try_exists()? && linked(&path.symlink_metadata()?) {
                return Err(io::ErrorKind::InvalidInput.into());
            }
        }
        Ok(path)
    }

    fn resolve(&self, old: &Path, path: &Path) -> io::Result<()> {
        let parent = path.parent().ok_or(io::ErrorKind::InvalidInput)?;
        if !path.try_exists()? {
            fs::rename(old, path)?;
            return sync(parent);
        }
        if fs::read(old)? != fs::read(path)? {
            return Err(io::Error::other("kept object changed during refresh"));
        }
        sync(parent)?;
        remove_retired(old, &self.slot.join("path"))
    }
}

// Delete only the retired copy. On filesystems rejecting deletion of a read-only
// file, request delete-on-close while it is writable, then restore its attributes
// through the same handle before close. Never change permissions on the live path.
fn remove_retired(old: &Path, marker: &Path) -> io::Result<()> {
    use std::os::windows::fs::OpenOptionsExt as _;
    const DELETE_ON_CLOSE: u32 = 0x0400_0000;
    match fs::remove_file(old) {
        Ok(()) => return Ok(()),
        Err(e) if e.kind() != io::ErrorKind::PermissionDenied => return Err(e),
        Err(_) => {}
    }
    let permissions = old.metadata()?.permissions();
    fs::set_permissions(old, marker.metadata()?.permissions())?;
    let handle = File::options()
        .write(true)
        .custom_flags(DELETE_ON_CLOSE)
        .open(old)?;
    handle.set_permissions(permissions)
}
