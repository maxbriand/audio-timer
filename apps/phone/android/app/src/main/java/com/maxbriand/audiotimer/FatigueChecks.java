package com.maxbriand.audiotimer;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

/*
 * Fatigue tracking — any number of checks a day, each hung on one of the day's two fixed
 * points (⚙ → Day):
 *
 *   wake   →  rings at the last logged wake-up + its delay      ("5 min after wake-up")
 *   sleep  →  rings at the next bedtime − its delay              ("1 h before sleep"),
 *             bedtime being the next wake-up alarm − the sleep duration set in ⚙ → Sleep
 *
 * and each made of up to five steps, always in this order: the mouth-or-throat question, the strap test (resting HR and
 * HRV), the PVT (done on the computer — the phone only asks when it is over), the fatigue
 * question, the symptoms. This replaces the single question that used to ring 45 minutes after the rise:
 * that one is now simply the first check of the list, and can be edited like any other.
 *
 * The list lives in the page, which pushes it here with everything the two anchors need;
 * from then on the clocks are native, like every other alarm of the app — they must ring
 * with the page long gone. Both anchors move without the page too ("I'm up" on the wake-up
 * ring is a rise; every wake-up alarm armed is a new bedtime), so WakeAlarm calls in here
 * rather than waiting for the app to be opened.
 *
 * A check rings once per anchor: the anchor it last rang for is remembered, so the re-arm
 * that follows every app launch cannot make this morning's check ring a second time.
 *
 * What a check collected is one record. It waits here until the page has written it into
 * its log and said so (results / ack) — a record handed over and then lost to a failed
 * write would be a test that never happened.
 */
final class FatigueChecks {
  private static final String PREFS = "fatiguechecks";
  private static final String KEY_CHECKS = "checks";      // JSON array, as the page sent it
  private static final String KEY_LAST_WAKE = "lastWake"; // epoch ms
  private static final String KEY_SLEEP_MIN = "sleepMin"; // the night's length, minutes
  private static final String KEY_STRAP = "strap";        // the H10's address, for the strap test
  private static final String KEY_RESULTS = "results";    // JSON array of records not yet acked
  private static final String FIRED = "firedFor:";        // + id → the anchor it last rang for
  private static final String ARMED_AT = "armedAt:";      // + id → the armed moment
  private static final String ARMED_FOR = "armedFor:";    // + id → the anchor it is armed for
  static final int MAX = 20;                              // alarm slots; the page enforces it too
  private static final int REQ_BASE = 200;
  private static final long LATE_MS = 30 * 60000L;        // a ring missed by less still rings

  private FatigueChecks(){}

