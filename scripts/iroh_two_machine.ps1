<#
Two-machine check for the Rust Iroh carrier (core-carrier-iroh).

  machine A:  scripts/iroh_two_machine.ps1 serve [--bind 0.0.0.0:47200] [--token T] [--relays none|<url>,...]
              prints "BAKEN_PEER <peer text>" and serves until Ctrl-C
  machine B:  scripts/iroh_two_machine.ps1 dial '<peer text>' [--token T] [--relays ...]
              dials by address, then by NodeId alone (address lookup); exits non-zero on failure
  machine B:  scripts/iroh_two_machine.ps1 test '<peer text>'
              the same check as the env-gated cargo test (tests/two_machine.rs)
#>
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [ValidateSet('serve', 'dial', 'test')]
    [string]$Mode,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$Rest = @()
)
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..\core')

if ($Mode -eq 'test') {
    if ($Rest.Count -lt 1) { throw 'peer text required' }
    $env:BAKEN_TWO_MACHINE_PEER = $Rest[0]
    cargo test -p core-carrier-iroh --test two_machine -- --nocapture
} else {
    cargo run --quiet -p core-carrier-iroh --example two_machine -- $Mode @Rest
}
exit $LASTEXITCODE
