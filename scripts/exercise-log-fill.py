#!/usr/bin/env python3
"""Fill sources/self-monitoring/exercise-log.csv from the cardio sessions the phone uploaded.

Unlike daily.csv, this file is NOT derived: it holds hand-written rows (a session
logged from memory, a row recovered from a screenshot, a day whose data was lost)
alongside the ones zone-alarm syncs. Rewriting it wholesale would destroy those, so
this tool only ever:

  * ADDS a row for a date the file does not have, and
  * UPDATES a row it wrote itself — recognised by the [zone-alarm sync] marker its
    note carries. Any row without that marker is a human's and is left untouched,
    so a screenshot row is never overwritten by a thinner synced one.

Re-running is therefore idempotent and safe at any time.

One line per day is the file's rule. A day holding more than one session gets the
sums (total, bands) with the highest peak and the earliest start, and its per-part
columns stay blank — two sessions' parts cannot be merged into one numbering
without inventing something. Blank always means not measured, never zero.

The part times before 2026-12-01 are left blank (REAL_FROM). Up to then a part switched
on the first second past a limit, and the high's two short beeps were easy to miss under
a podcast: a missed one kept the climb going, so a reach or a rest could be minutes off
(a 5:20 "reach" on 2026-11-30). The build of 2026-12-01 switches only after the rate has
held past the limit for the alert delay and rings for 10 s. So m1..r6, m_min, r_min,
m_kmh and r_kmh stay as columns but are filled only from then on. What stays true before
it: the number of parts (`parts` — how many times the running restarted), the time in
the parts (`total_run`, from the first reach of the range low to the last return to it),
the warm-up and the cool down. The cardio-sessions JSON still holds partsDetail as uploaded.

Usage: exercise-log-fill.py <exercise-log.csv> [cardio-sessions-dir]
"""

import csv
import json
import os
import re
import sys
from datetime import datetime
from pathlib import Path

MARKER = "[zone-alarm sync]"
ACTIVITY = {"walk": "brisk walk", "run": "run"}
REAL_FROM = "2026-12-01"          # the first day whose part times are measured right (see above)
# What the session was first (brisk walk or run), then the run's whole record: when it started and ended, the settings it ran under (range low
# and high, alert delay, max and resting bpm), the time in each band from very light (<30 %
# of reserve) up, the warm-up, each part's reach (mN) and rest (rN), and the cool down.
# m_min / r_min: the whole session's time reaching the max and resting, summed over its parts;
# total_run: the two together, the time spent in the parts (blank unless both are known).
# m_kmh / r_kmh: the average speed over every climb and every rest, from the phone's GPS
# (2026-10-01) — a day with two runs weighs each by the seconds of GPS behind it.
# walk_kmh: a brisk walk's average speed over the whole walk, weighed the same way.
COLUMNS = ["activity", "date", "peak", "max_set", "start", "end", "low_set", "alert_s", "max_bpm",
           "rest_bpm", "total_min", "m_min", "r_min", "total_run", "parts", "m_kmh", "r_kmh", "walk_kmh", "vlight_min", "light_min", "mod_min", "vig_min",
           "over90_min", "warmup"] + \
          [f"{k}{i}" for i in range(1, 7) for k in ("m", "r")] + ["cooldown", "rpe", "note"]
# A run has as many parts as Maxime decides — 5, often 6 to 8, sometimes more (2026-12-01).
# The file always has the mN/rN pairs up to MIN_PART_COLS, and gains the next pairs the
# first time a run has more parts; a pair once in the file stays there.
MIN_PART_COLS = 8


def columns(n):
    """COLUMNS with the mN/rN pairs running to part n (never fewer than six)."""
    at = COLUMNS.index("cooldown")
    pairs = [f"{k}{i}" for i in range(1, max(n, 6) + 1) for k in ("m", "r")]
    return [c for c in COLUMNS[:at] if not re.fullmatch(r"[mr]\d+", c)] + pairs + COLUMNS[at:]


def part_cols(header):
    """The highest part number among the file's mN/rN columns."""
    nums = [int(m.group(1)) for c in header for m in [re.fullmatch(r"[mr](\d+)", c)] if m]
    return max(nums, default=0)

if len(sys.argv) < 2:
    sys.exit("usage: exercise-log-fill.py <exercise-log.csv> [cardio-sessions-dir]")
CSV_PATH = Path(sys.argv[1]).expanduser()
_env = os.environ.get("AUDIO_TIMER_CARDIO_DIR")
CARDIO = (Path(sys.argv[2]).expanduser() if len(sys.argv) > 2
          else Path(_env).expanduser() if _env
          else CSV_PATH.parent / "cardio-sessions")


