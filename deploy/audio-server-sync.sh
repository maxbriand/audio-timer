#!/bin/zsh
# Rebuild the derived views (CSV roll-up + daily record) over the Nights-log day files.
#
# Since 2026-08-19 the day files land here directly: log-receiver.py runs on this Mac
# (com.maxbriand.audio-receiver), published as audio.maximebriand.com through a reverse SSH
# tunnel held open by com.maxbriand.audio-tunnel — the VPS relays, it no longer stores.
# So there is nothing to pull any more; this script's job is only to keep the CSV and the
# daily record from drifting away from the day files.
#
#   Day files    ~/Documents/Body/sources/self-monitoring/audio-sessions/YYYY-MM-DD.json
#                (written live by log-receiver.py as the phone uploads)
#   Derived      sessions.csv next to them, and the daily record (scripts/sleep-diary.py)
#                as ~/Documents/Body/sources/self-monitoring/daily.csv — the row spans the whole
#                day (light, melatonin, work, the night), so it sits at the sources
#                root, beside the day-file folders (moved 2026-11-09)
#
# Run by ~/Library/LaunchAgents/com.maxbriand.audio-server-sync.plist. Safe to run by hand
# at any time; it is idempotent and takes a lock, so two copies can never fight.
#
# Override any path with an environment variable of the same name if the layout ever moves.
#
# NEEDS FULL DISK ACCESS: the destination is under ~/Documents, which macOS (TCC) denies to
# launchd background agents — silently, with no prompt. Grant it once: System Settings →
# Privacy & Security → Full Disk Access → add /bin/zsh. Without it every run logs
# "Operation not permitted" (full error in $TMPDIR/audio-server-sync.debug).

set -u

# launchd gives a process almost no PATH, so name the tools' real locations.
export PATH="/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"

DEST_DIR="${AUDIO_SYNC_DEST:-$HOME/Documents/Body/sources/self-monitoring/audio-sessions}"
DIARY_DIR="${AUDIO_SYNC_DIARY_DEST:-$HOME/Documents/Body/sources/self-monitoring}"
LOG_FILE="${AUDIO_SYNC_LOG:-$HOME/Library/Logs/audio-server-sync.log}"
LOCK_DIR="${TMPDIR:-/tmp}/audio-server-sync.lock"
# The CSV roll-up lives next to this script, in the audio-timer checkout.
TO_CSV="${0:A:h}/../scripts/sessions-json-to-csv.py"

REPO_DIR="${AUDIO_SYNC_REPO:-$HOME/Projects/audio-timer}"
STAMP="${AUDIO_SYNC_STAMP:-$HOME/Library/Logs/audio-server-sync.last-ok}"

mkdir -p "$(dirname "$LOG_FILE")"
log(){ print -r -- "$(date '+%Y-%m-%d %H:%M:%S')  $*" >> "$LOG_FILE" }

# Once a day, at or after 16:00 — never before. launchd fires this at 16:00 (or on wake if
# the Mac slept through it) and again at every login (RunAtLoad, for the powered-off case);
# this guard is what turns "runs at every trigger" into "runs once per 16:00 deadline".
# The most recent deadline is today's 16:00 if that has passed, otherwise yesterday's; if the
# last successful pull is newer than that, nothing is owed. --force (or a failed last pull)
# skips the guard, so testing by hand never has to wait for the clock.
if [[ "${1:-}" != "--force" ]]; then
  due=$(date -v16H -v0M -v0S +%s)
  (( $(date +%s) < due )) && due=$(( due - 86400 ))
  if [[ -f "$STAMP" ]] && (( $(stat -f %m "$STAMP") >= due )); then
    log "not due: already pulled since $(date -r $due '+%a %H:%M')"
    exit 0
  fi
fi

# A previous run that is still going (a slow transfer on a bad connection) wins; this one leaves.
if ! mkdir "$LOCK_DIR" 2>/dev/null; then
  log "skip: another run holds the lock"
  exit 0
fi
trap 'rmdir "$LOCK_DIR" 2>/dev/null' EXIT INT TERM

mkdir -p "$DEST_DIR"

