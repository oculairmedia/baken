#!/usr/bin/env bash
# Rename a Meridian host to Baken: /opt|/etc|/var/lib|/usr/local/lib/meridian -> .../baken, the meridian-*
# units -> baken-* with the same content (paths and unit names rewritten), /var/log/meridian-* -> baken-*,
# and the logrotate entry. Bead letta-mobile-j7trt (track B).
#
#   cutover-to-baken.sh                 dry run (the default): read-only, prints every step it would take
#   cutover-to-baken.sh --apply         do it; any failed step or check rolls everything back
#   cutover-to-baken.sh --rollback DIR  undo a finished (or interrupted) cutover from its journal directory
#
# Run --apply DETACHED, as root: it stops the App Server, and an agent shell inside that unit dies with it.
#   systemd-run --unit=baken-cutover --collect --no-block /path/to/cutover-to-baken.sh --apply
# It refuses to start from inside a unit it is about to stop. Output: /var/log/baken-cutover-<ts>.log.
#
# Order: stop the old units (timers, watchdog, wrapper, App Server; the builds slice is left alone so adopted
# builds keep running), disable them, rename the directories and leave old -> new symlinks for one release,
# re-point absolute symlinks inside them, rename the logs, rewrite the env files and helper scripts, write the
# baken-* units and drop-ins, enable and start them, then verify: the App Server active and owning
# 127.0.0.1:4500, the wrapper reaching `generation.ready` (verify-iroh-wrapper-ready.sh), the timers active.
# Every change is journalled before the next one; on failure the journal is replayed backwards and the old
# units are restored to their recorded state. Old unit files stay on disk, disabled, until the next release.
#
# Not touched (they keep working through the compat symlinks; listed at the end of every run): units this
# repository does not own (e.g. newt.service, meridian-gemini-shim), cron, nginx, and letta-code's
# ~/.letta/settings.json hooks and mcp_config.json (install-baken.sh re-registers the hooks at their new path).
# /run/meridian (the `meridian` tools CLI socket) keeps its name: it belongs to the agent-facing CLI.
#
# Test seams (scripts/deploy/cutover-to-baken.test.sh): ROOT prefixes every host path; SYSTEMCTL, SS and
# VERIFY_READY name the tools; SELF_CGROUP_FILE, READY_TIMEOUT_SECONDS, ACTIVE_TIMEOUT_SECONDS, TS.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="${ROOT:-}"
SYSTEMCTL="${SYSTEMCTL:-systemctl}"
SS="${SS:-ss}"
VERIFY_READY="${VERIFY_READY:-$HERE/verify-iroh-wrapper-ready.sh}"
SELF_CGROUP_FILE="${SELF_CGROUP_FILE:-/proc/self/cgroup}"
READY_TIMEOUT_SECONDS="${READY_TIMEOUT_SECONDS:-130}"
ACTIVE_TIMEOUT_SECONDS="${ACTIVE_TIMEOUT_SECONDS:-60}"
TS="${TS:-$(date -u +%Y%m%dT%H%M%SZ)}"

UNIT_DIR="$ROOT/etc/systemd/system"
CONTROL_DIR="$ROOT/etc/systemd/system.control"
DIRS=(/opt/meridian:/opt/baken /etc/meridian:/etc/baken /var/lib/meridian:/var/lib/baken /usr/local/lib/meridian:/usr/local/lib/baken)
UNITS=(meridian-appserver.service meridian-iroh-wrapper.service meridian-stall-watchdog.service
  meridian-build-adopter.service meridian-build-adopter.timer meridian-cron-sensing.service
  meridian-cron-sensing.timer meridian-builds.slice)
STOP_ORDER=(meridian-build-adopter.timer meridian-cron-sensing.timer meridian-stall-watchdog.service
  meridian-build-adopter.service meridian-cron-sensing.service meridian-iroh-wrapper.service meridian-appserver.service)
START_ORDER=(baken-appserver.service baken-iroh-wrapper.service baken-stall-watchdog.service
  baken-build-adopter.timer baken-cron-sensing.timer)

MODE=dry-run
JOURNAL_DIR=""
case "${1:-}" in
  "") ;;
  --apply) MODE=apply ;;
  --rollback) MODE=rollback; JOURNAL_DIR="${2:?--rollback needs the journal directory}" ;;
  -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
  *) echo "usage: $0 [--apply | --rollback JOURNAL_DIR]" >&2; exit 64 ;;
esac