def local(ts):
    return datetime.fromisoformat(str(ts).replace("Z", "+00:00")).astimezone()


def mmss(seconds):
    if seconds is None:
        return ""
    seconds = int(round(seconds))
    return f"{seconds // 60}:{seconds % 60:02d}"


def minutes(seconds):
    return "" if seconds is None else round(seconds / 60, 1)


def load_sessions():
    """Every finished session the receiver has filed, grouped by its local day."""
    days = {}
    for f in sorted(CARDIO.glob("*.json")) if CARDIO.is_dir() else []:
        try:
            data = json.loads(f.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        for s in data.get("sessions", []):
            if not isinstance(s, dict) or not s.get("started") or not s.get("ended"):
                continue                      # a session still running is not a row yet
            try:
                start = local(s["started"])
            except ValueError:
                continue
            day = s.get("localDay") or start.strftime("%Y-%m-%d")
            days.setdefault(day, []).append((start, s))
    return {d: sorted(v, key=lambda x: x[0]) for d, v in days.items()}


def row_for(day, sessions):
    starts = [st for st, _ in sessions]
    ss = [s for _, s in sessions]
    one = ss[0] if len(ss) == 1 else None

    def total(field):
        vals = [s.get(field) for s in ss if isinstance(s.get(field), (int, float))]
        return sum(vals) if vals else None

    bands = [None] * 4
    have = [s.get("bands") for s in ss if isinstance(s.get("bands"), list) and len(s["bands"]) == 4]
    if have:
        bands = [sum(b[i] for b in have) for i in range(4)]

    peaks = [s.get("peakBpm") for s in ss if isinstance(s.get("peakBpm"), (int, float))]
    lows = [s.get("minBpm") for s in ss if isinstance(s.get("minBpm"), (int, float))]
    highs = [s.get("maxBpm") for s in ss if isinstance(s.get("maxBpm"), (int, float))]

    row = {c: "" for c in COLUMNS}
    row["date"] = day
    # A peak of 0 is a session the strap never reached: not measured, so blank.
    row["peak"] = max(peaks) if peaks and max(peaks) > 0 else ""
    row["max_set"] = max(highs) if highs else ""
    row["low_set"] = min(lows) if lows else ""
    row["start"] = min(starts).strftime("%H:%M")
    ends = []
    for s in ss:
        try:
            ends.append(local(s["ended"]))
        except (KeyError, ValueError):
            pass
    row["end"] = max(ends).strftime("%H:%M") if ends else ""
    # Settings: only when the day's sessions agree — two values cannot share a cell.
    for key, field in (("alert_s", "alertDelaySeconds"), ("max_bpm", "hrmax"), ("rest_bpm", "resting")):
        vals = {s.get(field) for s in ss if isinstance(s.get(field), (int, float))}
        row[key] = vals.pop() if len(vals) == 1 else ""
    row["total_min"] = minutes(total("durationSeconds"))
    row["vlight_min"] = minutes(total("veryLightSeconds"))
    for i, key in enumerate(("light_min", "mod_min", "vig_min", "over90_min")):
        row[key] = minutes(bands[i])

    # Per-part columns only when the day is a single session — see the module docstring.
    real = day >= REAL_FROM
    if one:
        row["warmup"] = mmss(one.get("warmupSeconds"))
        row["cooldown"] = mmss(one.get("cooldownSeconds"))
    # How many times the running restarted: a run's parts, summed over the day's sessions.
    counts = [s["parts"] for s in ss if isinstance(s.get("parts"), int) and s["parts"] > 0]
    row["parts"] = sum(counts) if counts else ""
    if real and one and isinstance(one.get("partsDetail"), list):
        for i, p in enumerate(one["partsDetail"], start=1):
            if isinstance(p, dict):
                row[f"m{i}"] = mmss(p.get("toMax"))
                row[f"r{i}"] = mmss(p.get("recovery"))

    # Every part of every session; a session from a build
    # that did not record its parts adds nothing, and a day none of whose did stays blank.
    parts = [p for s in ss if isinstance(s.get("partsDetail"), list)
             for p in s["partsDetail"] if isinstance(p, dict)]
    if parts:
        sums = {}
        for key, field in (("m_min", "toMax"), ("r_min", "recovery")):
            vals = [p[field] for p in parts if isinstance(p.get(field), (int, float))]
            sums[key] = minutes(sum(vals)) if vals else ""
            if real:
                row[key] = sums[key]
        # The two halves together are the time in the parts — true even when where one half
        # ends and the other starts was not (before REAL_FROM).
        if sums["m_min"] != "" and sums["r_min"] != "":
            row["total_run"] = round(sums["m_min"] + sums["r_min"], 1)

    speeds = (("m_kmh", "reachKmh", "reachGpsSeconds"), ("r_kmh", "restKmh", "restGpsSeconds"),
              ("walk_kmh", "walkKmh", "walkGpsSeconds"))
    for key, kmh, secs in speeds if real else speeds[2:]:
        got = [(s[kmh], s.get(secs) or 0) for s in ss if isinstance(s.get(kmh), (int, float))]
        weight = sum(w for _, w in got)
        if got:
            row[key] = round(sum(v * w for v, w in got) / weight if weight else got[0][0], 1)

    notes = []
    if len(ss) > 1:
        notes.append(f"{len(ss)} sessions this day — totals summed, per-part columns left blank")
    # Brisk walk or run: the app asks since 2026-09-26. A session from before carries no
    # answer, and a day holding one stays blank rather than guessed.
    kinds = [ACTIVITY.get(s.get("activity")) for s in ss]
    if all(kinds):
        row["activity"] = " + ".join(k for k in ("brisk walk", "run") if k in kinds)
    for s in ss:
        if s.get("note"):
            notes.append(str(s["note"]))
    rpes = [s.get("rpe") for s in ss if isinstance(s.get("rpe"), (int, float))]
    row["rpe"] = rpes[0] if rpes else ""
    notes.append(MARKER)
    row["note"] = "; ".join(notes)
    return row


def seconds_of(mmss_text):
    m = re.fullmatch(r"(\d+):(\d{2})", (mmss_text or "").strip())
    return int(m.group(1)) * 60 + int(m.group(2)) if m else None


def sum_parts(row):
    """A hand-written row's m_min / r_min, from its mN / rN cells when it has any."""
    for key, k in (("m_min", "m"), ("r_min", "r")):
        if str(row.get(key) or "").strip():
            continue
        vals = [v for v in (seconds_of(row.get(f"{k}{i}")) for i in range(1, part_cols(row) + 1))
                if v is not None]
        row[key] = minutes(sum(vals)) if vals else ""


def total_run(row):
    """A hand-written row's total_run, from its m_min and r_min — only when it has none:
    a synced row before REAL_FROM keeps its total with both halves blank."""
    if str(row.get("total_run") or "").strip():
        return
    m, r = str(row.get("m_min") or "").strip(), str(row.get("r_min") or "").strip()
    try:
        row["total_run"] = round(float(m) + float(r), 1) if m and r else ""
    except ValueError:
        row["total_run"] = ""


def main():
    if not CSV_PATH.exists():
        sys.exit(f"no exercise log at {CSV_PATH}")
    with CSV_PATH.open(newline="") as f:
        reader = csv.DictReader(f)
        existing = list(reader)
        header = reader.fieldnames or []
    by_date = {r["date"]: r for r in existing}
    sessions_by_day = load_sessions()
    # As many mN/rN pairs as the longest run asks for (see MIN_PART_COLS).
    longest = max((len(s["partsDetail"]) for v in sessions_by_day.values() for _, s in v
                   if isinstance(s.get("partsDetail"), list)), default=0)
    global COLUMNS
    COLUMNS = columns(max(MIN_PART_COLS, longest, part_cols(header)))
    # The file's own column order wins (Maxime reorders it in vd, 2026-09-30); a column this
    # tool knows and the file lacks is added at the end.
    fields = list(header)
    for n, c in enumerate(COLUMNS):
        if c not in fields:            # beside the column it follows in COLUMNS, if the file has it
            prev = COLUMNS[n - 1] if n else None
            fields.insert(fields.index(prev) + 1 if prev in fields else len(fields), c)

    added = updated = kept = 0
    for day, sessions in sessions_by_day.items():
        fresh = row_for(day, sessions)
        old = by_date.get(day)
        if old is None:
            by_date[day] = fresh
            added += 1
        elif MARKER in (old.get("note") or ""):
            by_date[day] = fresh
            updated += 1
        else:
            kept += 1                          # a human wrote this row; it wins

    rows = sorted(by_date.values(), key=lambda r: r["date"], reverse=True)
    for r in rows:
        sum_parts(r)
        total_run(r)
    with CSV_PATH.open("w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=fields, extrasaction="ignore")
        w.writeheader()
        for r in rows:
            w.writerow({c: r.get(c, "") for c in fields})
    print(f"exercise-log — {added} added, {updated} updated, {kept} left to their author "
          f"→ {CSV_PATH}")


if __name__ == "__main__":
    main()
