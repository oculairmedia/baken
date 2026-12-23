//! Compare hash throughput under the shipped fat-LTO profile.
//!
//! Run with `cargo-slot run --locked -p core-projection --example hash_throughput --profile ffi-release`.

use std::{hint::black_box, time::Instant};

use sha2::{Digest, Sha256};

fn measure(input: &[u8], mut hash: impl FnMut(&[u8])) {
    const ITERATIONS: u32 = 128;
    hash(input);
    for _ in 0..3 {
        let start = Instant::now();
        for _ in 0..ITERATIONS {
            hash(black_box(input));
        }
        let megabytes =
            f64::from(u32::try_from(input.len()).unwrap()) * f64::from(ITERATIONS) / 1_000_000.0;
        println!("{:.1} MB/s", megabytes / start.elapsed().as_secs_f64());
    }
}

fn main() {
    let input = vec![0xa5; 1024 * 1024];
    println!("SHA-256:");
    measure(&input, |bytes| {
        black_box(Sha256::digest(bytes));
    });
    println!("BLAKE3:");
    measure(&input, |bytes| {
        black_box(blake3::hash(bytes));
    });
}
