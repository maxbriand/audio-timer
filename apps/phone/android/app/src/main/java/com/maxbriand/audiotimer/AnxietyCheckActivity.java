package com.maxbriand.audiotimer;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.CalendarContract;
import android.provider.CallLog;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/*
 * The anxiety check, from the ring to the row (see AnxietyCheck for the why of each rule).
 *
 *   1. The day's question — tense or worried: not at all / a little / quite a bit / a lot
 *      (0–3). One tap.
 *   2. Anything but "not at all": what was it linked to? Tick any of — the calendar events
 *      of the day and of what is coming up through tomorrow, the day's calls (the ones that
 *      were answered), a line of his own. Each ticked item says "past" or "upcoming" (a
 *      worry about tomorrow's appointment counts as much as one about today's call); it is
 *      preset from the item's time, and a tap flips it.
 *   3. The symptoms — headache, dry eyes, tired or painful eyes, right now (SymptomQuestion,
 *      the same screen as the fatigue checks'; Maxime, 2026-12-28). Asked even when the first
 *      question was skipped. Its answer is NOT part of the anxiety row: it is filed as a
 *      check record of its own (anchor "day", column "end of day"), so it reaches the app's
 *      log, /fatigue and daily.csv by the road the other checks' symptoms take.
 *   4. When the week's GAD-7 is due (AnxietyCheck.gadDue): its seven items, the validated
 *      French wording, each 0–3 over the last two weeks; the total 0–21 is the score.
 *
 * Every screen has its Skip. The calendar and the call log are read on the phone and their
 * titles and names go nowhere but into the row, which goes nowhere but to his own receiver.
 *
 * It rings like the alarm it is, but only for two minutes: at midnight an unanswered check
 * must not ring through the night. The notification stays, and opening it later still
 * answers for the day it rang for.
 */
public class AnxietyCheckActivity extends Activity {
  private static final String EXTRA_DUE = "dueAt", EXTRA_TEST = "test";
  private static final long RING_MS = 2 * 60000L;
  private static final int REQ_PERM = 9, MAX_ROWS = 40;

  private static final int BG = FatigueQuestion.BG, SURFACE = FatigueQuestion.SURFACE,
    TEXT = FatigueQuestion.TEXT, MUTED = FatigueQuestion.MUTED, ACCENT = FatigueQuestion.ACCENT;

  static final String QUESTION = "Today, overall, did you feel tense or worried?";
  static final String[] LEVELS = {"Not at all", "A little", "Quite a bit", "A lot"};

  /* The GAD-7 (Spitzer, Kroenke, Williams & Löwe, 2006), French version distributed with the
     PHQ screeners. The instrument is its wording: the stem, the seven items and the four
     answers are kept as they are, not adapted to the app's English. */
  static final String GAD_STEM = "Au cours des 2 dernières semaines, à quelle fréquence avez-vous été gêné(e) par les problèmes suivants ?";
  static final String[] GAD_ITEMS = {
    "Sentiment de nervosité, d'anxiété ou de tension",
    "Incapable d'arrêter de vous inquiéter ou de contrôler vos inquiétudes",
    "Inquiétudes excessives à propos de tout et de rien",
    "Difficulté à se détendre",
    "Agitation telle qu'il est difficile de rester tranquille",
    "Devenir facilement contrarié(e) ou irritable",
    "Avoir peur que quelque chose d'épouvantable puisse arriver",
  };
  static final String[] GAD_ANSWERS = {"Jamais", "Plusieurs jours", "Plus de la moitié du temps", "Presque tous les jours"};

  static Intent intent(Context c, long dueAt, boolean test){
    return new Intent(c, AnxietyCheckActivity.class)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
      .putExtra(EXTRA_DUE, dueAt)
      .putExtra(EXTRA_TEST, test);
  }

  /** One thing the day's tension can be linked to. */
  private static final class Item {
    String kind, title, sub;        // "event" | "call"
    long at; int durationSec = -1;
    boolean upcoming, checked;
    String direction;
  }

  private final Handler ui = new Handler(Looper.getMainLooper());
  private MediaPlayer player;
  private Vibrator vibrator;
  private LinearLayout root;

