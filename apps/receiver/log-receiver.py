#!/usr/bin/env python3
"""Receives the phone's Nights log and files it by day.

The phone deletes a night from its own storage on the strength of what this answers, so the
two things that matter here are not the storing but the answering:

  * every write is an upsert keyed on the session id, so a retry after a dropped response
    (the phone's network dying mid-reply is the ordinary case) cannot duplicate a night;
  * the reply lists exactly the ids that reached disk, and the phone clears only those.

Fail loudly rather than accepting: a 5xx makes the phone keep the night and try again, which
is always the better outcome. Never answer 2xx for something not written.

The day files mirror the layout the GitHub sync already writes, so anything that reads those
reads these — one JSON file per local day, sessions sorted by start time.

Run it:

    AUDIO_TIMER_TOKEN=$(openssl rand -hex 32) \\
    AUDIO_TIMER_DIR=/var/lib/audio-timer \\
    python3 log-receiver.py

Listens on 127.0.0.1:8787 by default. Put it behind nginx/Caddy with TLS — the phone refuses
a plain-http URL for anything but localhost, because the token travels in a header.
"""

import csv
import hmac
import json
import os
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

TOKEN = os.environ.get("AUDIO_TIMER_TOKEN", "")
ROOT = Path(os.environ.get("AUDIO_TIMER_DIR", "./audio-sessions")).expanduser()
HOST = os.environ.get("AUDIO_TIMER_HOST", "127.0.0.1")
PORT = int(os.environ.get("AUDIO_TIMER_PORT", "8787"))
ORIGIN = os.environ.get("AUDIO_TIMER_ORIGIN", "*")
MAX_BODY = 4 * 1024 * 1024          # a night is ~400 bytes; this is 10k of them

# Only these are stored, whatever else the phone sends. Adding a field to the app must be a
# decision here too, not something that starts being kept by accident.
FIELDS = (
    "id", "started", "ended", "listenedMinutes", "timerMinutes", "timerCancelled",
    "timerAutoArmed", "speed", "fadeInSeconds", "stopReason", "trackStart", "trackEnd",
    "stopPositionSeconds", "minutesUntouchedBeforeStop", "note", "fatigueScore",
    # The scale of fatigueScore: 5 since the 0–5 question (2026-10-06); absent = 1–10.
    "fatigueScale",
)

# POST /cardio files zone-alarm's sessions in their own folder with their own whitelist —
# the sleep extraction reads every session in an audio day file, so a cardio row landing
# there would be read as a play block and corrupt the night.
_cardio_env = os.environ.get("AUDIO_TIMER_CARDIO_DIR")
CARDIO_ROOT = Path(_cardio_env).expanduser() if _cardio_env else ROOT.parent / "cardio-sessions"
CARDIO_FIELDS = (
    # "activity": "walk" (Brisk walk, one plain session) or "run" (the parts) — 2026-09-25.
    "id", "activity", "started", "ended", "localDay", "minBpm", "maxBpm",
    "inRangeSeconds", "parts", "peakBpm",
    # Everything a row of the Body asset's exercise-log.csv needs (2026-09-09):
    # durationSeconds -> total_min · bands -> light/mod/vig/over90_min · partsDetail ->
    # the mN (toMax) and rN (recovery) pairs · hrmax/resting -> the reserve the bands are
    # a percentage of · rpe and note -> their own columns. durationSeconds was missing
    # before this, so the total was being stripped on the way in.
    "durationSeconds", "bands", "partsDetail", "hrmax", "resting", "rpe", "note",
    # The two ends of the run that are not numbered parts: part 0, from the start tap to the
    # range low, and the cool down after the button. No exercise-log column reads them yet.
    "warmupSeconds", "cooldownSeconds",
    # The rest of the run's record (2026-09-19): the band under the four (<30 % of reserve)
    # and the alert delay, the one setting of the run that was not being kept.
    "veryLightSeconds", "alertDelaySeconds",
    # The run's speed (2026-10-01): average km/h over every climb (m) and every rest (r),
    # from the GPS, and the seconds of GPS each average covers.
    "reachKmh", "restKmh", "reachGpsSeconds", "restGpsSeconds",
    # A brisk walk's speed (2026-10-01): one average km/h over the whole walk.
    "walkKmh", "walkGpsSeconds",
)


