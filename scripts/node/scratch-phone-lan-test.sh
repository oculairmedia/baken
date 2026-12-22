#!/usr/bin/env bash
# Run as root with CAP_SYS_ADMIN/CAP_NET_ADMIN; uses only an ephemeral network namespace.
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ $# == 0 ]]; then
  outer=$(readlink /proc/self/ns/net)
  exec unshare -n bash scripts/node/scratch-phone-lan-test.sh "$outer"
fi
[[ $# == 1 && $1 != "$(readlink /proc/self/ns/net)" && $(readlink /proc/self/ns/net) != "$(readlink /proc/1/ns/net)" ]]
# shellcheck source=scripts/node/scratch-phone-lan.sh
source scripts/node/scratch-phone-lan.sh
reject() {
  if "$@" >/dev/null 2>&1; then printf 'Unexpected success: %s\n' "$*" >&2; exit 1; fi
}
ip link add trial0 type dummy
reject configure_scratch_lan "$(readlink /proc/self/ns/net)" trial0 10.30.0.1 10.30.0.2
reject configure_scratch_lan "$1" trial0 10.30.0.1 8.8.8.8
reject configure_scratch_lan "$1" trial0 10.30.0.1 10.30.0.01
reject configure_scratch_lan "$1" trial0 10.30.0.1 10.30.0.1
ip link add unexpected type dummy
reject configure_scratch_lan "$1" trial0 10.30.0.1 10.30.0.2
ip link del unexpected
ip route add blackhole default
reject configure_scratch_lan "$1" trial0 10.30.0.1 10.30.0.2
ip route del blackhole default
[[ -z $(nft list tables) ]]
configure_scratch_lan "$1" trial0 10.30.0.1 10.30.0.2
reject configure_scratch_lan "$1" trial0 10.30.0.1 10.30.0.2
[[ $(ip -4 route show) == '10.30.0.2 dev trial0 scope link src 10.30.0.1 '* ]]
[[ $(sysctl -n net.ipv4.ip_forward) == 0 && $(sysctl -n net.ipv6.conf.all.disable_ipv6) == 1 ]]
# Give another address a route after setup, proving nft drops it independently of routing.
ip route add 10.30.0.3/32 dev trial0 scope link src 10.30.0.1
python3 -I - <<'PY'
import errno, socket
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as listener:
    listener.bind(('127.0.0.1', 0))
    listener.settimeout(2)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
        client.sendto(b'loopback', listener.getsockname())
        assert listener.recv(64) == b'loopback'
        assert client.sendto(b'trial', ('10.30.0.2', 54321)) == 5
        try:
            client.sendto(b'blocked', ('10.30.0.3', 54321))
        except OSError as e:
            assert e.errno == errno.EPERM, e
        else:
            raise AssertionError('unapproved destination was not blocked')
PY
out=$(printf '%s\n' 'secret pairing link' "SCRATCH_PHONE_TRIAL $PWD/build/scratch-123" \
  "SCRATCH_PHONE_TRIAL $PWD/build/scratch-123 extra" 'SCRATCH_PHONE_READY: see ready and secret' | scratch_lan_status "$PWD/build" "$PWD/build")
[[ $out == "SCRATCH_PHONE_TRIAL $PWD/build/scratch-123"$'\nSCRATCH_PHONE_READY' ]]
printf '%s\n' 'PASS: scratch LAN guards, loopback, exact IPv4 egress, and status redaction'