say() { printf '%s\n' "$*"; }
new_name() { local u="$1"; printf 'baken-%s' "${u#meridian-}"; }

# Paths and unit names in a unit, env file or helper script. The wrapper binary inside a release tree keeps
# its packaged name (bin/meridian-iroh-wrapper); RuntimeDirectory=meridian (the tools CLI socket) stays.
rewrite_text() {
  sed -E \
    -e 's#bin/meridian-iroh-wrapper#bin/@@BAKEN_KEEP_BIN@@#g' \
    -e 's#/opt/meridian#/opt/baken#g; s#/etc/meridian#/etc/baken#g; s#/var/lib/meridian#/var/lib/baken#g' \
    -e 's#/usr/local/lib/meridian#/usr/local/lib/baken#g; s#/var/log/meridian-#/var/log/baken-#g' \
    -e 's#/run/meridian-appserver#/run/baken-appserver#g; s#RuntimeDirectory=meridian-appserver#RuntimeDirectory=baken-appserver#g' \
    -e 's#^StateDirectory=meridian$#StateDirectory=baken#' \
    -e 's#meridian\.slice#baken.slice#g' \
    -e 's#\bmeridian-(appserver|iroh-wrapper|stall-watchdog|build-adopter|cron-sensing|builds)\b#baken-\1#g' \
    -e 's#bin/@@BAKEN_KEEP_BIN@@#bin/meridian-iroh-wrapper#g'
}
OLD_TOKENS='/opt/meridian|/etc/meridian|/var/lib/meridian|/usr/local/lib/meridian|/var/log/meridian-|/run/meridian-appserver|meridian-(appserver|iroh-wrapper|stall-watchdog|build-adopter|cron-sensing|builds)|meridian\.slice|StateDirectory=meridian'

present_units() { local u; for u in "${UNITS[@]}"; do [ -f "$UNIT_DIR/$u" ] && printf '%s\n' "$u"; done; }
unit_state() { "$SYSTEMCTL" "$1" "$2" 2>/dev/null | head -n1; }

# ---------------------------------------------------------------- journal + rollback
journal() { [ "$MODE" = apply ] && printf '%s\n' "$*" >> "$JOURNAL_DIR/journal"; }

rollback_from() {
  local dir="$1" op a b
  [ -f "$dir/journal" ] || { say "ROLLBACK: no journal at $dir/journal"; return 1; }
  say "== rollback from $dir/journal"
  local u
  for u in "${START_ORDER[@]}"; do "$SYSTEMCTL" stop "$u" >/dev/null 2>&1 || true; done
  while IFS=' ' read -r op a b _; do
    case "$op" in
      enabled) "$SYSTEMCTL" disable "$a" >/dev/null 2>&1 || true; say "  disabled $a" ;;
      created) rm -rf -- "$a"; say "  removed $a" ;;
      linked) [ -L "$a" ] && rm -f -- "$a" && say "  unlinked $a" ;;
      renamed) if [ ! -e "$a" ] && [ -e "$b" ]; then mv -T -- "$b" "$a" && say "  moved $b back to $a"; fi ;;
      rewrote) cp -p -- "$b" "$a" && say "  restored $a" ;;
      relinked) ln -sfn -- "$b" "$a" && say "  re-pointed $a -> $b" ;;
    esac
  done < <(tac "$dir/journal")
  "$SYSTEMCTL" daemon-reload >/dev/null 2>&1 || true
  # Restore each old unit to the state recorded before the cutover touched it, App Server first.
  local order=(meridian-appserver.service meridian-iroh-wrapper.service meridian-stall-watchdog.service
    meridian-build-adopter.timer meridian-cron-sensing.timer)
  for u in "${order[@]}"; do
    local line; line="$(grep -m1 "^before $u " "$dir/journal" || true)"
    [ -n "$line" ] || continue
    set -- $line
    [ "$3" = enabled ] && "$SYSTEMCTL" enable "$u" >/dev/null 2>&1
    [ "$4" = active ] && "$SYSTEMCTL" start "$u" >/dev/null 2>&1 && say "  started $u"
  done
  say "rollback finished: the meridian-* units and paths are back"
}

fail() {
  say "FAIL  $*"
  if [ "$MODE" = apply ]; then
    rollback_from "$JOURNAL_DIR"
    say "the cutover did not happen; host state restored. Journal kept at $JOURNAL_DIR"
  fi
  exit 1
}

