#!/usr/bin/env bash
# Two isolated Linux hosts. All runtime state, pairing material and home directories are disposable.
set -euo pipefail
umask 077

# Observe the committed log independently of the command responses. Only scratch hosts use this reader.
if [[ ${1:-} == --snapshot ]]; then
  exec python3 - "$2" "$3" "$4" <<'PY'
import base64, hashlib, json, pathlib, sqlite3, sys
import cbor2

root = pathlib.Path(sys.argv[1]).resolve(strict=True)
agent, conversation = sys.argv[2:]
assert all(k and pathlib.Path(k).name == k and k not in {'.', '..'} for k in [agent, conversation])
node = json.loads((root / 'receipt.json').read_text())['node_id']
db = (root / 'core' / node / 'node.sqlite').resolve(strict=True)
assert db.is_relative_to(root)
conn = sqlite3.connect(db.as_uri() + '?mode=ro', uri=True)
rows = conn.execute("""
    SELECT hex(e.entry_hash), e.epoch_n, e.kind,
           CASE WHEN e.kind = 3 THEN b.bytes END
    FROM log_entry e JOIN placement p ON p.log_id = e.log_id
    LEFT JOIN blob b ON b.hash = e.payload_hash
    WHERE p.agent_id = ? ORDER BY e.seq, e.entry_hash
""", (agent,)).fetchall()
epochs = [epoch for _, epoch, kind, _ in rows if kind == 1]
result = dict(hashes=[row[0] for row in rows], epochs=epochs)
checkpoints = [payload for _, _, kind, payload in rows if kind == 3]
backend = (root / 'backend').resolve(strict=True)
def digest(data):
    return hashlib.sha256(data).hexdigest()
def fingerprint(entries):
    return digest(json.dumps(entries, separators=(',', ':')).encode())
if checkpoints and checkpoints[-1]:
    checkpoint = cbor2.loads(checkpoints[-1])
    manifest = [(path, sha.hex(), size) for path, sha, size in checkpoint[0]]
    if manifest:
        result['checkpoint'] = fingerprint(manifest)
        disk = []
        for path, _, _ in manifest:
            file = (backend / path).resolve()
            assert file.is_relative_to(backend)
            if file.is_file():
                data = file.read_bytes()
                disk.append((path, digest(data), len(data)))
        result['installed'] = fingerprint(disk)
key = 'default:' + agent if conversation == 'default' else 'conversation:' + conversation
encoded = base64.urlsafe_b64encode(key.encode()).rstrip(b'=').decode('ascii')
history = (backend / 'conversations' / encoded / 'messages.jsonl').resolve()
assert history.is_relative_to(backend)
result['slow_answer'] = history.is_file() and 'MOVE_CHECK_DRAINED' in history.read_text()
memory = (backend / 'memfs' / agent / 'memory' / 'move_check.md').resolve()
assert memory.is_relative_to(backend)
if memory.is_file() and memory.stat().st_size <= 64:
    result['memory'] = memory.read_text().strip()
print(json.dumps(result))
PY
fi

repo=$(cd "$(dirname "$0")/../.." && pwd)
: "${BAKEN_CORE_LIBRARY:?set the Linux core library}"
: "${BAKEN_MOVE_CHECK_OUT:?set a fresh artifact directory}"
work=$(mktemp -d)
pids=()
cleanup() {
  local pid
  for pid in "${pids[@]}"; do kill -TERM "$pid" 2>/dev/null || true; done
  for pid in "${pids[@]}"; do wait "$pid" 2>/dev/null || true; done
  rm -rf -- "$work"
}
trap cleanup EXIT
export BAKEN_MOVE_CHECK_ROOT="$work/hosts"
export BAKEN_MOVE_CHECK_OBSERVER="$repo/scripts/node/move-check-stage1.sh"
mkdir "$BAKEN_MOVE_CHECK_ROOT"
mkdir -p "$BAKEN_MOVE_CHECK_OUT"
cli="$repo/android-compose/cli/build/install/meridian/bin/meridian"
wrapper="$repo/android-compose/iroh-wrapper-cli/build/install/meridian-iroh-wrapper/bin/meridian-iroh-wrapper"
export JAVA_OPTS="-Duniffi.component.baken_core.libraryOverride=$BAKEN_CORE_LIBRARY"
"$cli" node prepare-move-check

# Fetch precisely the same immutable tarball as the product. Verify integrity before npm sees the code.
pins="$repo/android-compose/letta-code-runtime/letta-code-runtime.properties"
version=$(sed -n 's/^lettaCodeVersion=//p' "$pins")
integrity=$(sed -n 's/^lettaCodeIntegrity=//p' "$pins")
curl --fail --silent --show-error --retry 3 "https://registry.npmjs.org/@letta-ai/letta-code/-/letta-code-$version.tgz" -o "$work/runtime.tgz"
[[ "sha512-$(openssl dgst -sha512 -binary "$work/runtime.tgz" | openssl base64 -A)" == "$integrity" ]]
npm install --prefix "$work/runtime" --no-audit --no-fund "$work/runtime.tgz"
entry="$work/runtime/node_modules/@letta-ai/letta-code/letta.js"
patch="$repo/scripts/appserver/runtime-patches"
[[ -x $entry ]]
export BAKEN_MOVE_CHECK_MODEL_LOG_A="$BAKEN_MOVE_CHECK_OUT/model-a.jsonl"
export BAKEN_MOVE_CHECK_MODEL_LOG_B="$BAKEN_MOVE_CHECK_OUT/model-b.jsonl"