  private boolean test, saved, gadDue;
  private long dueAt, startedAt;
  private String day;
  private int level = -1;
  private final ArrayList<Item> items = new ArrayList<>();
  private EditText otherField;
  private boolean otherUpcoming;
  private JSONArray links;                       // null until the links screen was answered
  private boolean linksSkipped;
  private final int[] gad = {-1, -1, -1, -1, -1, -1, -1};
  private String gadStatus = "";                 // "", "done", "skipped"
  private SymptomQuestion symptoms;              // on screen now
  private JSONObject symptomResult;              // null until the symptoms screen was left

  @Override
  protected void onCreate(Bundle b){
    super.onCreate(b);
    if (Build.VERSION.SDK_INT >= 27){
      setShowWhenLocked(true);
      setTurnScreenOn(true);
    } else {
      getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                         | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
    }
    Intent in = getIntent();
    startedAt = System.currentTimeMillis();
    test = in.getBooleanExtra(EXTRA_TEST, false);
    dueAt = in.getLongExtra(EXTRA_DUE, 0);
    if (dueAt <= 0) dueAt = startedAt;
    day = AnxietyCheck.dayOf(dueAt);
    gadDue = test || AnxietyCheck.gadDue(this, day);     // a test shows every screen

    root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(BG);
    root.setGravity(Gravity.CENTER);
    int p = dp(28);
    root.setPadding(p, p, p, p);
    ScrollView sv = new ScrollView(this);
    sv.setBackgroundColor(BG);
    sv.setFillViewport(true);
    sv.addView(root);
    setContentView(sv);

    showQuestion();
    long left = RING_MS - (startedAt - dueAt);
    if (left > 0){ ring(); ui.postDelayed(this::quietSound, left); }
  }

  // ------------------------------------------------------------------ widgets

  private int dp(int v){ return FatigueQuestion.dp(this, v); }

  private TextView text(String s, int size, int color, boolean bold){
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextColor(color);
    t.setTextSize(size);
    t.setGravity(Gravity.CENTER);
    if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
    return t;
  }

  private TextView add(TextView t, int top){
    t.setPadding(0, dp(top), 0, 0);
    root.addView(t);
    return t;
  }

  private GradientDrawable pill(int color){
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(color);
    bg.setCornerRadius(dp(14));
    return bg;
  }

  private static int tint(int color){ return (color & 0x00ffffff) | 0x26000000; }