# POST /fatigue files the fatigue checks (strap test, PVT, fatigue question) the same way,
# and for the same reason: a row of theirs in an audio day file would be read as part of a
# night. The body carries them under "checks", not "sessions", on purpose — a receiver that
# predates this route answers 400 to a body without "sessions" instead of filing them as
# nights. One row per check run; `anchor` + `offsetMin` say when in the day it sits, and
# `column` is that same fact as the suffix a results column is named with ("+5min",
# "-1h sleep"; "end of day" for anchor "day", the symptoms asked with the midnight anxiety
# check): what was tracked comes from `steps` (throat: score · strap: hr, rmssd · pvt · question:
# score · symptoms: headache, dryEyes, tiredPainfulEyes, an absent key being unanswered; the
# first ones, 2026-12-28, carry eyePain and tiredEyes instead of that last key),
# so a column is "<what> <column>" — e.g. "HRV +5min", "Fatigue -1h sleep". Rows
# with `test` true are runs of the Test button and belong in no column.
_fatigue_env = os.environ.get("AUDIO_TIMER_FATIGUE_DIR")
FATIGUE_ROOT = Path(_fatigue_env).expanduser() if _fatigue_env else ROOT.parent / "fatigue-checks"
FATIGUE_FIELDS = (
    "id", "started", "ended", "localDay", "checkId", "label", "anchor", "offsetMin",
    "column", "test", "dueAt", "steps",
)


# POST /anxiety files the daily anxiety check (2026-12-27), body key "checks" like /fatigue,
# in a folder of its own beside fatigue-checks/. One row per day — the id is "anxiety-" +
# localDay, the day the check belongs to (the date 12 h before its ring: the midnight ring
# that closes the 27th is the 27th's). `status` says what became of the ring, so a ring
# nobody answered is not a blank: "answered" (then `level` 0–3 — tense or worried: not at
# all / a little / quite a bit / a lot — and, above 0, `links`: what it was tied to, each
# {kind: event|call|other, title, at, when: past|upcoming}), "skipped" (opened, Skip
# tapped), "unanswered" (rang, nothing tapped — staged by the phone the moment it rings and
# replaced by the answer if one comes) or "missed" (its hour passed without a ring: phone
# off, or the alarm swallowed). `gad7` rides the check it was asked with: {status, answers
# (seven 0–3), total 0–21}. Event titles and callers' names are in `links`: this folder is
# as private as the rest. Rows with `test` true belong in no column.
_anxiety_env = os.environ.get("AUDIO_TIMER_ANXIETY_DIR")
ANXIETY_ROOT = Path(_anxiety_env).expanduser() if _anxiety_env else ROOT.parent / "anxiety-checks"
ANXIETY_FIELDS = (
    "id", "started", "ended", "localDay", "dueAt", "status", "level", "levelLabel",
    "links", "linksStatus", "gad7", "test",
)
ANXIETY_NO_ANSWER = ("unanswered", "missed")


# POST /night files the tracked nights — heart rate, HRV and sleeping position, one epoch a
# minute from the switch to night mode to the wake-up — in a folder of their own, under the
# body key "nights" (same reasons as /fatigue). `localDay` is the evening the night began.
# An epoch: t (ms, start of the minute), hr (mean bpm), rmssd (ms, over that minute's
# beat-to-beat intervals; absent under 20 of them), rr / drop (intervals kept / left out),
# pos (the position held longest: back, stomach, left, right, upright, headdown, between,
# moving), sec (seconds per position), mov (seconds moving); {"t":…, "off":true} is a minute
# the strap said nothing in.
_night_env = os.environ.get("AUDIO_TIMER_NIGHT_DIR")
NIGHT_ROOT = Path(_night_env).expanduser() if _night_env else ROOT.parent / "night-tracking"
NIGHT_FIELDS = ("id", "started", "ended", "localDay", "summary", "epochs")

