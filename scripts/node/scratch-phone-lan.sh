#!/usr/bin/env bash
# Sourced by the scratch launcher and its isolated regression test.
lan_error() { printf 'Scratch LAN: %s\n' "$1" >&2; return 2; }

private_ipv4() {
  local a b c d
  [[ $1 =~ ^(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})$ ]] || return 1
  IFS=. read -r a b c d <<< "$1"
  (( a < 256 && b < 256 && c < 256 && d < 256 &&
    (a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168)) ))
}

configure_scratch_lan() {
  local outer=$1 dev=$2 bind=$3 phone=$4 here init links addr routes rules tables
  if ! { [[ $dev =~ ^[a-zA-Z][a-zA-Z0-9_-]{0,14}$ && $dev != lo ]] &&
    private_ipv4 "$bind" && private_ipv4 "$phone" && [[ $bind != "$phone" ]]; }; then
    lan_error 'Expected a dedicated interface and two distinct RFC1918 IPv4 addresses.'; return 2;
  fi
  if ! { here=$(readlink /proc/self/ns/net) && init=$(readlink /proc/1/ns/net) &&
    [[ $outer =~ ^net:\[[0-9]+\]$ && $here != "$outer" && $here != "$init" ]]; }; then
    lan_error 'Refusing to configure the caller or PID 1 network namespace.'; return 2;
  fi
  links=$(ip -j link show) && addr=$(ip -j addr show dev "$dev") &&
    routes=$(ip -j -4 route show table all) && rules=$(ip -j -4 rule show) && tables=$(nft list tables) || return
  if [[ -n $tables ]] || ! python3 -I - "$dev" "$links" "$addr" "$routes" "$rules" <<'PY'
import json, sys
name, links, addr, routes, rules = sys.argv[1:]
links, addr, routes, rules = map(json.loads, (links, addr, routes, rules))
assert sorted(link['ifname'] for link in links) == sorted(['lo', name])
assert len(addr) == 1 and not addr[0]['addr_info'] and 'UP' not in addr[0]['flags']
assert all(r.get('dev') == 'lo' and r.get('table') == 'local' and
           r.get('type') in ('local', 'broadcast') and r['dst'].startswith('127.') for r in routes)
assert [(r['priority'], r.get('src'), r.get('table')) for r in rules] == [
    (0, 'all', 'local'), (32766, 'all', 'main'), (32767, 'all', 'default')]
assert all(set(r) <= {'priority', 'src', 'table', 'protocol'} for r in rules)
PY
  then
    lan_error 'Expected a fresh namespace with only loopback and one down, unconfigured interface.'; return 2;
  fi
  # Install policy atomically while the physical link is still down.
  nft -f - <<RULES || return
create table inet scratch_lan
add chain inet scratch_lan input { type filter hook input priority 0; policy drop; }
add chain inet scratch_lan output { type filter hook output priority 0; policy drop; }
add chain inet scratch_lan forward { type filter hook forward priority 0; policy drop; }
add rule inet scratch_lan input iifname "lo" accept
add rule inet scratch_lan output oifname "lo" accept
add rule inet scratch_lan input iifname "$dev" ip saddr $phone ip daddr $bind accept
add rule inet scratch_lan output oifname "$dev" ip saddr $bind ip daddr $phone accept
create table arp scratch_lan
add chain arp scratch_lan input { type filter hook input priority 0; policy drop; }
add chain arp scratch_lan output { type filter hook output priority 0; policy drop; }
add rule arp scratch_lan input iifname "$dev" arp saddr ip $phone arp daddr ip $bind accept
add rule arp scratch_lan output oifname "$dev" arp saddr ip $bind arp daddr ip $phone accept
RULES
  sysctl -qw net.ipv4.ip_forward=0 net.ipv6.conf.all.forwarding=0 \
    net.ipv6.conf.all.disable_ipv6=1 net.ipv6.conf.default.disable_ipv6=1 &&
    ip link set lo up && ip addr add "$bind/32" dev "$dev" &&
    ip link set "$dev" up || return
  if ! ip route add "$phone/32" dev "$dev" scope link src "$bind"; then
    ip link set "$dev" down
    return 2
  fi
}

scratch_lan_status() {
  # Never persist raw Gradle/fixture output: relay, ticket and link diagnostics are not public.
  local line from=${1:-$PWD/build} to=${2:-$PWD/build}
  while IFS= read -r line; do
    case "$line" in
      'SCRATCH_PHONE_READY: see ready and '*|\
      'SCRATCH_PHONE_VERIFIED: source redirect, target holder, profile, history, memory and authenticated Desktop turn')
        printf '%s\n' "${line%%:*}" ;;
      "SCRATCH_PHONE_TRIAL $from/scratch-"*)
        local suffix=${line#"SCRATCH_PHONE_TRIAL $from/scratch-"}
        if [[ $suffix =~ ^[0-9]+$ ]]; then printf 'SCRATCH_PHONE_TRIAL %s/scratch-%s\n' "$to" "$suffix"; fi ;;
      *SCRATCH_PHONE_UNVERIFIED*) printf '%s\n' SCRATCH_PHONE_UNVERIFIED ;;
    esac
    if [[ $line =~ ^Exception\ in\ thread\ \"main\"\ java\.lang\.IllegalStateException:\ (SCRATCH_RPC_REFUSED\ (agent\.create|conversation\.create|pair\.invite\.create|other)\ (capability_unavailable|permission_denied|app_server_error|other))$ ]]; then
      printf '%s\n' "${BASH_REMATCH[1]}"
    fi
    if [[ $line =~ ^[[:space:]]+at[[:space:]]+(ca\.oculair\.baken\.data\.node\.scratch\.live\.[[:alnum:]_.\$]+\([[:alnum:]_.]+:[0-9]+\))$ ]]; then
      printf 'Scratch fixture frame: %s\n' "${BASH_REMATCH[1]}"
    fi
  done
}
