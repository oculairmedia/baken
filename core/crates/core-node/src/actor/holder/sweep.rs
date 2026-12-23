use core_projection::sweep::MetadataSweep;
use std::collections::BTreeSet;
use std::path::Path;
use std::sync::{Arc, Mutex};

pub(in crate::actor) struct SweepJob {
    due: u64,
    interval: u64,
    state: Arc<Mutex<State>>,
}

struct State {
    sweep: MetadataSweep,
    failed: bool,
}

pub(super) struct Running(Arc<Mutex<State>>);

impl SweepJob {
    pub(super) fn new(root: &Path, scope: &BTreeSet<String>, now: u64) -> Self {
        let interval = MetadataSweep::interval_ms(root);
        let mut state = State {
            sweep: MetadataSweep::new(root),
            failed: false,
        };
        // Observe before the holder's initial full reconciliation. On error, the first
        // successful sweep reports every discovered file, rather than assuming it is clean.
        state.observe(scope);
        Self {
            due: now + interval,
            interval,
            state: Arc::new(Mutex::new(state)),
        }
    }

    pub(super) fn poll(&mut self, now: u64, spawn: impl FnOnce(Running)) {
        if now >= self.due && Arc::strong_count(&self.state) == 1 {
            self.due = now + self.interval;
            spawn(Running(Arc::clone(&self.state)));
        }
    }
}

impl Running {
    pub(super) fn observe(&self, scope: &BTreeSet<String>) -> Vec<String> {
        crate::node::lock(&self.0).observe(scope)
    }
}

impl State {
    fn observe(&mut self, scope: &BTreeSet<String>) -> Vec<String> {
        match self.sweep.observe(scope) {
            Ok(paths) => {
                self.failed = false;
                paths
            }
            Err(error) => {
                if !self.failed {
                    eprintln!("backend metadata sweep failed: {error}");
                    self.failed = true;
                }
                Vec::new()
            }
        }
    }
}
