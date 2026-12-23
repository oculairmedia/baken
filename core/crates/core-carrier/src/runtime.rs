//! Task and timer primitives for carrier implementations.

#[cfg(all(target_family = "wasm", target_os = "unknown"))]
pub use n0_future::{
    task::spawn,
    time::{Instant, sleep, sleep_until, timeout},
};
#[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
pub use tokio::{
    spawn,
    time::{Instant, sleep, sleep_until, timeout},
};