# One mutating step: printed in a dry run, executed (and checked) when applying.
step() {
  if [ "$MODE" = dry-run ]; then say "  would: $*"; return 0; fi
  say "  + $*"
  "$@" || fail "step failed: $*"
}

# ---------------------------------------------------------------- preflight (read-only)
already_done() { [ -L "$ROOT/etc/meridian" ] && [ -d "$ROOT/etc/baken" ] && [ -f "$UNIT_DIR/baken-appserver.service" ]; }

preflight() {
  say "== preflight ($MODE, root='${ROOT:-/}')"
  local problems=0 pair old new u
  [ -f "$UNIT_DIR/meridian-appserver.service" ] || { say "  missing $UNIT_DIR/meridian-appserver.service"; problems=1; }
  for pair in "${DIRS[@]}"; do
    old="$ROOT${pair%%:*}" new="$ROOT${pair##*:}"
    if [ -e "$new" ] || [ -L "$new" ]; then say "  $new already exists"; problems=1; fi
    [ -L "$old" ] && { say "  $old is already a symlink"; problems=1; }
  done
  while read -r u; do
    [ -n "$u" ] || continue
    [ -e "$UNIT_DIR/$(new_name "$u")" ] && { say "  $UNIT_DIR/$(new_name "$u") already exists"; problems=1; }
    say "  $u: $(unit_state is-enabled "$u") / $(unit_state is-active "$u")"
  done < <(present_units)
  [ "$problems" = 0 ] || { say "preflight failed: nothing was changed"; exit 1; }
}

refuse_inside_units() {
  local cg; cg="$(cat "$SELF_CGROUP_FILE" 2>/dev/null || true)"
  case "$cg" in
    *meridian-appserver.service*|*meridian-iroh-wrapper.service*)
      say "ABORT: this shell runs inside a unit the cutover stops; it would kill itself mid-way. Nothing changed."
      say "  systemd-run --unit=baken-cutover --collect --no-block $HERE/cutover-to-baken.sh --apply"
      exit 64 ;;
  esac
}

# ---------------------------------------------------------------- the steps
stop_old_units() {
  say "== stop and disable the meridian units (downtime starts)"
  local u
  while read -r u; do
    [ -n "$u" ] || continue
    journal "before $u $(unit_state is-enabled "$u") $(unit_state is-active "$u")"
  done < <(present_units)
  for u in "${STOP_ORDER[@]}"; do [ -f "$UNIT_DIR/$u" ] && step "$SYSTEMCTL" stop "$u"; done
  for u in "${STOP_ORDER[@]}"; do
    [ -f "$UNIT_DIR/$u" ] || continue
    [ "$(unit_state is-enabled "$u")" = enabled ] && step "$SYSTEMCTL" disable "$u"
  done
  return 0
}

rename_dir() {
  local old="$1" new="$2"
  step mv -T -- "$old" "$new" && journal "renamed $old $new"
  step ln -s -- "$new" "$old" && journal "linked $old"
}