  private static SharedPreferences prefs(Context c){
    return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  static JSONArray checks(Context c){
    try { return new JSONArray(prefs(c).getString(KEY_CHECKS, "[]")); }
    catch (Exception e){ return new JSONArray(); }
  }

  static JSONObject check(Context c, String id){
    JSONArray all = checks(c);
    for (int i = 0; i < all.length(); i++){
      JSONObject k = all.optJSONObject(i);
      if (k != null && id != null && id.equals(k.optString("id"))) return k;
    }
    return null;
  }

  /* The symptoms step is on unless a check says otherwise: the checks made before it existed
     (2026-12-28) were all meant to ask it, and must do so even if one rings between the
     update and the next time the app is opened. */
  static boolean symptoms(JSONObject k){ return k.optBoolean("symptoms", true); }

  /* The throat step (Maxime, 2026-12-29) is on only where a check says so. A check that asks
     nothing else is the throat check, 10 min after the rise: named for what it is, and rung
     under an id of its own, so it and a fatigue check never cancel each other. */
  static boolean throat(JSONObject k){ return k.optBoolean("throat", false); }

  static boolean throatOnly(JSONObject k){
    return throat(k) && !k.optBoolean("strap") && !k.optBoolean("pvt") && !k.optBoolean("question") && !symptoms(k);
  }

  /* The check he asked for, made once: 10 min after wake-up, how dry the mouth or throat was.
     Made here as well as in the page, under the same id, so it rings on the first morning after
     the update even if the app was never opened ("I'm up" on the wake-up ring comes through
     rearm). Once the page has pushed its list, that list alone says whether the check exists. */
  private static final String KEY_THROAT_MADE = "throatCheckMade";
  static final String THROAT_ID = "throat-wake-10";      // the page uses the same one

  private static void makeThroatCheck(Context c){
    if (prefs(c).getBoolean(KEY_THROAT_MADE, false)) return;
    JSONArray all = checks(c);
    boolean has = all.length() >= MAX;
    for (int i = 0; i < all.length(); i++){
      JSONObject k = all.optJSONObject(i);
      if (k != null && throat(k)) has = true;
    }
    try {
      if (!has) all.put(new JSONObject().put("id", THROAT_ID).put("anchor", "wake").put("offsetMin", 10)
        .put("throat", true).put("strap", false).put("pvt", false).put("question", false).put("symptoms", false));
      prefs(c).edit().putString(KEY_CHECKS, all.toString()).putBoolean(KEY_THROAT_MADE, true).apply();
    } catch (Exception ignored){}
  }

  static String strap(Context c){ return prefs(c).getString(KEY_STRAP, ""); }

  /** "5 min after wake-up", "1 h 30 before sleep" — what the ring and the log call a check. */
  static String label(JSONObject k){
    int m = Math.max(0, k.optInt("offsetMin", 0));
    String d = m == 0 ? "" : m < 60 ? m + " min " : (m / 60) + " h " + (m % 60 == 0 ? "" : (m % 60 < 10 ? "0" : "") + (m % 60) + " ");
    boolean wake = !"sleep".equals(k.optString("anchor"));
    if (m == 0) return wake ? "at wake-up" : "at sleep time";
    return d + (wake ? "after wake-up" : "before sleep");
  }

  /* The next bedtime: the armed wake-up alarm minus the night's length. A snooze is this
     morning still ringing, not tomorrow's alarm — no bedtime can be read off it. */
  static long bedtime(Context c){
    long wake = WakeAlarm.nextAt(c);
    if (wake == 0 || WakeAlarm.goal(c).isEmpty() || WakeAlarm.snoozed(c)) return 0;
    return wake - prefs(c).getInt(KEY_SLEEP_MIN, 540) * 60000L;
  }

  private static long anchor(Context c, JSONObject k){
    return "sleep".equals(k.optString("anchor")) ? bedtime(c) : prefs(c).getLong(KEY_LAST_WAKE, 0);
  }

  /** When a check rings for the anchor given — after a wake-up, before a bedtime. */
  private static long fireAt(JSONObject k, long anchor){
    long off = Math.max(0, k.optInt("offsetMin", 0)) * 60000L;
    return "sleep".equals(k.optString("anchor")) ? anchor - off : anchor + off;
  }

  /** Slot's ring intent still exists — see WakeAlarm.intentAlive. */
  static boolean intentAlive(Context c, int slot){
    Intent i = new Intent(c, FatigueCheckReceiver.class).setData(Uri.parse("fatiguecheck://slot/" + slot));
    return PendingIntent.getBroadcast(c, REQ_BASE + slot, i,
      PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE) != null;
  }

  private static PendingIntent ring(Context c, int slot, String id){
    Intent i = new Intent(c, FatigueCheckReceiver.class)
      .setData(Uri.parse("fatiguecheck://slot/" + slot))
      .putExtra(FatigueCheckActivity.EXTRA_CHECK_ID, id == null ? "" : id);
    return PendingIntent.getBroadcast(c, REQ_BASE + slot, i,
      PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
  }

  /* Everything the page knows, in one call — on every launch, on save, and whenever the
     sleep schedule is pushed. A last wake-up of 0 means the page's log has none. */
  static void configure(Context c, String checksJson, long lastWake, int sleepMin, String strap){
    SharedPreferences.Editor e = prefs(c).edit();
    try { e.putString(KEY_CHECKS, new JSONArray(checksJson == null ? "[]" : checksJson).toString()); }
    catch (Exception bad){ /* an unreadable list keeps the one already here */ }
    e.putBoolean(KEY_THROAT_MADE, true);       // the page makes it itself, or he deleted it there
    // The page's log is the authority on the last rise (a wake-up entry can be deleted),
    // but 0 is "could not tell", never "there is none": a failed read must not cancel a
    // check that is counting down. A rise the page has not caught up with yet ("I'm up"
    // with the app closed) is handed back by the page itself a moment later, via wokeAt.
    if (lastWake > 0) e.putLong(KEY_LAST_WAKE, lastWake);
    e.putInt(KEY_SLEEP_MIN, sleepMin);
    if (strap != null && !strap.isEmpty()) e.putString(KEY_STRAP, strap);
    e.apply();
    rearm(c);
  }

  /** The strap's address alone — the Test button may run before any check is saved. */
  static void configureStrap(Context c, String strap){
    prefs(c).edit().putString(KEY_STRAP, strap).apply();
  }

  /** A rise — from the page's day-mode switch, or from "I'm up" with the page gone. */
  static void wokeAt(Context c, long at){
    prefs(c).edit().putLong(KEY_LAST_WAKE, at).apply();
    rearm(c);
  }

  /* Back to bed: the morning is over, and a check still counting down from the rise has
     nothing left to ask about. Marked as rung for that rise, so no re-arm brings it back. */
  static void cancelWake(Context c){
    long wake = prefs(c).getLong(KEY_LAST_WAKE, 0);
    JSONArray all = checks(c);
    SharedPreferences.Editor e = prefs(c).edit();
    for (int i = 0; i < all.length(); i++){
      JSONObject k = all.optJSONObject(i);
      if (k == null || "sleep".equals(k.optString("anchor"))) continue;
      e.putLong(FIRED + k.optString("id"), wake);
    }
    e.apply();
    rearm(c);
  }

  /* Cancel every slot, then arm each check whose moment is still ahead and which has not
     already rung for this anchor. Called from everywhere an anchor can move. */
  static void rearm(Context c){
    makeThroatCheck(c);
    AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
    if (am == null) return;
    for (int s = 0; s < MAX; s++) am.cancel(ring(c, s, null));
    JSONArray all = checks(c);
    long now = System.currentTimeMillis();
    SharedPreferences p = prefs(c);
    SharedPreferences.Editor e = p.edit();
    for (int i = 0; i < all.length() && i < MAX; i++){
      JSONObject k = all.optJSONObject(i);
      if (k == null) continue;
      String id = k.optString("id");
      e.remove(ARMED_AT + id).remove(ARMED_FOR + id);
      long a = anchor(c, k);
      if (a == 0) continue;
      long at = fireAt(k, a);
      if (at <= now || p.getLong(FIRED + id, 0) == a) continue;
      e.putLong(ARMED_AT + id, at).putLong(ARMED_FOR + id, a);
      Intent open = new Intent(c, MainActivity.class);
      PendingIntent show = PendingIntent.getActivity(c, REQ_BASE + MAX + i, open,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
      am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, show), ring(c, i, id));
    }
    e.apply();
  }

  /* The Test button: the check given, rung through the real path — an alarm 5 s ahead, the
     receiver, the notification — so a test also proves the ring itself (2026-10-01: the old
     Test opened the screen directly, and passed every time while the real checks, dropped by
     MIUI at the notification, never rang). The check rides in prefs: it may be unsaved. */
  private static final String KEY_TEST = "testCheck";
  static final long TEST_DELAY_MS = 5000;

  static void ringTest(Context c, JSONObject k){
    prefs(c).edit().putString(KEY_TEST, k.toString()).apply();
    AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
    if (am == null) return;
    Intent i = new Intent(c, FatigueCheckReceiver.class)
      .setData(Uri.parse("fatiguecheck://test"))
      .putExtra(FatigueCheckReceiver.EXTRA_TEST, true);
    PendingIntent pi = PendingIntent.getBroadcast(c, REQ_BASE + 2 * MAX + 1, i,
      PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    long at = System.currentTimeMillis() + TEST_DELAY_MS;
    PendingIntent show = PendingIntent.getActivity(c, REQ_BASE + 2 * MAX + 2, new Intent(c, MainActivity.class),
      PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, show), pi);
  }

  static JSONObject testCheck(Context c){
    try { return new JSONObject(prefs(c).getString(KEY_TEST, "")); }
    catch (Exception e){ return null; }
  }

  /* Why a check that is set up has no ring time — what 🔔 says under "Waiting for a time".
     The same tests as rearm(), in words. */
  static String waitingFor(Context c, JSONObject k){
    boolean sleep = "sleep".equals(k.optString("anchor"));
    long a = anchor(c, k);
    if (a == 0) return sleep
      ? (WakeAlarm.goal(c).isEmpty() ? "needs the wake-up alarm on — bedtime is counted back from it"
                                     : "waits for the wake-up alarm to be armed again (snoozed now)")
      : "waits for your next wake-up";
    if (prefs(c).getLong(FIRED + k.optString("id"), 0) == a) return sleep
      ? "rang for tonight — next one from the next wake-up alarm" : "rang for this wake-up — next one after your next wake-up";
    return sleep ? "its time tonight has passed — next one from the next wake-up alarm"
                 : "its time after this wake-up has passed — next one after your next wake-up";
  }

  /** The armed moment of a check, 0 when it is not armed — what ⚙ shows under each one. */
  static long armedAt(Context c, String id){ return prefs(c).getLong(ARMED_AT + id, 0); }

  /** It rang: never again for this anchor. */
  static void fired(Context c, String id){
    SharedPreferences p = prefs(c);
    p.edit().putLong(FIRED + id, p.getLong(ARMED_FOR + id, 0))
            .remove(ARMED_AT + id).remove(ARMED_FOR + id).apply();
  }

  /* A reboot drops every alarm. Re-arm what is still ahead; a check whose moment passed
     while the phone was off rings now if that was under half an hour ago — a late check is
     a check, but an evening one at breakfast is not. */
  static void onBoot(Context c){
    JSONArray all = checks(c);
    long now = System.currentTimeMillis();
    for (int i = 0; i < all.length(); i++){
      JSONObject k = all.optJSONObject(i);
      if (k == null) continue;
      String id = k.optString("id");
      long at = armedAt(c, id);
      if (at != 0 && at <= now && now - at < LATE_MS){
        fired(c, id);
        FatigueCheckReceiver.show(c, id, at);
      }
    }
    rearm(c);
  }

  // ------------------------------------------------------------------ the strap test's arithmetic

  /* RMSSD — the root of the mean squared difference between successive beat-to-beat
     intervals — over a chain where NaN marks a hole: a difference is only taken between two
     intervals that really followed each other. Returns {intervals kept, RMSSD in ms (NaN
     when not one pair was left), mean interval in ms}. */
  static double[] hrv(java.util.List<Float> chain){
    double sq = 0, sum = 0; int pairs = 0, n = 0; float prev = Float.NaN;
    for (float v : chain){
      if (!Float.isNaN(v)){
        n++; sum += v;
        if (!Float.isNaN(prev)){ double d = v - prev; sq += d * d; pairs++; }
      }
      prev = v;
    }
    return new double[]{ n, pairs == 0 ? Double.NaN : Math.sqrt(sq / pairs), n == 0 ? Double.NaN : sum / n };
  }

  // ------------------------------------------------------------------ results

  static JSONArray results(Context c){
    try { return new JSONArray(prefs(c).getString(KEY_RESULTS, "[]")); }
    catch (Exception e){ return new JSONArray(); }
  }

  static synchronized void addResult(Context c, JSONObject record){
    JSONArray all = results(c);
    all.put(record);
    prefs(c).edit().putString(KEY_RESULTS, all.toString()).apply();
  }

  /** The page has these in its log now. */
  static synchronized void ack(Context c, JSONArray ids){
    JSONArray keep = new JSONArray(), all = results(c);
    for (int i = 0; i < all.length(); i++){
      JSONObject r = all.optJSONObject(i);
      if (r == null) continue;
      boolean gone = false;
      for (int j = 0; j < ids.length(); j++) if (r.optString("id").equals(ids.optString(j))) gone = true;
      if (!gone) keep.put(r);
    }
    prefs(c).edit().putString(KEY_RESULTS, keep.toString()).apply();
  }
}
