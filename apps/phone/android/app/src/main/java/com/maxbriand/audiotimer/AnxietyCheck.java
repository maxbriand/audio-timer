package com.maxbriand.audiotimer;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/*
 * The daily anxiety check (⚙ → Day; Maxime, 2026-12-27) — one ring a day at a set hour,
 * 00:00 by default, the end of his work day.
 *
 * It asks ONE question about the whole day — tense or worried: not at all / a little / quite
 * a bit / a lot (0–3; he does not tell ten levels apart, so no 0–10). Anything but "not at
 * all" is followed by "what was it linked to?": the day's and tomorrow's calendar events,
 * the day's calls, or a line of his own. On Sundays the same check goes on to the GAD-7,
 * which is a questionnaire about the last two weeks, not a daily question.
 *
 * Unlike a fatigue check it hangs on the clock, not on a wake-up or a bedtime, so it is
 * armed like the melatonin reminder: every ring arms the next day's.
 *
 * Every ring leaves a row, answered or not. A fatigue check that rang and was ignored left
 * nothing, and "ignored" could not be told from "never rang" (control of 2026-12-27). Here
 * the receiver stages the day's row as "unanswered" the moment it rings; the answer, when it
 * comes, replaces it — same id, in the outbox and on the server. A ring that never happened
 * (phone off, or the system swallowing the alarm) is staged as "missed" the next time the
 * app or the phone starts.
 *
 * The day a check belongs to is the date 12 hours before its ring — the diary's rule for
 * nights: the midnight ring that closes the 27th is the 27th's.
 *
 * Nothing here passes through the page: the rows go straight to the upload outbox, route
 * "anxiety". A run of the Test button is the same ring and the same screens, and is staged
 * nowhere.
 */
final class AnxietyCheck {
  private static final String PREFS = "anxietycheck";
  private static final String KEY_ON = "on";
  private static final String KEY_TIME = "time";          // "HH:MM"
  private static final String KEY_NEXT = "nextAt";        // epoch ms of the armed ring
  private static final String KEY_SHOWN = "shownAt";      // the due time of the last ring shown
  private static final String KEY_GAD_DAY = "gadDay";     // the last day a GAD-7 was answered or skipped
  private static final String KEY_LAST = "last";          // the last real row, for ⚙'s status line
  static final String TIME_DEFAULT = "00:00";
  private static final int REQ_RING = 30, REQ_SHOW = 31, REQ_TEST = 32, REQ_TEST_SHOW = 33;
  private static final long LATE_MS = 30 * 60000L;        // a ring missed by less still rings
  static final long TEST_DELAY_MS = 5000;
  /* The "unanswered" row waits this long before it is sent, so the answer that usually
     follows within the minute goes alone. */
  static final long UNANSWERED_HOLD_MS = 60 * 60000L;

  private AnxietyCheck(){}