# POST /events files the day screen's own events — the issues and habits made on the phone
# (headache, stretching, …), one row per tap — under the body key "events", in a folder of
# their own (2026-10-04; until then they never left the phone). `eventId` is the button, `name`
# its label when tapped, `cat` "issue" or "habit", `at` the tap. The pictures stay on the phone;
# `photos` is how many there are. The morning walk and melatonin are not here: they already
# ride the night log as zero-length marker rows.
_events_env = os.environ.get("AUDIO_TIMER_EVENTS_DIR")
EVENTS_ROOT = Path(_events_env).expanduser() if _events_env else ROOT.parent / "day-events"
EVENTS_FIELDS = ("id", "started", "localDay", "eventId", "name", "cat", "note", "photos")

# A fatigue check's results belong in the daily record (daily.csv, beside the day-file
# folders) as soon as they arrive, not at the next 16:00 sync (Maxime, 2026-09-25): after
# storing checks the receiver re-runs the diary, which makes the column of any check it
# has not seen before. The diary is derived and idempotent, so a failed run loses nothing.
DIARY = Path(__file__).resolve().parents[2] / "scripts" / "sleep-diary.py"   # apps/receiver/ → repo root


def refresh_diary() -> None:
    try:
        subprocess.run([sys.executable, str(DIARY), str(ROOT), str(ROOT.parent)],
                       capture_output=True, timeout=120, check=True)
    except (OSError, subprocess.SubprocessError) as e:
        print(f"! daily.csv not refreshed: {e}", file=sys.stderr, flush=True)


# The anxiety checks also feed the Body asset's own anxiety log, a hand-and-app file the fill
# tool only ever adds to (a row written by hand always wins). Same reasoning as the diary:
# the day's line should be there when the check is answered, not at the next 16:00 sync.
ANXIETY_LOG_FILL = Path(__file__).resolve().parents[2] / "scripts" / "anxiety-log-fill.py"


def refresh_anxiety_log() -> None:
    try:
        subprocess.run([sys.executable, str(ANXIETY_LOG_FILL), str(ANXIETY_ROOT),
                        str(ROOT.parent / "anxiety-log.csv"), "--write"],
                       capture_output=True, timeout=60, check=True)
    except (OSError, subprocess.SubprocessError) as e:
        print(f"! anxiety-log.csv not filled: {e}", file=sys.stderr, flush=True)

# POST /phone files the phone's screen sessions (body key "screens") in one CSV, one row per
# session: when the screen came on, when it went off, how long, to the second, and whether it
# was unlocked or only glanced at. A session across midnight comes as two rows, so a date's
# rows add up to its screen time. The phone sends every session Android's log still holds on
# every run, so this is an upsert on (start, end): a re-send changes nothing, and rows older
# than the phone's log stay.
_phone_env = os.environ.get("AUDIO_TIMER_PHONE_CSV")
PHONE_CSV = Path(_phone_env).expanduser() if _phone_env else ROOT.parent / "phone-time.csv"
PHONE_COLUMNS = ("date", "start", "end", "duration_s", "unlocked")


def store_phone(screens: list, path: Path = None) -> list:
    """Merge the sessions into the CSV and return the keys ("start/end") now on disk."""
    path = PHONE_CSV if path is None else path
    rows = {}
    try:
        with path.open(encoding="utf-8", newline="") as f:
            for r in csv.DictReader(f):
                if r.get("start") and r.get("end"):
                    rows[(r["start"], r["end"])] = {k: r.get(k, "") for k in PHONE_COLUMNS}
    except FileNotFoundError:
        pass
    accepted = []
    for s in screens:
        if not isinstance(s, dict):
            continue
        start, end = s.get("start"), s.get("end")
        if not (isinstance(start, str) and isinstance(end, str) and len(start) == 19 and len(end) == 19):
            continue
        try:
            secs = int(s.get("seconds"))
        except (TypeError, ValueError):
            continue
        rows[(start, end)] = {
            "date": str(s.get("date") or start[:10]),
            "start": start, "end": end, "duration_s": str(secs),
            "unlocked": "yes" if s.get("unlocked") else "no",
        }
        accepted.append(f"{start}/{end}")

    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=str(path.parent), prefix=".tmp-")
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as f:
            w = csv.DictWriter(f, fieldnames=PHONE_COLUMNS)
            w.writeheader()
            for k in sorted(rows):
                w.writerow(rows[k])
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    except BaseException:
        os.unlink(tmp)
        raise
    return accepted