  /** primary: the screen's way forward. Otherwise a solid pill — it must look pressable. */
  private Button button(String s, boolean primary, Runnable r){
    Button b = new Button(this);
    b.setText(s);
    b.setAllCaps(false);
    b.setTextSize(primary ? 18 : 16);
    b.setTextColor(primary ? BG : TEXT);
    if (primary) b.setTypeface(Typeface.DEFAULT_BOLD);
    b.setBackground(pill(primary ? TEXT : SURFACE));
    b.setStateListAnimator(null);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT, dp(primary ? 58 : 54));
    lp.setMargins(0, dp(primary ? 24 : 10), 0, 0);
    b.setLayoutParams(lp);
    b.setOnClickListener(v -> r.run());
    root.addView(b);
    return b;
  }

  private Button quietButton(String s, Runnable r){
    Button b = button(s, false, r);
    b.setTextColor(MUTED);
    b.setTextSize(15);
    return b;
  }

  private void head(String small, String title){
    root.removeAllViews();
    otherField = null;
    add(text((test ? "TEST · " : "") + small, 13, MUTED, false), 0);
    add(text(title, 24, TEXT, true), 8);
  }

  private String dayLabel(){
    return new SimpleDateFormat("EEEE d MMMM", Locale.US).format(new Date(AnxietyCheck.dayStart(day)));
  }

  // ------------------------------------------------------------------ the ring

  private void ring(){
    try {
      Uri tone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
      if (tone == null) tone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
      player = new MediaPlayer();
      player.setAudioAttributes(new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
      player.setDataSource(this, tone);
      player.setLooping(true);
      player.prepare();
      player.start();
    } catch (Exception ignored){}    // a silent screen still asks
    try {
      vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
      long[] pattern = {0, 600, 500};
      if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
      else vibrator.vibrate(pattern, 0);
    } catch (Exception ignored){}
  }

  /** The sound and the buzz stop; the notification stays until the check is answered. */
  private void quietSound(){
    if (player != null){
      try { player.stop(); } catch (Exception ignored){}
      player.release();
      player = null;
    }
    if (vibrator != null){ vibrator.cancel(); vibrator = null; }
  }

  private void quiet(){
    quietSound();
    ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).cancel(AnxietyCheckReceiver.NOTIF_ID);
  }

  // ------------------------------------------------------------------ 1. the day's question

  private void showQuestion(){
    head("Anxiety check · " + dayLabel(), QUESTION);
    for (int i = 0; i < LEVELS.length; i++){
      final int v = i;
      Button b = button(LEVELS[i], false, () -> { quiet(); level = v; afterQuestion(); });
      if (i == 0) ((LinearLayout.LayoutParams) b.getLayoutParams()).topMargin = dp(26);
    }
    quietButton("Skip", () -> { quiet(); showSymptoms(); });
  }

  private void afterQuestion(){
    if (level > 0) showLinks();
    else afterLinks();
  }

  // ------------------------------------------------------------------ 2. what it was linked to

  private boolean allowed(String perm){
    return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
  }

  private void showLinks(){
    head("Anxiety check · " + LEVELS[level].toLowerCase(Locale.US), "What was it linked to?");
    add(text("Tick anything that fits — or nothing.", 14, MUTED, false), 6);
    items.clear();
    boolean cal = allowed(Manifest.permission.READ_CALENDAR), calls = allowed(Manifest.permission.READ_CALL_LOG);
    long now = System.currentTimeMillis(), from = AnxietyCheck.dayStart(day);
    if (cal) readEvents(from, from + 48 * 3600000L, now);
    if (calls) readCalls(from, now);

    section("EARLIER", false);
    section("COMING UP", true);
    if (!cal || !calls){
      Button b = button(!cal && !calls ? "Allow the calendar and the call log"
        : !cal ? "Allow the calendar" : "Allow the call log", false, () -> {
        ArrayList<String> need = new ArrayList<>();
        if (!allowed(Manifest.permission.READ_CALENDAR)) need.add(Manifest.permission.READ_CALENDAR);
        if (!allowed(Manifest.permission.READ_CALL_LOG)) need.add(Manifest.permission.READ_CALL_LOG);
        requestPermissions(need.toArray(new String[0]), REQ_PERM);
      });
      b.setTextColor(ACCENT);
      b.setBackground(pill(tint(ACCENT)));
    }

    label("SOMETHING ELSE");
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.setBackground(pill(SURFACE));
    row.setPadding(dp(14), dp(4), dp(8), dp(4));
    otherField = new EditText(this);
    otherField.setHint("A few words");
    otherField.setHintTextColor(MUTED);
    otherField.setTextColor(TEXT);
    otherField.setTextSize(16);
    otherField.setSingleLine(true);
    otherField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
    otherField.setBackground(null);
    row.addView(otherField, new LinearLayout.LayoutParams(0, dp(48), 1f));
    final TextView when = chip();
    paintWhen(when, otherUpcoming);
    when.setOnClickListener(v -> { otherUpcoming = !otherUpcoming; paintWhen(when, otherUpcoming); });
    row.addView(when);
    addBlock(row, 8);

    button("Done", true, () -> { links = collect(); afterLinks(); });
    quietButton("Skip", () -> { linksSkipped = true; afterLinks(); });
  }

  private void label(String s){
    TextView t = text(s, 12, MUTED, true);
    t.setGravity(Gravity.START);
    t.setLetterSpacing(0.1f);
    add(t, 22);
  }

  private void addBlock(View v, int top){
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, dp(top), 0, 0);
    root.addView(v, lp);
  }

  private TextView chip(){
    TextView t = text("", 13, ACCENT, true);
    t.setPadding(dp(12), dp(8), dp(12), dp(8));
    return t;
  }

  private void paintWhen(TextView chip, boolean upcoming){
    chip.setText(upcoming ? "upcoming" : "past");
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(tint(ACCENT));
    bg.setCornerRadius(dp(999));
    chip.setBackground(bg);
  }

  /** The items of one half of the list — what already happened, or what is still ahead. */
  private void section(String name, boolean upcoming){
    boolean any = false;
    for (final Item it : items){
      if (it.upcoming != upcoming) continue;
      if (!any){ label(name); any = true; }
      final LinearLayout row = new LinearLayout(this);
      row.setOrientation(LinearLayout.HORIZONTAL);
      row.setGravity(Gravity.CENTER_VERTICAL);
      row.setPadding(dp(14), dp(10), dp(8), dp(10));
      LinearLayout words = new LinearLayout(this);
      words.setOrientation(LinearLayout.VERTICAL);
      final TextView title = text(it.title, 16, TEXT, true);
      title.setGravity(Gravity.START);
      TextView sub = text(it.sub, 13, MUTED, false);
      sub.setGravity(Gravity.START);
      words.addView(title);
      words.addView(sub);
      row.addView(words, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
      final TextView when = chip();
      row.addView(when);
      final Runnable paint = () -> {
        row.setBackground(pill(it.checked ? tint(ACCENT) : SURFACE));
        title.setText((it.checked ? "✓  " : "") + it.title);
        when.setVisibility(it.checked ? View.VISIBLE : View.GONE);
        paintWhen(when, it.upcoming);
      };
      // The chip is read at Done, not when ticked: flipping it does not move the row.
      when.setOnClickListener(v -> { it.upcoming = !it.upcoming; paint.run(); });
      row.setOnClickListener(v -> { it.checked = !it.checked; paint.run(); });
      paint.run();
      addBlock(row, 8);
    }
  }

  private static String clock(long at){
    return new SimpleDateFormat("HH:mm", Locale.US).format(new Date(at));
  }

  /** "today 14:30", "tomorrow 09:00", "Tue 09:00" — relative to the check's day. */
  private String whenLabel(long at){
    long d = (at - AnxietyCheck.dayStart(day)) / 86400000L;
    String dayWord = at < AnxietyCheck.dayStart(day) ? "before" : d == 0 ? "today" : d == 1 ? "tomorrow"
      : new SimpleDateFormat("EEE", Locale.US).format(new Date(at));
    return dayWord + " " + clock(at);
  }

  private void readEvents(long from, long to, long now){
    Cursor cur = null;
    try {
      Uri.Builder b = CalendarContract.Instances.CONTENT_URI.buildUpon();
      ContentUris.appendId(b, from);
      ContentUris.appendId(b, to);
      cur = getContentResolver().query(b.build(), new String[]{
        CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
        CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY},
        CalendarContract.Instances.VISIBLE + " = 1", null, CalendarContract.Instances.BEGIN + " ASC");
      HashSet<String> seen = new HashSet<>();
      while (cur != null && cur.moveToNext() && items.size() < MAX_ROWS){
        String title = cur.getString(0);
        long begin = cur.getLong(1), end = cur.getLong(2);
        boolean allDay = cur.getInt(3) != 0;
        if (title == null || title.trim().isEmpty()) title = "(untitled event)";
        if (allDay){
          // An all-day event is stored as UTC midnights: read its date there, place it here.
          SimpleDateFormat utc = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
          utc.setTimeZone(TimeZone.getTimeZone("UTC"));
          begin = AnxietyCheck.dayStart(utc.format(new Date(begin)));
        }
        if (!seen.add(title + "|" + begin)) continue;      // the same event on two calendars
        Item it = new Item();
        it.kind = "event";
        it.title = title.trim();
        it.at = begin;
        it.upcoming = allDay ? begin > from : begin > now;
        if (allDay){
          long d = (begin - from) / 86400000L;
          it.sub = (begin < from ? "since before" : d == 0 ? "today" : "tomorrow") + " · all day";
        } else {
          it.durationSec = (int) Math.max(0, (end - begin) / 1000);
          it.sub = whenLabel(begin) + "–" + clock(end);
        }
        items.add(it);
      }
    } catch (Exception ignored){
      // no calendar on this phone, or the permission withdrawn mid-read: the list is shorter
    } finally {
      if (cur != null) cur.close();
    }
  }

  /** The day's calls that were conversations: answered, with a duration. */
  private void readCalls(long from, long now){
    Cursor cur = null;
    try {
      cur = getContentResolver().query(CallLog.Calls.CONTENT_URI, new String[]{
        CallLog.Calls.CACHED_NAME, CallLog.Calls.NUMBER, CallLog.Calls.DATE,
        CallLog.Calls.DURATION, CallLog.Calls.TYPE},
        CallLog.Calls.DATE + " >= ? AND " + CallLog.Calls.DATE + " <= ? AND " + CallLog.Calls.DURATION + " > 0",
        new String[]{String.valueOf(from), String.valueOf(now)}, CallLog.Calls.DATE + " ASC");
      while (cur != null && cur.moveToNext() && items.size() < MAX_ROWS){
        String name = cur.getString(0), number = cur.getString(1);
        Item it = new Item();
        it.kind = "call";
        it.title = "Call · " + (name != null && !name.isEmpty() ? name
          : number != null && !number.isEmpty() ? number : "unknown number");
        it.at = cur.getLong(2);
        it.durationSec = cur.getInt(3);
        it.direction = cur.getInt(4) == CallLog.Calls.OUTGOING_TYPE ? "outgoing" : "incoming";
        int min = Math.round(it.durationSec / 60f);
        it.sub = whenLabel(it.at) + " · " + (min < 1 ? it.durationSec + " s" : min + " min") + " · " + it.direction;
        items.add(it);
      }
    } catch (Exception ignored){
    } finally {
      if (cur != null) cur.close();
    }
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] perms, int[] res){
    super.onRequestPermissionsResult(code, perms, res);
    if (code == REQ_PERM && level > 0 && links == null && !linksSkipped && !saved) showLinks();
  }

  private JSONArray collect(){
    JSONArray out = new JSONArray();
    try {
      for (Item it : items){
        if (!it.checked) continue;
        JSONObject o = new JSONObject();
        o.put("kind", it.kind);
        o.put("title", it.title.startsWith("Call · ") ? it.title.substring(7) : it.title);
        o.put("at", AnxietyCheck.iso(it.at));
        o.put("when", it.upcoming ? "upcoming" : "past");
        if (it.durationSec >= 0) o.put("durationSec", it.durationSec);
        if (it.direction != null) o.put("direction", it.direction);
        out.put(o);
      }
      String other = otherField == null ? "" : otherField.getText().toString().trim();
      if (!other.isEmpty()){
        JSONObject o = new JSONObject();
        o.put("kind", "other");
        o.put("title", other);
        o.put("when", otherUpcoming ? "upcoming" : "past");
        out.put(o);
      }
    } catch (Exception ignored){}
    return out;
  }

  private void afterLinks(){ showSymptoms(); }

  // ------------------------------------------------------------------ 3. the symptoms

  private void showSymptoms(){
    head("Symptoms · " + dayLabel(), "");
    root.removeViewAt(root.getChildCount() - 1);     // the question brings its own title
    symptoms = new SymptomQuestion(this);
    symptoms.build(root, r -> {
      symptoms = null;
      symptomResult = r;
      if (gadDue && level >= 0) showGad(0);          // a check whose first question was skipped ends here
      else finishCheck();
    });
  }

  /* A check record like FatigueCheckActivity's, handed to the page's log and to the outbox
     the same way. The day is the anxiety check's: the midnight ring belongs to the day it closes. */
  private void fileSymptoms(){
    if (symptoms != null) symptomResult = symptoms.result();     // closed on that screen: keep the taps
    if (symptomResult == null) return;
    try {
      JSONObject r = new JSONObject();
      r.put("id", UUID.randomUUID().toString());
      r.put("checkId", "anxiety");
      r.put("label", "End of day");
      r.put("anchor", "day");
      r.put("offsetMin", 0);
      r.put("test", false);
      r.put("dueAt", dueAt);
      r.put("at", startedAt);
      r.put("endedAt", System.currentTimeMillis());
      r.put("localDay", day);
      r.put("steps", new JSONObject().put("symptoms", symptomResult));
      FatigueChecks.addResult(this, r);
      FatigueCheckActivity.stageUpload(this, r);
    } catch (Exception ignored){}
  }

  // ------------------------------------------------------------------ 4. the week's GAD-7

  private void showGad(final int i){
    head("GAD-7 · " + (i + 1) + " / " + GAD_ITEMS.length, GAD_ITEMS[i]);
    add(text(GAD_STEM, 14, MUTED, false), 10);
    for (int a = 0; a < GAD_ANSWERS.length; a++){
      final int v = a;
      Button b = button(GAD_ANSWERS[a], false, () -> {
        gad[i] = v;
        if (i + 1 < GAD_ITEMS.length) showGad(i + 1); else showGadTotal();
      });
      if (a == 0) ((LinearLayout.LayoutParams) b.getLayoutParams()).topMargin = dp(22);
      if (gad[i] == a){ b.setBackground(pill(tint(ACCENT))); b.setTextColor(ACCENT); }
    }
    if (i > 0) quietButton("Back", () -> showGad(i - 1));
    quietButton("Skip the GAD-7", () -> { gadStatus = "skipped"; finishCheck(); });
  }

  private int gadTotal(){
    int t = 0;
    for (int v : gad) t += Math.max(0, v);
    return t;
  }

  private void showGadTotal(){
    gadStatus = "done";
    head("GAD-7", gadTotal() + " / 21");
    add(text("Saved with today's check.", 15, MUTED, false), 10);
    button("Done", true, this::finishCheck);
    quietButton("Back", () -> { gadStatus = ""; showGad(GAD_ITEMS.length - 1); });
  }

  // ------------------------------------------------------------------ the row

  /* Whatever was answered is kept, whatever was not is said. Closed before the first answer,
     nothing is written: the "unanswered" row the ring left stands. */
  private void finishCheck(){
    if (saved) return;
    saved = true;
    quiet();
    if (test){
      Toast.makeText(this, "Test — nothing was saved.", Toast.LENGTH_SHORT).show();
      finish();
      return;
    }
    fileSymptoms();
    try {
      long now = System.currentTimeMillis();
      JSONObject r = AnxietyCheck.row(this, dueAt, level < 0 ? "skipped" : "answered", startedAt);
      r.put("ended", AnxietyCheck.iso(now));
      if (level >= 0){
        r.put("level", level);
        r.put("levelLabel", LEVELS[level].toLowerCase(Locale.US));
        if (level > 0){
          r.put("links", links == null ? new JSONArray() : links);
          r.put("linksStatus", links != null ? "done" : "skipped");
        }
      }
      if (!gadStatus.isEmpty()){
        JSONObject g = new JSONObject();
        g.put("status", gadStatus);
        if ("done".equals(gadStatus)){
          JSONArray a = new JSONArray();
          for (int v : gad) a.put(v);
          g.put("answers", a);
          g.put("total", gadTotal());
        }
        r.put("gad7", g);
        AnxietyCheck.gadSettled(this, day);
      }
      AnxietyCheck.stage(this, r, 0);
      Toast.makeText(this, "Anxiety check saved.", Toast.LENGTH_SHORT).show();
    } catch (Exception ignored){}
    finish();
  }

  @Override
  public void onBackPressed(){
    // An alarm is answered, not backed out of — every screen has its Skip.
  }

  @Override
  protected void onDestroy(){
    quietSound();
    ui.removeCallbacksAndMessages(null);
    // Closed half-way: keep the day's answer. A GAD-7 left unfinished stays due.
    if (!saved && (level >= 0 || symptoms != null)){
      if (links == null && otherField != null) links = collect();
      if (!"done".equals(gadStatus)) gadStatus = "";
      finishCheck();
    }
    super.onDestroy();
  }
}