  private static SharedPreferences prefs(Context c){
    return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  static boolean on(Context c){ return prefs(c).getBoolean(KEY_ON, false); }
  static String time(Context c){ return prefs(c).getString(KEY_TIME, TIME_DEFAULT); }
  static long nextAt(Context c){ return on(c) ? prefs(c).getLong(KEY_NEXT, 0) : 0; }
  static String last(Context c){ return prefs(c).getString(KEY_LAST, ""); }

  // ------------------------------------------------------------------ the clock

  private static Intent ringIntent(Context c){
    return new Intent(c, AnxietyCheckReceiver.class).setData(Uri.parse("anxietycheck://daily"));
  }

  private static PendingIntent ring(Context c){
    return PendingIntent.getBroadcast(c, REQ_RING, ringIntent(c),
      PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  }

  /** The ring's PendingIntent still exists — see MelatoninAlarm.intentAlive. */
  static boolean intentAlive(Context c){
    return PendingIntent.getBroadcast(c, REQ_RING, ringIntent(c),
      PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE) != null;
  }

  /* The page pushes the switch and the hour on every launch and on every change. Idempotent:
     the launch push cannot double-arm anything. */
  static void configure(Context c, boolean on, String time){
    if (!on){
      prefs(c).edit().putBoolean(KEY_ON, false).remove(KEY_NEXT).apply();
      AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
      if (am != null) am.cancel(ring(c));
      return;
    }
    sweepMissed(c);            // before re-arming, which erases the evidence
    prefs(c).edit().putBoolean(KEY_ON, true)
      .putString(KEY_TIME, parse(time) < 0 ? TIME_DEFAULT : time).apply();
    scheduleNext(c);
  }

  /** Minutes since midnight of "HH:MM", -1 when it is not one. */
  private static int parse(String t){
    try {
      String[] p = t.split(":");
      int h = Integer.parseInt(p[0]), m = Integer.parseInt(p[1]);
      return h < 0 || h > 23 || m < 0 || m > 59 ? -1 : h * 60 + m;
    } catch (Exception e){ return -1; }
  }

  /** Arm the next occurrence of the hour that is still ahead. */
  static void scheduleNext(Context c){
    if (!on(c)) return;
    int min = parse(time(c));
    if (min < 0) min = 0;
    Calendar cal = Calendar.getInstance();
    cal.set(Calendar.HOUR_OF_DAY, min / 60);
    cal.set(Calendar.MINUTE, min % 60);
    cal.set(Calendar.SECOND, 0);
    cal.set(Calendar.MILLISECOND, 0);
    while (cal.getTimeInMillis() <= System.currentTimeMillis()) cal.add(Calendar.DAY_OF_YEAR, 1);
    long at = cal.getTimeInMillis();
    prefs(c).edit().putLong(KEY_NEXT, at).apply();
    AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
    if (am == null) return;
    PendingIntent show = PendingIntent.getActivity(c, REQ_SHOW, new Intent(c, MainActivity.class),
      PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, show), ring(c));
  }

  /* The armed moment has come (the receiver), or was missed by little (boot): ring, leave the
     "unanswered" row, arm tomorrow's. */
  static void fire(Context c, long dueAt){
    prefs(c).edit().putLong(KEY_SHOWN, dueAt).apply();
    stage(c, row(c, dueAt, "unanswered", System.currentTimeMillis()), UNANSWERED_HOLD_MS);
    AnxietyCheckReceiver.show(c, dueAt, false);
    scheduleNext(c);
  }

  /* An armed ring whose moment passed without the receiver ever showing it: the phone was
     off, or the system swallowed the alarm. Said, not left blank. */
  private static void sweepMissed(Context c){
    SharedPreferences p = prefs(c);
    long next = p.getLong(KEY_NEXT, 0);
    if (!p.getBoolean(KEY_ON, false) || next == 0 || next > System.currentTimeMillis()) return;
    if (p.getLong(KEY_SHOWN, 0) >= next) return;
    p.edit().putLong(KEY_SHOWN, next).apply();
    stage(c, row(c, next, "missed", next), 0);
  }

  /* A reboot drops every alarm. Missed by less than half an hour: ring now. By more: the
     day's row says it never rang. Either way the next one is armed. */
  static void onBoot(Context c){
    if (!on(c)) return;
    long next = prefs(c).getLong(KEY_NEXT, 0), now = System.currentTimeMillis();
    if (next != 0 && next <= now && now - next < LATE_MS && prefs(c).getLong(KEY_SHOWN, 0) < next){
      fire(c, next);
      return;
    }
    sweepMissed(c);
    scheduleNext(c);
  }

  /* The Test button: through the real path — an alarm 5 s ahead, the receiver, Ring.post() —
     as FatigueChecks.ringTest does, so a test also proves the ring. */
  static void ringTest(Context c){
    AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
    if (am == null) return;
    Intent i = new Intent(c, AnxietyCheckReceiver.class)
      .setData(Uri.parse("anxietycheck://test"))
      .putExtra(AnxietyCheckReceiver.EXTRA_TEST, true);
    PendingIntent pi = PendingIntent.getBroadcast(c, REQ_TEST, i,
      PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    PendingIntent show = PendingIntent.getActivity(c, REQ_TEST_SHOW, new Intent(c, MainActivity.class),
      PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    am.setAlarmClock(new AlarmManager.AlarmClockInfo(System.currentTimeMillis() + TEST_DELAY_MS, show), pi);
  }

  // ------------------------------------------------------------------ the day and the week

  /** The day a ring belongs to: the date 12 h before it. */
  static String dayOf(long dueAt){
    return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(dueAt - 12 * 3600000L));
  }

  /** Local midnight at the start of the day given ("yyyy-MM-dd"). */
  static long dayStart(String day){
    try { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(day).getTime(); }
    catch (Exception e){ return 0; }
  }

  /* The GAD-7 is weekly, on the Sunday's check. A Sunday whose check went unanswered must
     not cost the week its score, so it stays due on the following days until it is answered
     or skipped — which also makes the very first check a baseline. */
  static boolean gadDue(Context c, String day){
    long start = dayStart(day);
    if (start == 0) return false;
    Calendar cal = Calendar.getInstance();
    cal.setTimeInMillis(start);
    while (cal.get(Calendar.DAY_OF_WEEK) != Calendar.SUNDAY) cal.add(Calendar.DAY_OF_YEAR, -1);
    String sunday = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.getTime());
    return prefs(c).getString(KEY_GAD_DAY, "").compareTo(sunday) < 0;
  }

  static void gadSettled(Context c, String day){
    prefs(c).edit().putString(KEY_GAD_DAY, day).apply();
  }

  // ------------------------------------------------------------------ the row

  static String iso(long ms){
    SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
    f.setTimeZone(TimeZone.getTimeZone("UTC"));
    return f.format(new Date(ms));
  }

  /** One row per day: the id is the day, so whatever comes later for that day replaces it. */
  static JSONObject row(Context c, long dueAt, String status, long at){
    JSONObject r = new JSONObject();
    try {
      String day = dayOf(dueAt);
      r.put("id", "anxiety-" + day);
      r.put("localDay", day);
      r.put("started", iso(at));
      r.put("ended", iso(at));
      r.put("dueAt", dueAt);
      r.put("status", status);
      r.put("test", false);
    } catch (Exception ignored){}
    return r;
  }

  /** Into the upload outbox, due after holdMs. Never called for a test. */
  static void stage(Context c, JSONObject row, long holdMs){
    try { prefs(c).edit().putString(KEY_LAST, row.toString()).apply(); } catch (Exception ignored){}
    if (Outbox.url(c).isEmpty()) return;
    try {
      Outbox.put(c, row.optString("id"), row.toString(), "anxiety", "checks", "",
                 System.currentTimeMillis() + holdMs);
      UploadWorker.scheduleDue(c);
    } catch (Exception ignored){}
  }
}