days=$(ls -1 "$DEST_DIR"/*.json 2>/dev/null | wc -l | tr -d ' ')

# Surface a silent upload outage the day it happens, not weeks later (Sep 1-3 2026 the
# tunnel's remote port was stuck and nobody noticed until the diary looked empty). If no
# day file has been written for 36 h the phone is not reaching the receiver — log it AND
# raise a notification. 36 h tolerates one quiet day-file boundary; two nights never pass
# without a write. curl https://audio.maximebriand.com/ answering 501 means the path is up.
newest=$(ls -t "$DEST_DIR" 2>/dev/null | grep -E '^[0-9]{4}-[0-9]{2}-[0-9]{2}\.json$' | head -1)
if [[ -n "$newest" ]]; then
  age_h=$(( ($(date +%s) - $(stat -f %m "$DEST_DIR/$newest")) / 3600 ))
  if (( age_h > 36 )); then
    log "STALE: newest day file ($newest) is ${age_h}h old — uploads are not arriving; check the tunnel (curl https://audio.maximebriand.com/ should return 501)"
    osascript -e "display notification \"Newest day file is ${age_h}h old — check the tunnel.\" with title \"Audio-timer uploads stale\"" 2>/dev/null || true
  fi
fi

# One flat CSV alongside the JSON, so the sessions can be read without parsing 200 files.
# Keep its stderr out of the count — it warns there about day files it had to skip, and
# folding that into stdout would put prose where the number goes.
rows='?'
if [[ -f "$TO_CSV" ]] && command -v python3 >/dev/null 2>&1; then
  csv_err="${TMPDIR:-/tmp}/audio-server-sync.csv-err"
  if csv_out="$(python3 "$TO_CSV" "$DEST_DIR" "$DEST_DIR/sessions.csv" 2>"$csv_err")"; then
    rows="$csv_out"
  else
    log "csv roll-up failed: $(tr '\n' ' ' < "$csv_err")"
  fi
  [[ -s "$csv_err" ]] && log "csv roll-up warnings: $(tr '\n' ' ' < "$csv_err")"
  rm -f "$csv_err"
fi

log "rebuilt · $days day files · $rows sessions"

# The Mac's work sessions, one row each with its category, read from Cadence into
# computer-time.csv BEFORE deriving: the record's computer column adds them up. The
# com.maxbriand.computer-time job already rewrites it live as each session ends; this run
# is the safety net. A failed refresh only means the file keeps the sessions it had.
mkdir -p "$DIARY_DIR"
python3 "$REPO_DIR/scripts/computer-time.py" "$DIARY_DIR/computer-time.csv" >/dev/null 2>&1 || log "computer-time refresh failed (the file keeps its sessions)"

# The daily record is derived, like the CSV: rebuilt whole on every run so it can never
# drift from the day files. Its rules live in scripts/sleep-diary.py. Read from the day
# files, written as daily.csv at the self-monitoring root.
python3 "$REPO_DIR/scripts/sleep-diary.py" "$DEST_DIR" "$DIARY_DIR" >/dev/null 2>&1 || log "daily-record generation failed (data is safe; the record is derived)"

# The exercise log is NOT derived: it carries hand-written rows (a session logged from
# memory, one recovered from a screenshot) beside the synced ones, so it can never be
# rebuilt wholesale. The fill tool only adds days the file lacks and updates rows it wrote
# itself — a human's row always wins — which makes it safe to run on every sync.
python3 "$REPO_DIR/scripts/exercise-log-fill.py" "$DIARY_DIR/exercise-log.csv" >/dev/null 2>&1 || log "exercise-log fill failed (the log keeps its rows)"

# The anxiety log, same contract: the receiver already fills it as each daily check arrives;
# this run is the safety net. It adds the days the file lacks, rewrites only its own rows,
# and never touches the header or a hand-written line.
python3 "$REPO_DIR/scripts/anxiety-log-fill.py" "$DIARY_DIR/anxiety-checks" "$DIARY_DIR/anxiety-log.csv" --write >/dev/null 2>&1 || log "anxiety-log fill failed (the log keeps its rows)"

# Stamped only after a run that worked — a failed one leaves the run owed, so the next
# trigger (a login, or tomorrow's 16:00) retries instead of skipping.
touch "$STAMP"

# Keep the log from growing without bound.
if [[ -f "$LOG_FILE" ]] && (( $(wc -l < "$LOG_FILE") > 2000 )); then
  tail -n 500 "$LOG_FILE" > "$LOG_FILE.tmp" && mv "$LOG_FILE.tmp" "$LOG_FILE"
fi
