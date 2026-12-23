pub mod negotiation;

#[cfg(all(target_family = "wasm", target_os = "unknown"))]
mod browser;

#[cfg(any(test, all(target_family = "wasm", target_os = "unknown")))]
mod budget;
