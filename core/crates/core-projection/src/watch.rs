//! Watching the backend directory: the only module that names notify.
//!
//! letta-code writes in bursts (a transcript append, a conversation record, a memory commit). The
//! watcher debounces them and reports the touched paths that matter to the exporter (replicated
//! files, unclassified paths, and memfs objects and refs); one report becomes one export batch
//! (E2). Node-local paths (caches, hooks, `.git/config`, the working tree, run records, cursors)
//! never trigger an export, and neither does the event some platforms report for the directory a
//! write landed in, unless that directory is itself unclassified (projection-v1 section 6).

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use notify_debouncer_mini::notify::{RecommendedWatcher, RecursiveMode};
use notify_debouncer_mini::{DebounceEventResult, DebouncedEventBatch, Debouncer, new_debouncer};

use crate::ProjectionError;
use crate::layout::{DirClass, PathClass, classify, classify_dir, to_relative};

/// What the watcher reports.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Change {
    /// These backend-relative paths changed (replicated files, or a memfs repository's git dir).
    Paths(Vec<String>),
    /// Events were lost; rescan everything.
    Rescan,
}

/// A running watcher; dropping it stops watching.
pub struct BackendWatcher {
    _debouncer: Debouncer<RecommendedWatcher>,
    root: PathBuf,
    failed: Arc<AtomicBool>,
}

impl std::fmt::Debug for BackendWatcher {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_struct("BackendWatcher")
            .field("root", &self.root)
            .finish_non_exhaustive()
    }
}

impl BackendWatcher {
    /// Whether the watcher has reported a platform error. Do not assume it recovered.
    #[must_use]
    pub fn is_healthy(&self) -> bool {
        !self.failed.load(Ordering::Acquire)
    }

    /// Watches `root` recursively and calls `on_change` once per debounced burst that touched a
    /// path the exporter cares about.
    ///
    /// # Errors
    ///
    /// [`ProjectionError::Watch`] when the platform watcher cannot start.
    pub fn start(
        root: &Path,
        debounce: Duration,
        on_change: impl Fn(Change) + Send + 'static,
    ) -> Result<Self, ProjectionError> {
        let native =
            crate::native::directory(root).map_err(|e| ProjectionError::Watch(e.to_string()))?;
        let base = root.to_path_buf();
        let canonical = std::fs::canonicalize(root).unwrap_or_else(|_| base.clone());
        let failed = Arc::new(AtomicBool::new(false));
        let callback_failed = Arc::clone(&failed);
        #[cfg(feature = "testing")]
        let (controlled, on_change, register_error) = testing_callbacks(root, &failed, on_change);
        let handler = move |result: DebounceEventResult| {
            #[cfg(feature = "testing")]
            if controlled {
                return;
            }
            match result {
                Ok(DebouncedEventBatch::Events(events)) => {
                    if callback_failed.load(Ordering::Acquire) {
                        return;
                    }
                    let paths = changed_paths(
                        &base,
                        &canonical,
                        events.iter().map(|event| event.path.as_path()),
                    );
                    if !paths.is_empty() {
                        on_change(Change::Paths(paths));
                    }
                }
                Err(_) => {
                    report_failure(&callback_failed, &on_change);
                }
                // Recoverable event loss: rescan everything.
                _ if !callback_failed.load(Ordering::Acquire) => on_change(Change::Rescan),
                _ => {}
            }
        };
        let mut debouncer =
            new_debouncer(debounce, handler).map_err(|e| ProjectionError::Watch(e.to_string()))?;
        debouncer
            .watcher()
            .watch(&native, RecursiveMode::Recursive)
            .map_err(|e| ProjectionError::Watch(e.to_string()))?;
        #[cfg(feature = "testing")]
        register_error(root);
        Ok(Self {
            _debouncer: debouncer,
            root: root.to_path_buf(),
            failed,
        })
    }
}

#[cfg(feature = "testing")]
fn testing_callbacks(
    root: &Path,
    failed: &Arc<AtomicBool>,
    on_change: impl Fn(Change) + Send + 'static,
) -> (bool, impl Fn(Change) + Send + 'static, impl FnOnce(&Path)) {
    let error_failed = Arc::clone(failed);
    let error_callback = Arc::new(std::sync::Mutex::new(on_change));
    let event_callback = Arc::clone(&error_callback);
    let (controlled, on_change) = crate::testing::controlled_watcher(root, move |event| {
        (event_callback
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner))(event);
    });
    let register_error = move |root: &Path| {
        crate::testing::register_watch_error(root.to_path_buf(), move || {
            report_failure(&error_failed, &|event| {
                (error_callback
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner))(event);
            });
        });
    };
    (controlled, on_change, register_error)
}

fn changed_paths<'a>(
    base: &Path,
    canonical: &Path,
    events: impl Iterator<Item = &'a Path>,
) -> Vec<String> {
    let mut paths: Vec<String> = events
        .filter_map(|path| {
            let relative = to_relative(base, path).or_else(|| to_relative(canonical, path))?;
            triggers_scan(&relative, path.is_dir()).then_some(relative)
        })
        .collect();
    paths.sort();
    paths.dedup();
    paths
}

fn report_failure(failed: &AtomicBool, on_change: &impl Fn(Change)) {
    if !failed.swap(true, Ordering::AcqRel) {
        on_change(Change::Rescan);
    }
}