def day_key(session: dict) -> str:
    """Which day file a night belongs in.

    The phone decides this, not the server. A run that starts at 23:40 belongs to that
    evening, and one that starts at 00:30 to the new date — which is a statement about the
    phone's timezone, not this machine's. `started` is UTC, so deriving the date here would
    file those two under the wrong day whenever the server sits in a different zone, and
    disagree with what the GitHub sync already wrote. Fall back to the server's own local
    date only for a row from a build that predates `localDay`.
    """
    day = session.get("localDay")
    if isinstance(day, str) and len(day) == 10:
        return day
    try:
        d = datetime.fromisoformat(str(session.get("started", "")).replace("Z", "+00:00"))
    except ValueError:
        return "undated"
    return d.astimezone().strftime("%Y-%m-%d")


def load(path: Path) -> dict:
    try:
        with path.open(encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def write_atomic(path: Path, payload: dict) -> None:
    """Rename over the old file, so a crash mid-write never leaves a truncated day."""
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=str(path.parent), prefix=".tmp-")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(payload, f, indent=1, ensure_ascii=False)
            f.write("\n")
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    except BaseException:
        os.unlink(tmp)
        raise


def store(device: str, sessions: list, root: Path = None, fields: tuple = None,
          app: str = "audio-timer") -> list:
    """Upsert every session, and return the ids that are now on disk.

    Grouped by day so one request costs one write per day it touches, and so a day that a
    later run reopens is rewritten in place instead of gaining a second row.
    """
    root = ROOT if root is None else root
    fields = FIELDS if fields is None else fields
    by_day = {}
    for s in sessions:
        if not isinstance(s, dict):
            continue
        sid = s.get("id")
        if not isinstance(sid, str) or not sid:
            continue
        by_day.setdefault(day_key(s), []).append(s)

    accepted = []
    for day, rows in by_day.items():
        path = root / f"{day}.json"
        prev = load(path)
        merged = {
            r["id"]: r
            for r in prev.get("sessions", [])
            if isinstance(r, dict) and isinstance(r.get("id"), str)
        }
        for s in rows:
            kept = {k: s[k] for k in fields if k in s}
            kept["device"] = device
            merged[s["id"]] = kept
        payload = {
            "app": app,
            "date": day,
            "sessions": sorted(merged.values(), key=lambda r: str(r.get("started", ""))),
        }
        # Only claim the ids in a day that actually got written. A day that fails leaves its
        # sessions unacknowledged, and the phone keeps them and sends them again.
        try:
            write_atomic(path, payload)
        except OSError as e:
            print(f"! could not write {path}: {e}", file=sys.stderr, flush=True)
            continue
        accepted.extend(r["id"] for r in rows)
    return accepted


def store_anxiety(device: str, checks: list) -> list:
    """Upsert the day's check — except that "rang, no answer" never replaces an answer.

    The phone sends the unanswered row first and the answer over it, same id; a retry or a
    late "missed" arriving after the answer is acknowledged (so the phone drops it) and not
    written."""
    keep, settled = [], []
    for s in checks:
        if not isinstance(s, dict) or not isinstance(s.get("id"), str) or not s.get("id"):
            continue
        if s.get("status") in ANXIETY_NO_ANSWER:
            prev = next((r for r in load(ANXIETY_ROOT / f"{day_key(s)}.json").get("sessions", [])
                         if isinstance(r, dict) and r.get("id") == s["id"]), None)
            if prev and prev.get("status") not in ANXIETY_NO_ANSWER:
                settled.append(s["id"])
                continue
        keep.append(s)
    return store(device, keep, ANXIETY_ROOT, ANXIETY_FIELDS, "anxiety-checks") + settled


