#!/usr/bin/env python3
"""Fill the Body asset's anxiety log from the phone's daily anxiety checks.

    ~/Documents/Body/sources/self-monitoring/anxiety-checks/YYYY-MM-DD.json   (POST /anxiety)
        ->  ~/Documents/Body/sources/self-monitoring/anxiety-log.csv

    python3 scripts/anxiety-log-fill.py                    # show what would be written
    python3 scripts/anxiety-log-fill.py --write            # write it
    python3 scripts/anxiety-log-fill.py <checks-dir> <log.csv> [--write]

The log is not derived: it is Maxime's file, and a line he writes by hand must survive. So,
like exercise-log-fill.py, this only adds the days the file lacks and rewrites the rows it
wrote itself (their note starts with the marker below) — a hand-written row always wins.

It writes into the header the file HAS and never changes it. The header as of 2026-12-27:

    date,anxiety_0to10,woke_anxious,peak_trigger,note

  date           the day the check belongs to.
  anxiety_0to10  left blank: the check asks 0–3 (not at all / a little / quite a bit /
                 a lot — Maxime, 2026-12-27: ten levels are more than he can tell apart),
                 and a 0–3 answer is not converted into a 0–10 one.
  woke_anxious   left blank: the check does not ask it.
  peak_trigger   what the tension was tied to, as ticked on the check's second screen.
  note           the marker, then the 0–3 answer in words, and the GAD-7 total when the
                 check carried one — e.g. "app: a little (1/3); GAD-7 9/21". A ring nobody
                 answered is a row too: "app: rang, no answer".

If the header gains any of these columns, they are filled and the note says less:
anxiety_0to3 (the number), gad7 (the total), check (answered / skipped / unanswered /
missed). Test-button rows are never written.
"""

import csv
import json
import os
import re
import sys
import tempfile
from pathlib import Path

args = [a for a in sys.argv[1:] if not a.startswith("--")]
WRITE = "--write" in sys.argv[1:]
BASE = Path("~/Documents/Body/sources/self-monitoring").expanduser()
CHECKS_DIR = Path(args[0]).expanduser() if args else BASE / "anxiety-checks"
CSV_PATH = Path(args[1]).expanduser() if len(args) > 1 else BASE / "anxiety-log.csv"

MARKER = "app:"                      # a row this tool wrote; anything else is a human's
NO_ANSWER = {"unanswered": "rang, no answer", "missed": "did not ring (phone off, or the alarm was swallowed)",
             "skipped": "opened, skipped"}


def load_checks():
    """{day: row} for every real (non-test) check."""
    days = {}
    for f in sorted(CHECKS_DIR.glob("*.json")):
        if not re.fullmatch(r"\d{4}-\d{2}-\d{2}\.json", f.name):
            continue
        try:
            rows = json.loads(f.read_text()).get("sessions", [])
        except (OSError, ValueError, AttributeError):
            continue
        for r in rows:
            if isinstance(r, dict) and r.get("localDay") and r.get("status") and not r.get("test"):
                days[r["localDay"]] = r
    return days


def links(r):
    out = []
    for l in r.get("links") or []:
        if isinstance(l, dict) and l.get("title"):
            out.append(f"{l.get('kind') or 'other'}: {l['title']}" + (f" ({l['when']})" if l.get("when") else ""))
    return "; ".join(out)


def row_for(day, r, header):
    answered = r.get("status") == "answered" and isinstance(r.get("level"), int)
    g = r.get("gad7") if isinstance(r.get("gad7"), dict) else {}
    gad = g.get("total") if g.get("status") == "done" and isinstance(g.get("total"), int) else None
    notes = []
    if answered:
        if "anxiety_0to3" not in header:
            notes.append(f"{r.get('levelLabel') or 'level'} ({r['level']}/3)")
    else:
        notes.append(NO_ANSWER.get(r["status"], r["status"]))
    if gad is not None and "gad7" not in header:
        notes.append(f"GAD-7 {gad}/21")
    return {
        "date": day,
        "anxiety_0to3": r["level"] if answered else "",
        "gad7": "" if gad is None else gad,
        "check": r["status"],
        "peak_trigger": links(r) if answered else "",
        "note": (MARKER + " " + "; ".join(notes)).strip(),
    }


def main():
    if not CSV_PATH.exists():
        sys.exit(f"no anxiety log at {CSV_PATH}")
    with CSV_PATH.open(newline="", encoding="utf-8") as f:
        reader = csv.DictReader(f)
        existing = list(reader)
        header = reader.fieldnames or []
    if "date" not in header or "note" not in header:
        sys.exit(f"{CSV_PATH} has no date/note column — its header changed; nothing written")
    by_date = {r["date"]: r for r in existing}

    added = updated = kept = 0
    for day, r in load_checks().items():
        fresh = row_for(day, r, header)
        old = by_date.get(day)
        if old is None:
            by_date[day] = fresh
            added += 1
        elif (old.get("note") or "").startswith(MARKER):
            if {c: str(fresh.get(c, "")) for c in header} != {c: old.get(c) or "" for c in header}:
                by_date[day] = fresh
                updated += 1
        else:
            kept += 1                          # a human wrote this row; it wins

    print(f"anxiety-log — {added} to add, {updated} to update, {kept} left to their author → {CSV_PATH}")
    if not WRITE:
        for d in sorted(by_date):
            if by_date[d] not in existing:
                print("  " + ",".join(str(by_date[d].get(c, "")) for c in header))
        print("Nothing written. Re-run with --write.")
        return
    if not (added or updated):
        return
    fd, tmp = tempfile.mkstemp(dir=str(CSV_PATH.parent), prefix=".tmp-")
    try:
        with os.fdopen(fd, "w", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=header, extrasaction="ignore")
            w.writeheader()
            for d in sorted(by_date):
                w.writerow({c: by_date[d].get(c, "") for c in header})
        os.replace(tmp, CSV_PATH)
    except BaseException:
        os.unlink(tmp)
        raise


if __name__ == "__main__":
    main()
