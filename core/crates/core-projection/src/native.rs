//! Path spelling only for libraries that call Windows APIs without Rust's long-path conversion.
use std::path::{Path, PathBuf};

/// Convert an existing directory at the last native boundary. Windows canonicalization
/// supplies an absolute, normalized verbatim drive or UNC path, even for short roots
/// whose children may exceed `MAX_PATH`. Never use this spelling as a projection key.
///
/// # Errors
/// On Windows, returns an error when the directory cannot be resolved.
pub fn directory(path: &Path) -> std::io::Result<PathBuf> {
    #[cfg(windows)]
    {
        std::fs::canonicalize(path)
    }
    #[cfg(not(windows))]
    {
        Ok(path.to_owned())
    }
}

/// Remove the native prefix for diagnostics and config, not for filesystem access.
#[must_use]
pub fn display(path: &Path) -> String {
    let value = path.to_string_lossy();
    #[cfg(windows)]
    {
        if let Some(unc) = value.strip_prefix(r"\\?\UNC\") {
            return format!(r"\\{unc}");
        }
        if let Some(disk) = value.strip_prefix(r"\\?\") {
            return disk.to_owned();
        }
    }
    value.into_owned()
}

pub(crate) fn diagnostic(error: impl std::fmt::Display) -> String {
    let text = error.to_string();
    #[cfg(windows)]
    let text = text.replace(r"\\?\UNC\", r"\\").replace(r"\\?\", "");
    text
}

#[cfg(all(test, windows))]
mod tests {
    use super::*;

    #[test]
    fn native_prefix_is_not_for_display() {
        assert_eq!(display(Path::new(r"\\?\C:\dir")), r"C:\dir");
        assert_eq!(
            display(Path::new(r"\\?\UNC\server\share\dir")),
            r"\\server\share\dir"
        );
    }
}