/// Whether a change at the backend-relative `path` schedules a scan (projection-v1 section 6). A
/// directory counts by its own class: only an unclassified one does, never `runs/`, a cursor
/// directory, a memfs repository or a directory the scan descends into. A file counts when it is
/// replicated, a memfs object or ref, or unclassified; a path that is gone counts as a file unless
/// a directory rule names it.
#[must_use]
pub fn triggers_scan(path: &str, is_dir: bool) -> bool {
    // Directory events can be the only evidence of a bulk rename or removal.
    if path == "conversations"
        || path.strip_prefix("conversations/").is_some_and(|name| {
            !name.contains('/') && crate::layout::conversation_key(name).is_some()
        })
    {
        return true;
    }
    if is_dir {
        return classify_dir(path) == DirClass::Unclassified;
    }
    match classify(path) {
        PathClass::Replicated | PathClass::MemfsGit { .. } => true,
        PathClass::Unclassified => classify_dir(path) == DirClass::Unclassified,
        PathClass::NodeLocal(_) => false,
    }
}

#[cfg(test)]
mod tests {
    use std::sync::mpsc;
    use std::time::Instant;

    use super::*;

    #[test]
    fn repeated_platform_errors_request_one_full_reconciliation() {
        let failed = AtomicBool::new(false);
        let (tx, rx) = mpsc::channel();
        let callback = |change| tx.send(change).unwrap();
        for _ in 0..10 {
            report_failure(&failed, &callback);
        }
        assert_eq!(rx.try_iter().collect::<Vec<_>>(), [Change::Rescan]);
        assert!(failed.load(Ordering::Acquire));
    }

    #[test]
    fn directories_count_by_their_own_class() {
        for dir in [
            "runs",
            "runs/run-1",
            "search",
            "mobile-conversation-cursors",
            "providers",
            "mods",
            "memfs/agent-a",
            "conversations/abc",
            "meridian",
            ".trash-agent-x",
        ] {
            assert!(!triggers_scan(dir, true), "{dir}/");
        }
        assert!(triggers_scan("stray-dir", true));
        assert!(triggers_scan("conversations/abc/nested", true));
        for file in [
            "agents/YQ.json",
            "conversations/abc/messages.jsonl",
            "memfs/a/memory/.git/refs/heads/main",
            "notes.txt",
            "meridian/other.json",
        ] {
            assert!(triggers_scan(file, false), "{file}");
        }
        for file in [
            "runs/run-1/run.json",
            "mobile-conversation-cursors/device-1.json",
            "conversations/abc/system-prompt.json",
            ".DS_Store",
            // Gone: a path a directory rule names is not a stray file.
            "runs",
            "mobile-conversation-cursors",
        ] {
            assert!(!triggers_scan(file, false), "{file}");
        }
    }

    /// Writes under `runs/` and `mobile-conversation-cursors/` schedule no scan, whatever paths the
    /// platform reports for them (Windows also reports the directory itself); a stray top-level
    /// file still does.
    #[test]
    fn node_local_writes_schedule_no_scan_and_a_stray_file_does() {
        let temp = tempfile::tempdir().expect("tempdir");
        let root = temp.path();
        for dir in ["runs/run-1", "mobile-conversation-cursors"] {
            std::fs::create_dir_all(root.join(dir)).expect("mkdir");
        }
        let (sender, receiver) = mpsc::channel();
        let _watcher = BackendWatcher::start(root, Duration::from_millis(50), move |change| {
            let _ = sender.send(change);
        })
        .expect("watch");
        std::thread::sleep(Duration::from_millis(200));

        write_node_local_files(root);
        std::thread::sleep(Duration::from_millis(500));
        std::fs::write(root.join("notes.txt"), b"stray\n").expect("write stray");

        let reported = reported_until(&receiver, "notes.txt");
        assert!(
            reported.iter().all(|path| path == "notes.txt"),
            "node-local writes scheduled a scan: {reported:?}"
        );
    }

    /// Run records, then cursor writes: one in place, written twice, and one through a temporary
    /// file renamed into place. Windows reports `runs` and `mobile-conversation-cursors` themselves
    /// for these.
    fn write_node_local_files(root: &Path) {
        std::fs::write(root.join("runs/run-1/run.json"), b"{}").expect("write run");
        std::fs::write(root.join("runs/index.json"), b"{}").expect("write runs index");
        let cursors = root.join("mobile-conversation-cursors");
        let cursor = cursors.join("device-1.json");
        std::fs::write(&cursor, b"{}").expect("write cursor");
        std::thread::sleep(Duration::from_millis(300));
        std::fs::write(&cursor, b"{\"default\":\"ui-msg-2\"}").expect("rewrite cursor");
        let temp = cursors.join("device-2.json.tmp");
        std::fs::write(&temp, b"{}").expect("write temporary cursor");
        std::fs::rename(&temp, cursors.join("device-2.json")).expect("rename cursor");
    }

    /// Every path the watcher reports until it reports `last`, and for a moment after.
    fn reported_until(receiver: &mpsc::Receiver<Change>, last: &str) -> Vec<String> {
        let deadline = Instant::now() + Duration::from_secs(10);
        let mut reported = Vec::new();
        while !reported.iter().any(|path| path == last) {
            let left = deadline.saturating_duration_since(Instant::now());
            match receiver.recv_timeout(left) {
                Ok(Change::Paths(paths)) => reported.extend(paths),
                Ok(Change::Rescan) => {}
                Err(mpsc::RecvTimeoutError::Timeout | mpsc::RecvTimeoutError::Disconnected) => {
                    panic!("{last} was never reported; saw {reported:?}")
                }
            }
        }
        std::thread::sleep(Duration::from_millis(300));
        reported.extend(
            receiver
                .try_iter()
                .filter_map(|change| match change {
                    Change::Paths(paths) => Some(paths),
                    Change::Rescan => None,
                })
                .flatten(),
        );
        reported
    }
}
