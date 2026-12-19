//! The two-machine check for the Iroh carrier: node A serves a minimal app-server node on one
//! machine and prints its address; node B, on another machine, dials it by that address and then
//! by NodeId alone (through iroh's address lookup), authenticating and calling `health.check`.
//!
//! ```text
//! # machine A
//! cargo run -p core-carrier-iroh --example two_machine -- serve [--bind 0.0.0.0:47200] [--token T] [--relays none|<url>,...]
//! # machine B, with the BAKEN_PEER line A printed
//! cargo run -p core-carrier-iroh --example two_machine -- dial '<peer text>' [--token T] [--relays ...]
//! ```
//!
//! `scripts/iroh_two_machine.sh` and `scripts/iroh_two_machine.ps1` wrap both sides.

#[path = "../tests/support/two_machine.rs"]
mod two_machine;

use std::net::SocketAddr;
use std::process::ExitCode;

use core_carrier::NodeAddr;
use core_carrier_iroh::{IrohConfig, IrohNode};

const DEFAULT_TOKEN: &str = "baken-two-machine-token";
const DEFAULT_BIND: &str = "0.0.0.0:0";

struct Options {
    bind: SocketAddr,
    token: String,
    relays: Vec<String>,
}

fn options(args: &[String]) -> Result<Options, String> {
    let mut parsed = Options {
        bind: DEFAULT_BIND.parse().expect("a valid default"),
        token: DEFAULT_TOKEN.to_owned(),
        relays: Vec::new(),
    };
    let mut rest = args.iter();
    while let Some(flag) = rest.next() {
        let value = rest.next().ok_or(format!("{flag} needs a value"))?;
        match flag.as_str() {
            "--bind" => parsed.bind = value.parse().map_err(|_| format!("bad --bind {value}"))?,
            "--token" => parsed.token.clone_from(value),
            "--relays" => parsed.relays = value.split(',').map(str::to_owned).collect(),
            other => return Err(format!("unknown option {other}")),
        }
    }
    Ok(parsed)
}

async fn bind(options: &Options, protocols: core_carrier::Protocols) -> Result<IrohNode, String> {
    let config = IrohConfig {
        secret_key: IrohConfig::random_secret_key(),
        bind: options.bind,
        relays: options.relays.clone(),
        idle_timeout: None,
    };
    IrohNode::bind(config, protocols)
        .await
        .map_err(|error| error.to_string())
}

async fn serve(options: Options) -> Result<(), String> {
    let node = bind(
        &options,
        two_machine::health_node(Some(options.token.clone())),
    )
    .await?;
    let addr = node.addr();
    println!("NODE_ID {}", addr.id);
    println!("BAKEN_PEER {}", two_machine::format_peer(&addr));
    println!("serving; stop with Ctrl-C");
    std::future::pending::<()>().await;
    Ok(())
}

async fn dial(peer: &str, options: Options) -> Result<(), String> {
    let target = two_machine::parse_peer(peer)?;
    let by_address = dial_from_a_fresh_endpoint(&options, &target).await;
    report("by address", &by_address);
    let by_id = dial_from_a_fresh_endpoint(&options, &NodeAddr::new(target.id)).await;
    report("by NodeId only (address lookup)", &by_id);
    by_address.and(by_id)
}

/// Binds a new dialler for one check, so the NodeId-only check cannot reuse the address an
/// earlier check's endpoint learned and has to go through the address lookup.
async fn dial_from_a_fresh_endpoint(options: &Options, target: &NodeAddr) -> Result<(), String> {
    let node = bind(options, core_carrier::Protocols::none()).await?;
    println!("dialler {}", two_machine::format_peer(&node.addr()));
    let outcome = two_machine::auth_and_health(&node.carrier(), target, &options.token).await;
    node.shutdown().await;
    outcome
}

fn report(what: &str, outcome: &Result<(), String>) {
    match outcome {
        Ok(()) => println!("PASS {what}: auth + health.check"),
        Err(error) => println!("FAIL {what}: {error}"),
    }
}

#[tokio::main(flavor = "multi_thread", worker_threads = 2)]
async fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let outcome = match args.split_first() {
        Some((mode, rest)) if mode == "serve" => match options(rest) {
            Ok(options) => serve(options).await,
            Err(error) => Err(error),
        },
        Some((mode, rest)) if mode == "dial" && !rest.is_empty() => match options(&rest[1..]) {
            Ok(options) => dial(&rest[0], options).await,
            Err(error) => Err(error),
        },
        _ => Err("usage: two_machine serve [options] | two_machine dial <peer> [options]".into()),
    };
    match outcome {
        Ok(()) => ExitCode::SUCCESS,
        Err(error) => {
            eprintln!("{error}");
            ExitCode::FAILURE
        }
    }
}