class Handler(BaseHTTPRequestHandler):
    server_version = "audio-timer-receiver"

    def cors(self) -> None:
        """The APK uploads from native code and never sees this, but the app also runs as an
        ordinary web page, and there the upload is a cross-origin fetch that the browser
        blocks outright without these. Allowing any origin is not a hole: there is no cookie
        or session to ride on, only the bearer token, which a hostile page does not have.
        Narrow it with AUDIO_TIMER_ORIGIN if you serve the app from one known address."""
        self.send_header("Access-Control-Allow-Origin", ORIGIN)
        self.send_header("Vary", "Origin")

    def reply(self, code: int, payload: dict) -> None:
        body = json.dumps(payload).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.cors()
        self.end_headers()
        self.wfile.write(body)

    def do_OPTIONS(self) -> None:  # noqa: N802
        # An Authorization header plus a JSON content type means the browser always asks first.
        self.send_response(204)
        self.cors()
        self.send_header("Access-Control-Allow-Methods", "POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Authorization, Content-Type")
        self.send_header("Access-Control-Max-Age", "86400")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_POST(self) -> None:  # noqa: N802 — BaseHTTPRequestHandler's naming
        # compare_digest, not ==, so a wrong token cannot be found one character at a time.
        sent = self.headers.get("Authorization", "")
        sent = sent[7:] if sent.startswith("Bearer ") else ""
        if not TOKEN or not hmac.compare_digest(sent, TOKEN):
            return self.reply(401, {"error": "bad token"})

        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return self.reply(400, {"error": "bad length"})
        if length <= 0 or length > MAX_BODY:
            return self.reply(413, {"error": "body too large"})

        try:
            body = json.loads(self.rfile.read(length).decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            return self.reply(400, {"error": "bad json"})

        route = self.path.rstrip("/")
        fatigue, night, phone = route == "/fatigue", route == "/night", route == "/phone"
        events, anxiety = route == "/events", route == "/anxiety"
        key = ("checks" if fatigue or anxiety else "nights" if night else "screens" if phone
               else "events" if events else "sessions")
        sessions = body.get(key)
        if not isinstance(sessions, list):
            return self.reply(400, {"error": "no " + key})

        device = body.get("device")
        device = device if isinstance(device, str) else ""

        cardio = route == "/cardio"
        try:
            accepted = (store_phone(sessions) if phone
                        else store(device, sessions, FATIGUE_ROOT, FATIGUE_FIELDS, "fatigue-checks") if fatigue
                        else store_anxiety(device, sessions) if anxiety
                        else store(device, sessions, NIGHT_ROOT, NIGHT_FIELDS, "night-tracking") if night
                        else store(device, sessions, EVENTS_ROOT, EVENTS_FIELDS, "day-events") if events
                        else store(device, sessions, CARDIO_ROOT, CARDIO_FIELDS, "zone-alarm") if cardio
                        else store(device, sessions))
        except Exception as e:  # noqa: BLE001 — a 5xx is what keeps the night on the phone
            print(f"! {e}", file=sys.stderr, flush=True)
            return self.reply(500, {"error": "could not store"})

        print(f"{datetime.now(timezone.utc):%Y-%m-%dT%H:%M:%SZ} "
              f"{len(accepted)}/{len(sessions)} stored"
              f"{' (fatigue)' if fatigue else ' (anxiety)' if anxiety else ' (night)' if night else ' (phone)' if phone else ' (events)' if events else ' (cardio)' if cardio else ''}", flush=True)
        self.reply(200, {"accepted": accepted})
        if (fatigue or anxiety) and accepted:
            refresh_diary()
        if anxiety and accepted:
            refresh_anxiety_log()

    def log_message(self, *args) -> None:
        pass                                    # the line above is the only log worth having


if __name__ == "__main__":
    if not TOKEN:
        sys.exit("AUDIO_TIMER_TOKEN is not set — refusing to accept anything without it")
    ROOT.mkdir(parents=True, exist_ok=True)
    print(f"audio-timer receiver on http://{HOST}:{PORT} → {ROOT}", flush=True)
    ThreadingHTTPServer((HOST, PORT), Handler).serve_forever()