repoint_links() {
  local new="$1" oldp="$2" newp="$3" link target
  [ -d "$new" ] || [ "$MODE" = dry-run ] || return 0
  local scan="$new"; [ "$MODE" = dry-run ] && scan="$ROOT$oldp"
  while IFS= read -r link; do
    target="$(readlink -- "$link")"
    case "$target" in "$ROOT$oldp"/*|"$oldp"/*) ;; *) continue ;; esac
    local fixed="${target/#"$ROOT$oldp"/$ROOT$newp}"; fixed="${fixed/#"$oldp"\//$newp/}"
    [ "$MODE" = dry-run ] && link="${link/#"$ROOT$oldp"/$ROOT$newp}"
    step ln -sfn -- "$fixed" "$link" && journal "relinked $link $target"
  done < <(find "$scan" -maxdepth 4 -type l 2>/dev/null)
}

rename_dirs() {
  say "== rename directories (old paths stay as symlinks for one release)"
  local pair old new
  for pair in "${DIRS[@]}"; do
    old="$ROOT${pair%%:*}" new="$ROOT${pair##*:}"
    [ -d "$old" ] || continue
    rename_dir "$old" "$new"
    repoint_links "$new" "${pair%%:*}" "${pair##*:}"
  done
}

rename_logs() {
  say "== rename logs"
  local f base
  for f in "$ROOT"/var/log/meridian-*; do
    [ -e "$f" ] || continue
    base="$(basename -- "$f")"
    step mv -T -- "$f" "$ROOT/var/log/baken-${base#meridian-}" && journal "renamed $f $ROOT/var/log/baken-${base#meridian-}"
  done
  local rot="$ROOT/etc/logrotate.d/meridian"
  if [ -f "$rot" ]; then
    step write_rewritten "$rot" "$ROOT/etc/logrotate.d/baken"
    step mv -T -- "$rot" "$JOURNAL_DIR/logrotate.meridian" && journal "renamed $rot $JOURNAL_DIR/logrotate.meridian"
  fi
}

write_rewritten() { # src dst: dst must not exist; journalled as created
  local src="$1" dst="$2"
  mkdir -p -- "$(dirname -- "$dst")" || return 1
  rewrite_text < "$src" > "$dst.baken-tmp" && chmod --reference="$src" "$dst.baken-tmp" && mv -T -- "$dst.baken-tmp" "$dst" || return 1
  journal "created $dst"
}

rewrite_in_place() {
  local file="$1" backup
  grep -qE "$OLD_TOKENS" "$file" 2>/dev/null || return 0
  if [ "$MODE" = dry-run ]; then say "  would: rewrite $file"; return 0; fi
  backup="$JOURNAL_DIR/files/${file#"$ROOT"/}"
  mkdir -p -- "$(dirname -- "$backup")" && cp -p -- "$file" "$backup" || fail "cannot back up $file"
  journal "rewrote $file $backup"
  say "  + rewrite $file"
  rewrite_text < "$backup" > "$file" || fail "cannot rewrite $file"
}

rewrite_files() {
  say "== rewrite env files and helper scripts"
  # A dry run has renamed nothing, so it reads the files where they are now.
  local name=baken f; [ "$MODE" = dry-run ] && name=meridian
  for f in "$ROOT/etc/$name"/*.env "$ROOT/usr/local/lib/$name"/*.sh "$ROOT/usr/local/lib/$name"/*.cjs \
    "$ROOT/opt/$name"/bin/*.sh; do
    [ -f "$f" ] && [ ! -L "$f" ] && rewrite_in_place "$f"
  done
  return 0
}

install_new_units() {
  say "== write the baken units (same content, renamed)"
  local u new conf dir
  while read -r u; do
    [ -n "$u" ] || continue
    new="$(new_name "$u")"
    step write_rewritten "$UNIT_DIR/$u" "$UNIT_DIR/$new"
    for dir in "$UNIT_DIR" "$CONTROL_DIR"; do
      [ -d "$dir/$u.d" ] || continue
      for conf in "$dir/$u.d"/*.conf; do
        [ -f "$conf" ] || continue
        step write_rewritten "$conf" "$dir/$new.d/$(basename -- "$conf")"
      done
      [ "$MODE" = apply ] && journal "created $dir/$new.d"
    done
  done < <(present_units)
  step "$SYSTEMCTL" daemon-reload
}

start_new_units() {
  say "== enable and start the baken units"
  local u old line
  for u in "${START_ORDER[@]}"; do
    old="meridian-${u#baken-}"
    [ -f "$UNIT_DIR/$old" ] || continue
    line="$(grep -m1 "^before $old " "$JOURNAL_DIR/journal" 2>/dev/null || true)"
    if [ "$MODE" = dry-run ] || [ "$(set -- $line; printf '%s' "${3:-}")" = enabled ]; then
      step "$SYSTEMCTL" enable "$u" && journal "enabled $u"
    fi
    if [ "$u" = baken-iroh-wrapper.service ] && [ "$MODE" = apply ]; then
      READY_OFFSET="$(stat -c %s "$ROOT/var/log/baken-iroh-wrapper.log" 2>/dev/null || echo 0)"
    fi
    step "$SYSTEMCTL" start "$u"
  done
}

wait_active() {
  local u="$1" deadline=$((SECONDS + ACTIVE_TIMEOUT_SECONDS))
  while [ "$SECONDS" -le "$deadline" ]; do
    [ "$(unit_state is-active "$u")" = active ] && return 0
    sleep 1
  done
  return 1
}

verify() {
  say "== verify"
  if [ "$MODE" = dry-run ]; then
    say "  would: wait for baken-appserver.service active and 127.0.0.1:4500 owned by its MainPID"
    say "  would: $VERIFY_READY on baken-iroh-wrapper.service (Telemetry/AppServerReconnect: generation.ready)"
    say "  would: check baken-build-adopter.timer and baken-cron-sensing.timer active"
    return 0
  fi
  wait_active baken-appserver.service || fail "baken-appserver.service is not active"
  local pid listen
  pid="$("$SYSTEMCTL" show baken-appserver.service -p MainPID --value 2>/dev/null)"
  local deadline=$((SECONDS + ACTIVE_TIMEOUT_SECONDS))
  until listen="$("$SS" -ltnpH 'sport = :4500' 2>/dev/null | grep -F '127.0.0.1:4500')" && [ -n "$pid" ] && grep -q "pid=$pid," <<<"$listen"; do
    [ "$SECONDS" -le "$deadline" ] || fail "127.0.0.1:4500 is not served by baken-appserver (MainPID ${pid:-none}): ${listen:-no listener}"
    sleep 1
    pid="$("$SYSTEMCTL" show baken-appserver.service -p MainPID --value 2>/dev/null)"
  done
  say "PASS  127.0.0.1:4500 served by baken-appserver (pid $pid)"
  if [ -f "$UNIT_DIR/baken-iroh-wrapper.service" ]; then
    IROH_WRAPPER_UNIT=baken-iroh-wrapper.service IROH_WRAPPER_LOG="$ROOT/var/log/baken-iroh-wrapper.log" \
      IROH_WRAPPER_READY_START_OFFSET="${READY_OFFSET:-0}" IROH_WRAPPER_READY_TIMEOUT_SECONDS="$READY_TIMEOUT_SECONDS" \
      bash "$VERIFY_READY" || fail "baken-iroh-wrapper.service did not reach generation.ready"
  fi
  local t
  for t in baken-build-adopter.timer baken-cron-sensing.timer; do
    [ -f "$UNIT_DIR/$t" ] || continue
    wait_active "$t" || fail "$t is not active"
    say "PASS  $t active"
  done
}

foreign_references() {
  say "== left as they are (they reach the new paths through the compat symlinks)"
  local hits
  hits="$(grep -lsE '/opt/meridian|/etc/meridian|/usr/local/lib/meridian|/var/lib/meridian' \
    "$UNIT_DIR"/*.service "$UNIT_DIR"/*.timer "$ROOT"/etc/cron.d/* "$ROOT"/var/spool/cron/crontabs/* \
    "$ROOT"/root/.letta/settings.json "$ROOT"/root/.letta/mcp_config.json 2>/dev/null | grep -vE '/(meridian|baken)-[^/]*$' || true)"
  if [ -n "$hits" ]; then printf '  %s\n' $hits; else say "  none"; fi
  local others="" f name
  for f in "$UNIT_DIR"/meridian-*; do
    [ -e "$f" ] || continue
    name="$(basename -- "$f")"
    case " ${UNITS[*]} " in *" ${name%.d} "*|*" ${name%.bak*} "*) continue ;; esac
    others="$others $name"
  done
  say "  units not owned by this repository keep their names:${others:- none}"
}

# ---------------------------------------------------------------- main
if [ "$MODE" = rollback ]; then
  rollback_from "$JOURNAL_DIR"; exit $?
fi
if already_done; then say "already cut over: $ROOT/etc/meridian is a link and baken-appserver.service exists; nothing to do"; exit 0; fi
[ "$MODE" = apply ] && refuse_inside_units
preflight
if [ "$MODE" = apply ]; then
  JOURNAL_DIR="$ROOT/var/backups/baken-cutover-$TS"
  mkdir -p -- "$JOURNAL_DIR" && : > "$JOURNAL_DIR/journal" || { say "cannot create $JOURNAL_DIR"; exit 1; }
  exec > >(tee -a "$ROOT/var/log/baken-cutover-$TS.log") 2>&1
  trap 'fail "interrupted"' INT TERM HUP
else
  JOURNAL_DIR="$ROOT/var/backups/baken-cutover-$TS"
fi
stop_old_units
rename_dirs
rename_logs
rewrite_files
install_new_units
start_new_units
verify
foreign_references
if [ "$MODE" = dry-run ]; then
  say "dry run: nothing was changed. Apply with: systemd-run --unit=baken-cutover --collect --no-block $HERE/cutover-to-baken.sh --apply"
  exit 0
fi
trap - INT TERM HUP
say "DONE  the host runs as baken. Old unit files stay disabled; remove them and the old-path symlinks next release."
say "Rollback: systemd-run --unit=baken-rollback --collect --no-block $HERE/cutover-to-baken.sh --rollback $JOURNAL_DIR"