start_host() {
  local dir="$BAKEN_MOVE_CHECK_ROOT/$1" other="$BAKEN_MOVE_CHECK_ROOT/$2" port=$3 log=$4
  mkdir -p "$dir"/{home,config/mods,backend/providers,run,core}
  cp -f "$patch/mods/profile-provider.mjs" "$dir/config/mods/"
  echo '{"check":{"name":"Move check","contextWindow":32768,"maxTokens":1024}}' > "$dir/profiles.json"
  echo '{"check":{"handle":"lmstudio/ci/move-check"}}' > "$dir/bindings.json"
  cat > "$dir/backend/providers/auth.json" <<EOF
{"version":1,"providers":{"lc-lmstudio":{"id":"local-provider-lc-lmstudio","name":"lc-lmstudio","provider_type":"lmstudio","provider_category":"byok","auth":{"type":"api","key":"lm-studio"},"base_url":"http://127.0.0.1:$port/v1"}}}
EOF
  : > "$log"
  FAKE_LLM_MOVE_CHECK=1 FAKE_LLM_PORT="$port" FAKE_LLM_LOG="$log" FAKE_LLM_MODEL=ci/move-check \
    node "$repo/scripts/embedded-runtime/fake-llm.cjs" &
  pids+=("$!")
  (
    cd "$dir/run"
    export HOME="$dir/home" JAVA_OPTS="-Duser.home=$dir/home" LETTA_CONFIG_DIR="$dir/config"
    export LETTA_CLI_PATH_REAL="$entry" NODE_OPTIONS="--import=$patch/letta-code-patch-register.mjs"
    export LETTA_PATCH_STATUS_FILE="$dir/lcp-patches.status" LETTA_LOCAL_BACKEND_DIR="$dir/backend"
    export LETTA_LOCAL_BACKEND_EXPERIMENTAL=1 LETTA_LOCAL_BACKEND_EXECUTOR=pi
    export LETTA_MODEL_PROFILES="$dir/profiles.json" LETTA_MODEL_PROFILE_BINDINGS="$dir/bindings.json"
    export LMSTUDIO_BASE_URL="http://127.0.0.1:$port/v1" LMSTUDIO_API_KEY=lm-studio
    export GIT_AUTHOR_NAME=MoveCheck GIT_COMMITTER_NAME=MoveCheck
    export GIT_AUTHOR_EMAIL=check@example.invalid GIT_COMMITTER_EMAIL=check@example.invalid
    exec "$wrapper" app-server-serve-iroh --plugins off --own-app-server --letta-command "$entry" \
      --local-backend-dir "$dir/backend" --runtime-patch-status-file "$LETTA_PATCH_STATUS_FILE" \
      --iroh-port "$(cat "$dir/shell.port")" --iroh-secret-key-file "$dir/shell.key" \
      --pairing-store-file "$dir/paired.json" --core-node --core-node-dir "$dir/core" \
      --core-iroh-bind "0.0.0.0:$(cat "$dir/core.port")" --core-no-relays \
      --core-membership "$BAKEN_MOVE_CHECK_ROOT/membership" --core-peer "$(cat "$other/core.peer")" \
      --core-receipt "$dir/receipt.json"
  ) > "$dir/wrapper.log" 2>&1 &
  pids+=("$!")
  echo "$!" > "$dir/host.pid"
}
start_host a b 44605 "$BAKEN_MOVE_CHECK_MODEL_LOG_A"
start_host b a 44606 "$BAKEN_MOVE_CHECK_MODEL_LOG_B"
for side in a b; do
  dir="$BAKEN_MOVE_CHECK_ROOT/$side"
  for _ in {1..180}; do
    if grep -q 'Listening on Iroh' "$dir/wrapper.log"; then break; fi
    kill -0 "$(cat "$dir/host.pid")" 2>/dev/null || break
    sleep 1
  done
  if ! grep -q 'Listening on Iroh' "$dir/wrapper.log"; then
    echo "::error::Host $side failed to start"
    grep -Eo '[a-zA-Z0-9.]+(Exception|Error)|activation failed|library unavailable' "$dir/wrapper.log" | tail -12 || true
    exit 1
  fi
done
# Only the GitHub job exercises pairing, against the two hosts just provisioned here.
unset BAKEN_MOVE_CHECK_PAIRED_TURN
if [[ ${GITHUB_ACTIONS:-} == true ]]; then
  export BAKEN_MOVE_CHECK_PAIRED_TURN=1
fi
"$cli" node move-check --stage 1 --a "$(cat "$BAKEN_MOVE_CHECK_ROOT/a/shell.peer")" \
  --b "$(cat "$BAKEN_MOVE_CHECK_ROOT/b/shell.peer")"

python3 - "$BAKEN_MOVE_CHECK_OUT/record.json" "${BAKEN_MOVE_CHECK_PAIRED_TURN:-}" <<'PY'
import json, pathlib, sys

record = json.loads(pathlib.Path(sys.argv[1]).read_text())
steps = record["steps"]
if len(steps) != 13 or any(step["result"] != "PASS" for step in steps):
    raise SystemExit("Move check did not complete all thirteen steps")
for name in ("a", "b"):
    sample = record["bytes_sent"][name]
    if sample["node_id"] != steps[0]["evidence"][name]:
        raise SystemExit("Endpoint counter belongs to a different core")
    start, end, delta = (int(sample[key]) for key in ("start", "end", "delta"))
    if not (0 <= start < end < 2**64 and end - start == delta):
        raise SystemExit("Invalid endpoint byte delta")
if sys.argv[2] == "1":
    proof = steps[3]["evidence"]
    if steps[3]["step"] != "turns_a" or proof.get("scoped_peer_turn") is not True or proof.get("revoked_redial_denied") is not True:
        raise SystemExit("Missing scoped peer turn or revoked-redial evidence")
PY
