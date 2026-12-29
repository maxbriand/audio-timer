package com.maxbriand.audiotimer;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.os.ParcelUuid;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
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
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/*
 * A fatigue check, from the ring to the record.
 *
 * It rings like the alarm it is, over the lock screen, until Start (or "Skip the whole
 * check") is tapped. Then the steps the check was given, always in this order, each with
 * its own Skip — a step that cannot be done is said so, never guessed:
 *
 *   1. Strap test — the H10's heart rate is shown from the first beat it sends, and that
 *      beat starts five calm minutes. The first two only settle; minutes 2 to 5 are the
 *      record: HR is the average of the rate over those three minutes, HRV the RMSSD over
 *      all the beat-to-beat intervals the strap sent in them. An interval outside
 *      300–2000 ms (a 200 or a 30 bpm beat) is a lost contact, not a heartbeat: it is left
 *      out, counted, and the successive difference is not taken across the hole it leaves.
 *   2. PVT — done on the computer; the phone only waits to be told it is over.
 *   3. The fatigue question — FatigueQuestion's, and staged for the server exactly as it
 *      always was, so the sleep diary keeps reading its morning score where it did.
 *      A 0–5 scale with a sentence per level, recorded with its scale.
 *   4. Symptoms — headache, dry eyes, tired or painful eyes, on one screen (SymptomQuestion;
 *      Maxime, 2026-12-28). It took the place of the single "Eyes" question of 2026-10-06.
 *
 *   0. Throat — how dry the mouth or throat was on waking, 0–5 (Maxime, 2026-12-29); asked by the check that
 *      rings 10 min after the rise, before anything else when a check asks more.
 *
 * The whole check is ONE record, handed to FatigueChecks for the page to file in its log.
 * A run started from ⚙'s Test button is the same run, but its record is marked as a test
 * and goes nowhere: the page drops it instead of filing it in the log, and its fatigue
 * answer is not sent to the server, because the diary takes the first score after the night
 * as the morning's, and a tap made to try the feature out must not become that.
 *
 * The strap is the service's (HrService), not this screen's: if a run or the Live page
 * already holds it, the test only listens; if nothing does, the test asks for the
 * connection and lets go of it when it ends. Until the first beat arrives, "Connect
 * sensor" scans for heart-rate straps and connects the one picked — the way in when no
 * strap is known yet, Bluetooth was never allowed, or the known one is not answering
 * (Maxime, 2026-09-25). The pick becomes the strap the checks use from then on.
 *
 * The strap test's two settling minutes can be skipped (Maxime, 2026-10-04): recording starts
 * at the tap — or at the first beat, when tapped before it — and lasts the same 3 minutes.
 *
 * The heart page (🫀) starts the same strap test by hand (`manual`): no ring, no other step,
 * and every result is its own record, saved when it is shown — "Run again" starts another,
 * and the screen lists all of this sitting's results. Its records carry anchor "manual" and
 * the column "manual_test": the diary keeps them out of the fatigue columns and lists the
 * day's tests in one manual_test column.
 *
 * Auto (Maxime, 2026-10-12): switched on from the manual test's screen, each test that ends is
 * saved and the next one starts at once, on the same strap link, until Auto is switched off —
 * the test under way then ends as usual, with Run again / Done. The tests Auto chains skip
 * the two settling minutes and record their 3 minutes from their first beat — the sitting
 * already settled. Switching Auto on leaves the test under way alone: it settles unless
 * Skip is tapped (2026-11-16; until then switching it on skipped them too).
 */
public class FatigueCheckActivity extends Activity {
  static final String EXTRA_CHECK_ID = "checkId";
  private static final String EXTRA_LABEL = "label", EXTRA_STRAP = "strap", EXTRA_PVT = "pvt",
    EXTRA_QUESTION = "question", EXTRA_SYMPTOMS = "symptoms", EXTRA_TEST = "test", EXTRA_DUE = "dueAt",
    EXTRA_DAY = "localDay", EXTRA_ANCHOR = "anchor", EXTRA_OFFSET = "offsetMin", EXTRA_MANUAL = "manual",
    EXTRA_THROAT = "throat";
  static final String EXTRA_NOTIF = "notifId";      // the ring's notification id

  /** The heart page's HR / HRV test: the strap test alone, started now, no ring. */
  static Intent manualIntent(Context c){
    return new Intent(c, FatigueCheckActivity.class)
      .putExtra(EXTRA_CHECK_ID, "manual")
      .putExtra(EXTRA_LABEL, "Manual test")
      .putExtra(EXTRA_ANCHOR, "manual")
      .putExtra(EXTRA_STRAP, true)
      .putExtra(EXTRA_MANUAL, true);
  }

  private static final long CALM_MS = 5 * 60000L, RECORD_FROM_MS = 2 * 60000L;
  /* The heart page's test settles 10 minutes before its 3 recorded ones (Maxime, 2026-11-17);
     the checks that ring keep their 2. */
  private static final long MANUAL_RECORD_FROM_MS = 10 * 60000L, RECORD_MS = CALM_MS - RECORD_FROM_MS;
  private static final long SILENT_MS = 10000L;     // no packet for this long: say so
  private static final long FIND_MS = 3000L;        // how long a link someone else holds gets to show itself
  private static final float RR_MIN = 300f, RR_MAX = 2000f;
  private static final int MIN_INTERVALS = 30;      // under this, three minutes recorded nothing usable

  private static final int BG = FatigueQuestion.BG, SURFACE = FatigueQuestion.SURFACE,
    TEXT = FatigueQuestion.TEXT, MUTED = FatigueQuestion.MUTED, ACCENT = FatigueQuestion.ACCENT;
  private static final int GOOD = Color.parseColor("#7ee0a1"), WARN = Color.parseColor("#ffdf8e");

  static Intent intent(Context c, JSONObject k, long dueAt, boolean test){
    boolean wake = !"sleep".equals(k.optString("anchor"));
    return new Intent(c, FatigueCheckActivity.class)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      .putExtra(EXTRA_CHECK_ID, k.optString("id"))
      .putExtra(EXTRA_LABEL, FatigueChecks.label(k))
      .putExtra(EXTRA_ANCHOR, wake ? "wake" : "sleep")
      .putExtra(EXTRA_OFFSET, Math.max(0, k.optInt("offsetMin", 0)))
      .putExtra(EXTRA_STRAP, k.optBoolean("strap"))
      .putExtra(EXTRA_PVT, k.optBoolean("pvt"))
      .putExtra(EXTRA_QUESTION, k.optBoolean("question"))
      .putExtra(EXTRA_SYMPTOMS, FatigueChecks.symptoms(k))
      .putExtra(EXTRA_THROAT, FatigueChecks.throat(k))
      .putExtra(EXTRA_TEST, test)
      .putExtra(EXTRA_DUE, dueAt)
      .putExtra(EXTRA_DAY, dayOf(wake, Math.max(0, k.optInt("offsetMin", 0)), dueAt));
  }

  /* The day a check belongs to — not the date it rings on. A wake check goes with the day
     of its wake-up; a sleep check with the day its night is named after, the date 12 h
     before the bedtime (the diary's rule for nights): "1 h 30 before sleep" ringing at
     00:24 is the evening before's (2026-09-30). A test has no due time: it runs now. */
  static String dayOf(boolean wake, int offsetMin, long dueAt){
    long at = dueAt > 0 ? dueAt : System.currentTimeMillis();
    long anchor = wake ? at - offsetMin * 60000L : at + offsetMin * 60000L - 12 * 3600000L;
    return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(anchor));
  }

  static String title(boolean throatOnly){ return throatOnly ? "Dry mouth check" : "Fatigue check"; }

  static String stepsLine(JSONObject k){
    ArrayList<String> s = new ArrayList<>();
    if (FatigueChecks.throat(k)) s.add("dry mouth or throat");
    if (k.optBoolean("strap")) s.add("strap test");
    if (k.optBoolean("pvt")) s.add("PVT");
    if (k.optBoolean("question")) s.add("fatigue question");
    if (FatigueChecks.symptoms(k)) s.add("symptoms");
    return s.isEmpty() ? "no step" : android.text.TextUtils.join(" · ", s);
  }

  /* The check under way, if any. It lives in a task of its own, so leaving for another app
     and coming back through the launcher lands on the app, not on the check — which then sat
     unseen behind it (2026-10-01). MainActivity hands the screen back to it on every resume. */
  private static FatigueCheckActivity live;

  /** Bring the running check back in front; false when none is under way. */
  static boolean bringBack(Context c){
    FatigueCheckActivity a = live;
    if (a == null || a.isFinishing() || a.saved) return false;
    try {
      c.startActivity(new Intent(c, FatigueCheckActivity.class)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
      return true;
    } catch (Exception e){ return false; }
  }

  private final Handler ui = new Handler(Looper.getMainLooper());
  private MediaPlayer player;
  private Vibrator vibrator;
  private LinearLayout root;

  private final ArrayList<String> steps = new ArrayList<>();
  private int index = -1, notifId = FatigueCheckReceiver.NOTIF_ID;   // notifId: this ring's, not a later one's
  private boolean test, saved, manual;
  // The manual test's results this sitting, newest last: "HH:MM — HR bpm · HRV ms".
  private final ArrayList<String> sitting = new ArrayList<>();
  // Auto: the next manual test starts as soon as one ends. Stays on across tests.
  private boolean auto;
  private String autoNote = "";     // what the last auto test ended with, when it gave nothing
  // When recording starts and ends, counted from the first beat: 2 and 5 minutes, unless the
  // settling was skipped.
  private long recFrom = RECORD_FROM_MS, calmEnd = CALM_MS;
  private boolean skipAsked;
  private Button skipSettleBtn;
  private String label, day, anchor;
  private long startedAt;
  private final JSONObject record = new JSONObject(), results = new JSONObject();

  // strap test
  private boolean strapLive, ownsLink;
  private Boolean foreignLink;      // was the strap's service already someone else's? decided once
  private long firstBeatAt, lastBeatAt, recFromWall;
  private long hrSum; private int hrN, dropped, ectopic;
  private final ArrayList<Float> rr = new ArrayList<>();     // NaN = a hole in the chain
  // Every interval received while recording, unfiltered, and what became of it:
  // 0 kept, 1 out of range (lost contact), 2 rejected as ectopic (> 20% off the reference).
  private final ArrayList<Integer> rrRaw = new ArrayList<>(), rrFlag = new ArrayList<>();
  private float rrRef = Float.NaN;  // last accepted interval: what the next one is compared with
  private int rrRejectRun;          // ectopic rejections in a row since the last accepted one
  // Held back until the starting reference is known: the median of the first 5 in-range
  // intervals, so one extra beat at the very start can't become the reference.
  private final ArrayList<Float> rrPending = new ArrayList<>();
  private static final float ECTOPIC_FRAC = 0.20f;
  private static final int REANCHOR_AFTER = 3, START_REF_N = 5;
  // Over 5% of the intervals left out (lost contact or extra/missed beats): RMSSD isn't trusted.
  private static final double POOR_FRAC = 0.05;
  private TextView hrView, phaseView, clockView, hintView, chipView;
  private Ring ring;
  /* The body's position during the strap test, from the strap's accelerometer (Maxime,
     2026-11-16: "detected automatically", not picked). Each second is judged by the night's
     rule (NightTrack.position: back, stomach, left, right, upright…); the seconds of the 3
     recorded minutes are counted, and the position held longest is saved with the result.
     A chest strap can't tell sitting from standing — both are "upright". */
  private final int[] posSec = new int[NightTrack.POS.length];
  private int movingSec, accN, lastPos = -2;      // lastPos: -2 nothing judged yet, -1 moving
  private long accSecond;
  private double accX, accY, accZ, accDev;
  private TextView posView;
  /* Sitting or standing (2026-11-17). Still, the two look alike to a chest strap — the tilt
     and sway tried first (with a calibration) moved as much within one posture as between
     the two. Movement tells them apart instead: steps mean standing, and stays standing
     while still, until a short burst with the chest tipping (sitting down) — which turns a
     known standing into sitting and a known sitting into standing. Lying forgets it. Before
     any of that is seen, upright stays "upright". Kept across Auto's chained tests. */
  private static final int UPRIGHT = 4;                         // NightTrack.POS[4]
  private String upState;                    // "standing" / "sitting" / null: not known
  private final double[] secMag = new double[64], secTilt = new double[64];
  private int secN;
  private final boolean[] walkRing = new boolean[3];
  private int walkIdx, burstLen, burstWalk;
  private double stillTilt = Double.NaN, burstTiltDev;
  private int sitSec, standSec;              // recorded upright seconds, by what they were known as
  private Button connectBtn;
  private BluetoothLeScanner scanner;
  private ScanCallback scanCb;
  private AlertDialog picker;
  private static final int REQ_BT = 7;
  private static final long SCAN_MS = 15000L;
  private static final ParcelUuid HR_UUID = ParcelUuid.fromString("0000180d-0000-1000-8000-00805f9b34fb");
  private long pvtShownAt;
  private SymptomQuestion symptoms;   // on screen now: its taps are kept if the check is closed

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
    // Five minutes of sitting still is five minutes of not touching the phone.
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

    Intent in = getIntent();
    // A bring-back that arrived after the check was gone carries no check: nothing to show.
    if (in.getStringExtra(EXTRA_CHECK_ID) == null){ saved = true; finish(); return; }
    live = this;
    notifId = in.getIntExtra(EXTRA_NOTIF, FatigueCheckReceiver.NOTIF_ID);
    test = in.getBooleanExtra(EXTRA_TEST, false);
    manual = in.getBooleanExtra(EXTRA_MANUAL, false);
    label = in.getStringExtra(EXTRA_LABEL);
    day = in.getStringExtra(EXTRA_DAY);
    anchor = in.getStringExtra(EXTRA_ANCHOR);
    if (in.getBooleanExtra(EXTRA_THROAT, false)) steps.add("throat");
    if (in.getBooleanExtra(EXTRA_STRAP, false)) steps.add("strap");
    if (in.getBooleanExtra(EXTRA_PVT, false)) steps.add("pvt");
    if (in.getBooleanExtra(EXTRA_QUESTION, false)) steps.add("question");
    if (in.getBooleanExtra(EXTRA_SYMPTOMS, false)) steps.add("symptoms");
    startedAt = System.currentTimeMillis();
    try {
      record.put("id", UUID.randomUUID().toString());
      record.put("checkId", in.getStringExtra(EXTRA_CHECK_ID));
      record.put("label", label == null ? "" : label);
      record.put("anchor", anchor == null ? "wake" : anchor);
      // The delay as a number, beside the words: "what + when" is what a results column is
      // named after ("HRV +5min", "Fatigue -1h sleep"), and words are no key to group by.
      record.put("offsetMin", in.getIntExtra(EXTRA_OFFSET, 0));
      record.put("test", test);
      record.put("dueAt", in.getLongExtra(EXTRA_DUE, 0));
      record.put("at", startedAt);
      record.put("localDay", day == null ? "" : day);
    } catch (Exception ignored){}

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

    if (manual){ index = 0; showStrap(); return; }   // started by hand: no ring, straight in
    showIntro();
    ring();
  }

  /* Another check rings while this one still does, never answered: one screen for both
     (singleInstance), so the new ring would be lost behind the old. The old one is filed as
     skipped and the new one takes the screen. A check under way is left alone, as before. */
  @Override
  protected void onNewIntent(Intent in){
    super.onNewIntent(in);
    if (in.getStringExtra(EXTRA_CHECK_ID) == null || saved || manual || index >= 0) return;
    if (in.getLongExtra(EXTRA_DUE, 0) == record.optLong("dueAt")) return;    // its own ring, tapped
    save();
    setIntent(in);
    recreate();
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

  private Button button(String s, boolean primary, Runnable r){
    Button b = new Button(this);
    b.setText(s);
    b.setAllCaps(false);
    b.setTextSize(primary ? 18 : 15);
    if (primary){
      b.setTextColor(BG);
      b.setTypeface(Typeface.DEFAULT_BOLD);
      GradientDrawable bg = new GradientDrawable();
      bg.setColor(TEXT);
      bg.setCornerRadius(dp(14));
      b.setBackground(bg);
    } else {
      // A solid pill, not grey text: it has to look like something you can press
      // (2026-11-16 — Skip, Auto and Stop read as captions).
      b.setTextColor(TEXT);
      b.setBackground(pill(SURFACE));
    }
    b.setStateListAnimator(null);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT, dp(primary ? 58 : 52));
    lp.setMargins(0, dp(primary ? 28 : 10), 0, 0);
    b.setLayoutParams(lp);
    b.setOnClickListener(v -> r.run());
    root.addView(b);
    return b;
  }

  private GradientDrawable pill(int color){
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(color);
    bg.setCornerRadius(dp(14));
    return bg;
  }

  /** The accent's own tint: for the action this screen suggests (connect, skip). */
  private Button tonal(Button b){
    b.setTextColor(ACCENT);
    b.setTypeface(Typeface.DEFAULT_BOLD);
    b.setBackground(pill((ACCENT & 0x00ffffff) | 0x26000000));
    return b;
  }

  /** Adds any view under the last one, full width unless wrap. */
  private <V extends View> V addView(V v, int top, boolean wrap){
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
      wrap ? LinearLayout.LayoutParams.WRAP_CONTENT : LinearLayout.LayoutParams.MATCH_PARENT,
      LinearLayout.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, dp(top), 0, 0);
    lp.gravity = Gravity.CENTER_HORIZONTAL;
    root.addView(v, lp);
    return v;
  }

  /** A small rounded label: what phase the test is in. */
  private void setChip(String s, int color){
    if (chipView == null) return;
    chipView.setText(s);
    chipView.setTextColor(color);
    GradientDrawable bg = new GradientDrawable();
    bg.setColor((color & 0x00ffffff) | 0x26000000);
    bg.setCornerRadius(dp(999));
    chipView.setBackground(bg);
  }

  /** The strap test's clock as a ring: it fills over the whole test, blue while settling,
   *  green once recording; a dot marks where recording starts. */
  private static final class Ring extends View {
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG), arc = new Paint(Paint.ANTI_ALIAS_FLAG),
      mark = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private float frac, markFrac = -1;
    Ring(Context c, float stroke){
      super(c);
      for (Paint p : new Paint[]{track, arc, mark}){
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(stroke); p.setStrokeCap(Paint.Cap.ROUND);
      }
      track.setColor(Color.parseColor("#232b36"));
      mark.setColor(Color.parseColor("#5b6675"));
    }
    void set(float frac, float markFrac, int color){
      this.frac = Math.max(0f, Math.min(1f, frac)); this.markFrac = markFrac;
      arc.setColor(color); invalidate();
    }
    @Override protected void onDraw(Canvas c){
      float s = track.getStrokeWidth() / 2f;
      box.set(s, s, getWidth() - s, getHeight() - s);
      c.drawArc(box, 0, 360, false, track);
      if (markFrac > 0 && markFrac < 1) c.drawArc(box, -90 + 360 * markFrac, 0.5f, false, mark);
      if (frac > 0) c.drawArc(box, -90, 360 * frac, false, arc);
    }
  }

  /** "Step 2 of 3 · PVT" — where in the check this screen is. */
  private void head(String name){
    root.removeAllViews();
    chipView = null; ring = null; posView = null;      // the strap screen's, gone with it
    add(text(manual ? "HR / HRV — manual test" : (test ? "TEST · " : "") + "Step " + (index + 1) + " of " + steps.size(), 13, MUTED, false), 0);
    add(text(name, 26, TEXT, true), 6);
  }

  // ------------------------------------------------------------------ the ring

  private void showIntro(){
    root.removeAllViews();
    add(text(title(throatOnly()) + (test ? " — test" : ""), 28, TEXT, true), 0);
    add(text(label == null || label.isEmpty() ? "" : label, 16, ACCENT, false), 8);
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < steps.size(); i++)
      sb.append(i + 1).append(". ").append(stepName(steps.get(i))).append(i + 1 < steps.size() ? "\n" : "");
    add(text(steps.isEmpty() ? "This check has no step — edit it in ⚙ → Day." : sb.toString(), 16, MUTED, false), 22);
    button("Start", true, () -> { quiet(); next(); });
    button("Skip the whole check", false, () -> { quiet(); finishCheck(); });
  }

  private boolean throatOnly(){ return steps.size() == 1 && "throat".equals(steps.get(0)); }

  private static String stepName(String s){
    return "throat".equals(s) ? "Dry mouth or throat on waking — 0 to 5"
         : "strap".equals(s) ? "Strap test — 5 calm minutes"
         : "pvt".equals(s) ? "PVT — on the computer"
         : "symptoms".equals(s) ? "Symptoms — head and eyes"
         : "Fatigue question — 0 to 5";
  }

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
    } catch (Exception ignored){}    // a silent screen still runs the check
    try {
      vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
      long[] pattern = {0, 600, 500};
      if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
      else vibrator.vibrate(pattern, 0);
    } catch (Exception ignored){}
  }

  private void quiet(){
    if (player != null){
      try { player.stop(); } catch (Exception ignored){}
      player.release();
      player = null;
    }
    if (vibrator != null){ vibrator.cancel(); vibrator = null; }
    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
    nm.cancel(notifId);
  }

  /** One short buzz: the record started, the record ended — eyes can stay shut. */
  private void buzz(long ms){
    try {
      Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
      if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
      else v.vibrate(ms);
    } catch (Exception ignored){}
  }

  // ------------------------------------------------------------------ the steps

  private void next(){
    index++;
    if (index >= steps.size()){ finishCheck(); return; }
    String s = steps.get(index);
    if ("throat".equals(s)) showThroat();
    else if ("strap".equals(s)) showStrap();
    else if ("pvt".equals(s)) showPvt();
    else if ("symptoms".equals(s)) showSymptoms();
    else showQuestion();
  }

  private void put(String step, JSONObject r){
    try { results.put(step, r); } catch (Exception ignored){}
  }

  private static JSONObject status(String s){
    JSONObject o = new JSONObject();
    try { o.put("status", s); } catch (Exception ignored){}
    return o;
  }

  // ---- 1. strap test

  private void showStrap(){
    head("Strap test");
    // The heart rate inside a ring that fills over the test.
    FrameLayout ringBox = new FrameLayout(this);
    ring = new Ring(this, dp(10));
    ringBox.addView(ring, new FrameLayout.LayoutParams(dp(212), dp(212), Gravity.CENTER));
    LinearLayout mid = new LinearLayout(this);
    mid.setOrientation(LinearLayout.VERTICAL);
    mid.setGravity(Gravity.CENTER);
    hrView = text("--", 64, TEXT, true);
    mid.addView(hrView);
    mid.addView(text("bpm", 14, MUTED, false));
    ringBox.addView(mid, new FrameLayout.LayoutParams(
      FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
    addView(ringBox, 22, true);
    chipView = text("", 13, MUTED, true);
    chipView.setLetterSpacing(0.08f);
    chipView.setPadding(dp(14), dp(6), dp(14), dp(6));
    addView(chipView, 18, true);
    setChip("WAITING FOR THE STRAP", MUTED);
    clockView = add(text("", 34, ACCENT, true), 10);
    phaseView = add(text("", 15, MUTED, false), 4);
    hintView = add(text("", 14, WARN, false), 10);
    // Its own line: the hint is cleared by the first beat, which comes at once on a kept link.
    if (!autoNote.isEmpty()){ add(text(autoNote, 14, WARN, false), 6); autoNote = ""; }
    posView = add(text("Position: detecting…", 15, MUTED, true), 12);
    connectBtn = tonal(button("Connect sensor", false, this::pickSensor));
    skipSettleBtn = tonal(button("Skip the " + (manual ? 10 : 2) + " min — record now", false, this::skipSettle));
    if (manual){
      autoRow();
      button("I'm about to move", false, this::aboutToMove);
      button("Stop", false, this::finishCheck);
      showSitting();
    }
    else button("Skip the strap test", false, () -> { endStrap(); put("strap", status("skipped")); next(); });

    recFrom = manual ? MANUAL_RECORD_FROM_MS : RECORD_FROM_MS; calmEnd = recFrom + RECORD_MS; skipAsked = false;
    firstBeatAt = lastBeatAt = recFromWall = 0;
    // Sitting still since the last test: record at once. After the reset above, never before:
    // skipSettle() measures from firstBeatAt, and the previous test's (5 min old) made it a
    // no-op that still hid the Skip button — every chained test sat through 2:00 of settling
    // with no way to skip it (2026-11-16).
    // Only a test Auto chains skips: one started by hand (first, Run again, Restart after a
    // move) settles its 10 minutes even with Auto on.
    boolean chained = chainNext; chainNext = false;
    if (manual && auto && chained) skipSettle();
    hrSum = 0; hrN = 0; dropped = 0; rr.clear();
    ectopic = 0; rrRaw.clear(); rrFlag.clear(); rrPending.clear(); rrRef = Float.NaN; rrRejectRun = 0;
    java.util.Arrays.fill(posSec, 0); movingSec = 0; accN = 0; accSecond = 0; lastPos = -2;
    sitSec = standSec = 0; secN = 0;
    accX = accY = accZ = accDev = 0;
    strapLive = true;

    startLink();
  }

  private void startTick(){ ui.postDelayed(tick, 500); }

  /** Listen to the strap, and connect to it unless someone else already holds the link. */
  private void startLink(){
    if (Build.VERSION.SDK_INT >= 31
        && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED){
      phaseView.setText("Bluetooth is not allowed for the app yet.");
      hintView.setText("Tap Connect sensor to allow it and pick the strap.");
      return;
    }
    HrService.setBeatListener((bpm, rrMs) -> ui.post(() -> onBeats(bpm, rrMs)));
    HrService.setAccListener(frame -> ui.post(() -> onAcc(frame)));
    phaseView.setText("Looking for the strap — put it on, get into position.");
    // Auto kept the link this test asked for: the beats are already coming, nothing to connect.
    if (ownsLink && HrService.isRunning()){ startTick(); return; }
    // Decided on the first attempt only: after "Run it again" the service this test started
    // may still be winding down, and must not be mistaken for a run's.
    if (foreignLink == null) foreignLink = HrService.isRunning();
    final boolean wasRunning = foreignLink;
    final String address = FatigueChecks.strap(this);
    // A link someone else holds (a run, the Live page) shows itself within seconds, and is
    // only listened to. Nothing heard: ask for the connection — and own it only when the
    // service was nobody's, because letting go of it stops the service, run included.
    ui.postDelayed(() -> {
      if (!strapLive || firstBeatAt != 0 || lastBeatAt != 0) return;
      if (address.isEmpty()){
        phaseView.setText("No strap known yet.");
        hintView.setText("Tap Connect sensor to pick it.");
        return;
      }
      ownsLink = !wasRunning;
      connect(address);
    }, wasRunning ? FIND_MS : 0);
    startTick();
  }

  /** How a NightTrack.POS name reads on screen. */
  static String positionLabel(String p){
    if (p == null) return "";
    switch (p){
      case "back": return "Lying on the back";
      case "stomach": return "Lying on the front";
      case "left": return "Lying, left side";
      case "right": return "Lying, right side";
      case "upright": return "Upright";
      case "sitting": return "Sitting";
      case "standing": return "Standing";
      case "headdown": return "Head down";
      case "between": return "Between positions";
      case "moving": return "Moving";
      default: return p;
    }
  }

  /** One PMD accelerometer frame (type 0x02, frame 0x01: int16 x, y, z in mG), as the night
   *  reads it: summed over the second, judged when the second ends. */
  private void onAcc(byte[] v){
    if (!strapLive || v == null || v.length < 16 || (v[0] & 0xff) != 0x02 || (v[9] & 0xff) != 0x01) return;
    long s = SystemClock.elapsedRealtime() / 1000;
    if (s != accSecond){ judgeSecond(); accSecond = s; }
    for (int i = 10; i + 5 < v.length; i += 6){
      int x = (short) ((v[i] & 0xff) | (v[i + 1] << 8));
      int y = (short) ((v[i + 2] & 0xff) | (v[i + 3] << 8));
      int z = (short) ((v[i + 4] & 0xff) | (v[i + 5] << 8));
      accX += x; accY += y; accZ += z; accN++;
      double mag = Math.sqrt((double) x * x + (double) y * y + (double) z * z);
      accDev += Math.abs(mag - 1000);
      if (secN < secMag.length){
        secMag[secN] = mag;
        secTilt[secN] = Math.toDegrees(Math.atan2(z, -x));     // lean back from vertical
        secN++;
      }
    }
  }

  /** The second just ended: the position held, or moving. Counted only while recording. */
  private void judgeSecond(){
    if (accN >= 5){
      double gx = accX / accN, gy = accY / accN, gz = accZ / accN;
      int p = NightTrack.position(gx, gy, gz, accDev / accN);
      lastPos = p;
      long el = firstBeatAt == 0 ? -1 : SystemClock.elapsedRealtime() - firstBeatAt;
      boolean rec = el >= recFrom && el < calmEnd;
      motion(gx, p);
      if (rec){
        if (p < 0) movingSec++; else posSec[p]++;
        if (p == UPRIGHT){ if ("sitting".equals(upState)) sitSec++; else if ("standing".equals(upState)) standSec++; }
      }
      paintPosition();
    }
    secN = 0;
    accX = accY = accZ = accDev = 0; accN = 0;
  }

  /** One second of movement read for sitting / standing (see upState). A walking second: the
   *  body upright, its acceleration swinging (spread over 60 mG) one to four times — steps.
   *  Two such seconds in three: standing. A burst of other movement (1–6 s, no steps) that tips
   *  the chest 15° or more from where it was still, then stillness: sat down or stood up. */
  private void motion(double gx, int p){
    if (secN < 5) return;
    double mean = 0, sd = 0, tilt = 0, tiltMax = 0;
    for (int i = 0; i < secN; i++){ mean += secMag[i]; tilt += secTilt[i]; }
    mean /= secN; tilt /= secN;
    for (int i = 0; i < secN; i++){ double d = secMag[i] - mean; sd += d * d; }
    sd = Math.sqrt(sd / secN);
    int ups = 0;
    for (int i = 1; i < secN; i++) if (secMag[i - 1] < mean && secMag[i] >= mean) ups++;
    if (!Double.isNaN(stillTilt)) for (int i = 0; i < secN; i++) tiltMax = Math.max(tiltMax, Math.abs(secTilt[i] - stillTilt));

    boolean lying = p >= 0 && p <= 3;
    boolean walking = !lying && gx < -600 && sd >= 60 && ups >= 1 && ups <= 4;
    walkRing[walkIdx = (walkIdx + 1) % walkRing.length] = walking;
    int walks = 0;
    for (boolean w : walkRing) if (w) walks++;
    boolean still = sd < 45 && p >= 0;
    String event = "";

    if (lying){ upState = null; burstLen = 0; }
    else if (walks >= 2){              // 2–3 s of steps is enough (Maxime, 2026-11-17)
      if (!"standing".equals(upState)) event = "walking -> standing";
      upState = "standing"; burstLen = 0;
    } else if (!still){
      burstLen++; if (walking) burstWalk++;
      burstTiltDev = Math.max(burstTiltDev, tiltMax);
    } else {
      if (burstLen >= 1 && burstLen <= 6 && burstWalk == 0 && burstTiltDev >= 15 && upState != null){
        upState = "standing".equals(upState) ? "sitting" : "standing";
        event = "change -> " + upState;
      }
      burstLen = 0; burstWalk = 0; burstTiltDev = 0;
      stillTilt = Double.isNaN(stillTilt) ? tilt : stillTilt * 0.7 + tilt * 0.3;
    }
    android.util.Log.d("Posture", String.format(Locale.US,
      "pos=%d sd=%.0f ups=%d tilt=%.1f still=%.1f dev=%.1f walk=%b walks=%d burst=%d -> %s %s",
      p, sd, ups, tilt, stillTilt, tiltMax, walking, walks, burstLen, upState, event));
  }

  /** The live position line: upright reads as standing or sitting once movement said which. */
  private void paintPosition(){
    if (posView == null) return;
    int p = lastPos;
    String shown = p == -2 ? null : p < 0 ? "moving" : p == UPRIGHT && upState != null ? upState : NightTrack.POS[p];
    posView.setText(shown == null ? "Position: detecting…" : "Position: " + positionLabel(shown));
    posView.setTextColor(p == -2 ? MUTED : p < 0 ? WARN : TEXT);
  }

  /** The position of the recorded minutes: the one held longest, "moving" if moving won,
   *  null when the strap sent no accelerometer at all. */
  private String heldPosition(){
    judgeSecond();
    int best = -1;
    for (int i = 0; i < posSec.length; i++) if (posSec[i] > 0 && (best < 0 || posSec[i] > posSec[best])) best = i;
    if (best < 0) return movingSec > 0 ? "moving" : null;
    return posSec[best] >= movingSec ? NightTrack.POS[best] : "moving";
  }

  private void posture(boolean on){
    if (!HrService.isRunning()) return;
    try { startService(new Intent(this, HrService.class).setAction(HrService.ACTION_POSTURE).putExtra("on", on)); }
    catch (Exception ignored){}
  }

  /** Auto as a switch on a card: what it does in one line, its state at a glance. */
  private void autoRow(){
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.setBackground(pill(SURFACE));
    row.setPadding(dp(16), dp(12), dp(12), dp(12));
    LinearLayout words = new LinearLayout(this);
    words.setOrientation(LinearLayout.VERTICAL);
    TextView t = text("Auto", 16, TEXT, true); t.setGravity(Gravity.START);
    TextView s = text("When a test ends, the next starts and records at once", 13, MUTED, false);
    s.setGravity(Gravity.START);
    words.addView(t); words.addView(s);
    row.addView(words, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    Switch sw = new Switch(this);
    sw.setChecked(auto);
    int[][] states = {{android.R.attr.state_checked}, {}};
    sw.setThumbTintList(new ColorStateList(states, new int[]{GOOD, Color.parseColor("#c9d1db")}));
    sw.setTrackTintList(new ColorStateList(states, new int[]{(GOOD & 0x00ffffff) | 0x66000000, Color.parseColor("#3a4452")}));
    // Switching Auto on leaves the test under way alone: it settles its 2 minutes unless
    // Skip is tapped (Maxime, 2026-11-16). Only the tests Auto chains after it skip.
    sw.setOnCheckedChangeListener((v, on) -> auto = on);
    row.setOnClickListener(v -> sw.toggle());
    row.addView(sw);
    addView(row, 14, false);
  }

  /** Set right before Auto starts the next test, so that one records from its first beat. */
  private boolean chainNext;

  /**
   * "I'm about to move" (Maxime, 2026-11-17): the test under way stops and nothing of it is
   * saved; Auto, if on, waits too. Restart starts over — the 10 settling minutes, then Auto's
   * tests one after the other as before. The strap is given back meanwhile.
   */
  private void aboutToMove(){
    endStrap();
    head("Strap test");
    add(text("Paused", 22, TEXT, true), 22);
    add(text("This test was stopped and not saved." + (auto
      ? " Auto waits: Restart settles 10 minutes, then the tests run one after another again."
      : " Restart settles 10 minutes, then records 3."), 15, MUTED, false), 10);
    button("Restart", true, this::showStrap);
    showSitting();
    button("Done", false, this::finishCheck);
  }

  /** The two settling minutes, skipped: the 3 recorded minutes start now (or at the first beat). */
  private void skipSettle(){
    skipAsked = true;
    long el = firstBeatAt == 0 ? 0 : SystemClock.elapsedRealtime() - firstBeatAt;
    if (el >= recFrom) return;           // already recording: nothing to skip, and the button stays as it is
    recFrom = el; calmEnd = el + RECORD_MS;
    if (skipSettleBtn != null) skipSettleBtn.setVisibility(View.GONE);
  }

  private void connect(String address){
    try {
      Intent i = new Intent(this, HrService.class).setAction(HrService.ACTION_CONNECT)
        .putExtra("deviceId", address);
      if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
    } catch (Exception e){
      hintView.setText("Could not start the strap connection — skip, or try from the app.");
    }
  }

  private void onBeats(int bpm, float[] rrMs){
    if (!strapLive) return;
    long now = SystemClock.elapsedRealtime();
    lastBeatAt = now;
    if (bpm <= 0){ hrView.setText("--"); return; }        // connected, no skin contact yet
    hrView.setText(String.valueOf(bpm));
    if (firstBeatAt == 0){
      firstBeatAt = now; hintView.setText("");
      posture(true);     // the service is up now: ask it for the accelerometer
      if (connectBtn != null) connectBtn.setVisibility(View.GONE);
      stopScan();
    }
    if (now - firstBeatAt < recFrom || now - firstBeatAt >= calmEnd) return;
    if (recFromWall == 0) recFromWall = System.currentTimeMillis();
    hrSum += bpm; hrN++;
    for (float v : rrMs){
      rrRaw.add(Math.round(v));
      if (!Float.isNaN(rrRef)){ classifyRr(v); continue; }
      rrPending.add(v);
      int inRange = 0;
      for (float p : rrPending) if (p >= RR_MIN && p <= RR_MAX) inRange++;
      if (inRange >= START_REF_N) flushPendingRr();
    }
  }

  /** Sets the starting reference from what is held back, then runs it through the filter. */
  private void flushPendingRr(){
    ArrayList<Float> ok = new ArrayList<>();
    for (float p : rrPending) if (p >= RR_MIN && p <= RR_MAX) ok.add(p);
    if (!ok.isEmpty()){
      java.util.Collections.sort(ok);
      int m = ok.size() / 2;
      rrRef = ok.size() % 2 == 1 ? ok.get(m) : (ok.get(m - 1) + ok.get(m)) / 2f;
    }
    for (float p : rrPending) classifyRr(p);
    rrPending.clear();
  }

  private void classifyRr(float v){
    if (v < RR_MIN || v > RR_MAX){ dropped++; rr.add(Float.NaN); rrFlag.add(1); return; }
    // An extra beat or a missed one stays in range but jumps from its neighbours. Compare with
    // the last accepted interval (not the last raw one), so the beat after an early beat is
    // judged against a normal one. After 3 rejections in a row the heart rate really moved:
    // take this one as the new reference.
    if (!Float.isNaN(rrRef) && Math.abs(v - rrRef) > ECTOPIC_FRAC * rrRef && rrRejectRun < REANCHOR_AFTER){
      ectopic++; rrRejectRun++; rr.add(Float.NaN); rrFlag.add(2); return;
    }
    rrRef = v; rrRejectRun = 0; rr.add(v); rrFlag.add(0);
  }

  private boolean recording;
  private final Runnable tick = new Runnable(){
    @Override public void run(){
      if (!strapLive) return;
      long now = SystemClock.elapsedRealtime();
      if (firstBeatAt != 0){
        long el = now - firstBeatAt;
        if (el >= calmEnd){ finishStrap(); return; }
        boolean rec = el >= recFrom;
        if (rec && !recording){ recording = true; buzz(200); if (skipSettleBtn != null) skipSettleBtn.setVisibility(View.GONE); }
        long left = calmEnd - el;
        clockView.setText(String.format(Locale.US, "%d:%02d", left / 60000, (left / 1000) % 60));
        clockView.setTextColor(rec ? GOOD : ACCENT);
        if (ring != null) ring.set(calmEnd > 0 ? (float) el / calmEnd : 0f,
          recFrom > 0 ? (float) recFrom / calmEnd : -1f, rec ? GOOD : ACCENT);
        setChip(rec ? "● RECORDING" : "SETTLING", rec ? GOOD : ACCENT);
        long toRec = recFrom - el;
        phaseView.setText(rec
          ? "Recording — stay still, breathe normally."
          : String.format(Locale.US, "Settle down — recording starts in %d:%02d.", toRec / 60000, (toRec / 1000) % 60));
        if (now - lastBeatAt > SILENT_MS) hintView.setText("The strap went silent — check it is still on and wet.");
        else if (hintView.getText().toString().startsWith("The strap went")) hintView.setText("");
      }
      ui.postDelayed(this, 500);
    }
  };

  private void finishStrap(){
    final long toWall = System.currentTimeMillis();
    buzz(500);
    flushPendingRr();     // a recording too short to fill the starting window
    final double[] h = FatigueChecks.hrv(rr);
    final int n = (int) h[0];
    final boolean chain = manual && auto;     // Auto: keep the strap for the next test
    endStrap(chain);
    head("Strap test");
    final int beats = n;
    if (n < MIN_INTERVALS || Double.isNaN(h[1]) || hrN == 0){
      if (chain){
        autoNote = "Last test: only " + n + " beat-to-beat intervals — nothing saved. Check the contact.";
        chainNext = true; showStrap();
        return;
      }
      add(text("Not enough beats", 22, WARN, true), 22);
      add(text("The strap sent " + n + " beat-to-beat intervals in the three minutes — too few to mean anything. "
        + "Check the contact (wet the electrodes) and run it again, or skip.", 15, MUTED, false), 10);
      button("Run it again", true, this::showStrap);
      if (manual){ showSitting(); button("Done", false, this::finishCheck); return; }
      button("Skip the strap test", false, () -> {
        JSONObject f = status("failed");
        try { f.put("beats", beats); } catch (Exception ignored){}
        put("strap", f); next();
      });
      return;
    }
    final double hr = Math.round(hrSum * 10.0 / hrN) / 10.0;
    final double rmssd = Math.round(h[1] * 10.0) / 10.0;
    final boolean poor = rrFlag.size() > 0 && (dropped + ectopic) > POOR_FRAC * rrFlag.size();
    JSONObject r = status("done");
    try {
      r.put("hr", hr);
      r.put("rmssd", rmssd);
      r.put("beats", n);
      r.put("dropped", dropped);
      r.put("ectopic", ectopic);
      r.put("quality", poor ? "poor" : "good");
      r.put("rr", new JSONArray(rrRaw));
      r.put("rrFlag", new JSONArray(rrFlag));
      r.put("meanRr", Math.round(h[2]));
      r.put("from", recFromWall);
      r.put("to", toWall);
      String pos = heldPosition();
      // Upright: standing or sitting when movement said which for most of the recorded seconds.
      if (NightTrack.POS[UPRIGHT].equals(pos)){
        int up = posSec[UPRIGHT];
        if (standSec * 2 > up) pos = "standing";
        else if (sitSec * 2 > up) pos = "sitting";
      }
      if (pos != null){
        r.put("position", pos);
        JSONObject ps = new JSONObject();
        for (int i = 0; i < posSec.length; i++) if (posSec[i] > 0) ps.put(NightTrack.POS[i], posSec[i]);
        if (movingSec > 0) ps.put("moving", movingSec);
        if (sitSec > 0) ps.put("sitting", sitSec);
        if (standSec > 0) ps.put("standing", standSec);
        r.put("positionSec", ps);
      }
    } catch (Exception ignored){}
    put("strap", r);
    statCards(String.valueOf(hr), "bpm · heart rate", TEXT,
              String.valueOf(rmssd), "ms · HRV (RMSSD)", poor ? WARN : GOOD);
    if (r.has("position")) add(text(positionLabel(r.optString("position")), 15, TEXT, true), 14);
    add(text("Averaged over the 3 recorded minutes, " + n + " beat-to-beat intervals"
      + (dropped > 0 ? ", " + dropped + " left out as lost contact" : "")
      + (ectopic > 0 ? ", " + ectopic + " left out as extra or missed beats" : ""), 14, MUTED, false), 0);
    if (poor){
      add(text("Unreliable: " + (dropped + ectopic) + " of " + rrFlag.size()
        + " intervals were left out (over 5%), so this HRV isn't counted. "
        + "Wet the electrodes, keep still and run it again.", 15, WARN, false), 14);
      if (!manual) button("Run it again", false, this::showStrap);
    }
    if (manual){
      saveManual(r, poor);
      if (chain){ chainNext = true; showStrap(); return; }
      showSitting();
      button("Run again", true, this::showStrap);
      button("Done", false, this::finishCheck);
      return;
    }
    button(index + 1 < steps.size() ? "Next" : "Done", true, this::next);
  }

  // ---- Connect sensor: scan, pick, connect

  private void pickSensor(){
    ArrayList<String> need = new ArrayList<>();
    if (Build.VERSION.SDK_INT >= 31){
      if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
        need.add(Manifest.permission.BLUETOOTH_SCAN);
      if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
        need.add(Manifest.permission.BLUETOOTH_CONNECT);
    } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED){
      need.add(Manifest.permission.ACCESS_FINE_LOCATION);     // BLE scans need it up to Android 11
    }
    if (!need.isEmpty()){ requestPermissions(need.toArray(new String[0]), REQ_BT); return; }

    BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
    BluetoothAdapter ba = bm == null ? null : bm.getAdapter();
    if (ba == null){ hintView.setText("This phone has no Bluetooth."); return; }
    if (!ba.isEnabled()){
      hintView.setText("Bluetooth is off — turn it on, then tap Connect sensor again.");
      try { startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); } catch (Exception ignored){}
      return;
    }
    scanner = ba.getBluetoothLeScanner();
    if (scanner == null){ hintView.setText("Bluetooth is not ready — try again in a moment."); return; }

    final ArrayList<String> names = new ArrayList<>(), addrs = new ArrayList<>();
    final ArrayAdapter<String> list = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, names);
    stopScan();
    picker = new AlertDialog.Builder(this)
      .setTitle("Looking for sensors — put the strap on…")
      .setAdapter(list, (d, which) -> chooseSensor(addrs.get(which)))
      .setNegativeButton("Cancel", null)
      .setOnDismissListener(d -> stopScan())
      .create();
    picker.show();
    scanCb = new ScanCallback(){
      @Override public void onScanResult(int type, ScanResult r){
        BluetoothDevice dev = r.getDevice();
        String name = null;
        try { name = dev.getName(); } catch (SecurityException ignored){}
        List<ParcelUuid> uuids = r.getScanRecord() == null ? null : r.getScanRecord().getServiceUuids();
        boolean hr = (uuids != null && uuids.contains(HR_UUID))
          || (name != null && name.toLowerCase(Locale.US).contains("polar"));
        if (!hr || addrs.contains(dev.getAddress())) return;
        addrs.add(dev.getAddress());
        names.add((name == null || name.isEmpty() ? "Heart-rate sensor" : name) + "  ·  " + dev.getAddress());
        list.notifyDataSetChanged();
        if (picker != null) picker.setTitle("Choose your sensor");
      }
      @Override public void onScanFailed(int code){
        if (picker != null) picker.setTitle("The scan failed (" + code + ") — cancel and try again.");
      }
    };
    try { scanner.startScan(scanCb); }
    catch (SecurityException e){ picker.dismiss(); hintView.setText("Bluetooth is not allowed for the app."); return; }
    final ScanCallback mine = scanCb;
    ui.postDelayed(() -> {
      if (scanCb != mine) return;                // already stopped, or a newer scan runs
      stopScan();
      if (picker != null && picker.isShowing() && addrs.isEmpty())
        picker.setTitle("No sensor found — wet the electrodes, put the strap on, and try again.");
    }, SCAN_MS);
  }

  private void chooseSensor(String address){
    stopScan();
    if (!strapLive) return;
    FatigueChecks.configureStrap(this, address);
    hintView.setText("");
    phaseView.setText("Connecting to the sensor — put it on, get into position.");
    HrService.setBeatListener((bpm, rrMs) -> ui.post(() -> onBeats(bpm, rrMs)));
    HrService.setAccListener(frame -> ui.post(() -> onAcc(frame)));
    ui.removeCallbacks(tick);
    startTick();
    // Nobody held the service: this test started it, so this test lets go of it.
    if (!HrService.isRunning()) ownsLink = true;
    connect(address);
  }

  private void stopScan(){
    if (scanner != null && scanCb != null){
      try { scanner.stopScan(scanCb); } catch (Exception ignored){}
    }
    scanCb = null;
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] perms, int[] res){
    super.onRequestPermissionsResult(code, perms, res);
    if (code != REQ_BT || !strapLive) return;
    for (int r : res) if (r != PackageManager.PERMISSION_GRANTED){
      hintView.setText("Bluetooth was not allowed — the strap test cannot reach the sensor without it.");
      return;
    }
    pickSensor();
  }

  /* A manual result is a record of its own, saved now: leaving the screen afterwards loses
     nothing, and each one is a line in the log and in the day's manual_test cell. */
  private void saveManual(JSONObject strap, boolean poor){
    long now = System.currentTimeMillis();
    long at = strap.optLong("from", now);
    try {
      JSONObject rec = new JSONObject();
      rec.put("id", UUID.randomUUID().toString());
      rec.put("checkId", "manual");
      rec.put("label", "Manual test");
      rec.put("anchor", "manual");
      rec.put("offsetMin", 0);
      rec.put("test", false);
      rec.put("dueAt", 0);
      rec.put("at", at);
      rec.put("endedAt", now);
      rec.put("localDay", new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(at)));
      JSONObject steps = new JSONObject();
      steps.put("strap", strap);
      rec.put("steps", steps);
      FatigueChecks.addResult(this, rec);
      stageUpload(this, rec);
    } catch (Exception ignored){}
    sitting.add(new SimpleDateFormat("HH:mm", Locale.US).format(new Date(at)) + " — "
      + strap.optDouble("hr") + " bpm · " + strap.optDouble("rmssd") + " ms" + (poor ? " (unreliable)" : "")
      + (strap.has("position") ? " · " + positionLabel(strap.optString("position")) : ""));
  }

  /** This sitting's results, oldest first. */
  private void showSitting(){
    if (sitting.isEmpty()) return;
    add(text("THIS SITTING", 12, MUTED, true), 26).setLetterSpacing(0.1f);
    LinearLayout card = new LinearLayout(this);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setBackground(pill(SURFACE));
    card.setPadding(dp(16), dp(6), dp(16), dp(6));
    for (int i = sitting.size() - 1; i >= 0; i--){       // newest first
      TextView row = text(sitting.get(i), 16, i == sitting.size() - 1 ? TEXT : MUTED, i == sitting.size() - 1);
      row.setGravity(Gravity.START);
      row.setPadding(0, dp(8), 0, dp(8));
      card.addView(row);
    }
    addView(card, 8, false);
  }

  /** Two numbers side by side, each on its own card: value, unit, what it is. */
  private void statCards(String a, String aUnit, int aColor, String b, String bUnit, int bColor){
    LinearLayout row = new LinearLayout(this);
    row.setOrientation(LinearLayout.HORIZONTAL);
    row.addView(statCard(a, aUnit, aColor), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    View gap = new View(this);
    row.addView(gap, new LinearLayout.LayoutParams(dp(10), 1));
    row.addView(statCard(b, bUnit, bColor), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
    addView(row, 22, false);
  }

  private LinearLayout statCard(String value, String unit, int color){
    LinearLayout c = new LinearLayout(this);
    c.setOrientation(LinearLayout.VERTICAL);
    c.setGravity(Gravity.CENTER);
    c.setBackground(pill(SURFACE));
    c.setPadding(dp(10), dp(18), dp(10), dp(16));
    c.addView(text(value, 44, color, true));
    c.addView(text(unit, 13, MUTED, false));
    return c;
  }

  /** Stop listening; and if this test asked for the strap, give it back. */
  private void endStrap(){ endStrap(false); }

  /** keepLink: Auto chains another test on the same link, so the strap is not given back yet. */
  private void endStrap(boolean keepLink){
    stopScan();
    if (picker != null){ try { picker.dismiss(); } catch (Exception ignored){} picker = null; }
    strapLive = false; recording = false;
    ui.removeCallbacks(tick);
    HrService.setBeatListener(null);
    HrService.setAccListener(null);
    if (!keepLink) posture(false);     // Auto keeps it for the next test
    if (ownsLink && !keepLink){
      ownsLink = false;
      try {
        if (HrService.isRunning())
          startService(new Intent(this, HrService.class).setAction(HrService.ACTION_DISCONNECT));
      } catch (Exception ignored){}
    }
  }

  // ---- 2. PVT

  private void showPvt(){
    head("PVT");
    pvtShownAt = System.currentTimeMillis();
    add(text("Do the PVT on the computer now.\nTap Done when it is finished.", 17, MUTED, false), 22);
    button("Done", true, () -> {
      JSONObject r = status("done");
      try { r.put("askedAt", pvtShownAt); r.put("at", System.currentTimeMillis()); } catch (Exception ignored){}
      put("pvt", r); next();
    });
    button("Skip the PVT", false, () -> { put("pvt", status("skipped")); next(); });
  }

  // ---- 3. the fatigue question

  private void showQuestion(){
    head("");                        // the question brings its own title
    root.removeViewAt(root.getChildCount() - 1);
    boolean wake = !"sleep".equals(anchor);
    FatigueQuestion.buildQuestion(this, root, "How tired are you?",
      (label == null || label.isEmpty() ? "" : label + " — ") + "0 to 5.", FatigueQuestion.FATIGUE_LEVELS,
      wake ? "A note about the night (optional)" : "A note about the day (optional)",
      "Skip the question", new FatigueQuestion.Answer(){
        @Override public void onScore(int score, String note){
          JSONObject r = status("done");
          try { r.put("score", score); r.put("scale", FatigueQuestion.SCALE); r.put("note", note); r.put("at", System.currentTimeMillis()); } catch (Exception ignored){}
          put("question", r);
          if (!test){
            try {
              FatigueQuestion.stageRow(FatigueCheckActivity.this, score, note, day);
              UploadWorker.schedule(FatigueCheckActivity.this);
            } catch (Exception ignored){}   // staging failed: the record below still has it
          }
          next();
        }
        @Override public void onSkip(){ put("question", status("skipped")); next(); }
      });
  }

  // ---- 4. symptoms

  private void showSymptoms(){
    head("");                        // the question brings its own title
    root.removeViewAt(root.getChildCount() - 1);
    symptoms = new SymptomQuestion(this);
    symptoms.build(root, r -> { symptoms = null; put("symptoms", r); next(); });
  }

  // ---- the mouth or throat, on waking

  private void showThroat(){
    head("");                        // the question brings its own title
    root.removeViewAt(root.getChildCount() - 1);
    FatigueQuestion.buildQuestion(this, root, "How dry was your mouth or throat when you woke up?",
      (label == null || label.isEmpty() ? "" : label + " — ") + "0 to 5.", FatigueQuestion.THROAT_LEVELS,
      "A note (optional)", "Skip the question", new FatigueQuestion.Answer(){
        @Override public void onScore(int score, String note){
          JSONObject r = status("done");
          try { r.put("score", score); r.put("scale", FatigueQuestion.SCALE); r.put("note", note); r.put("at", System.currentTimeMillis()); } catch (Exception ignored){}
          put("throat", r); next();
        }
        @Override public void onSkip(){ put("throat", status("skipped")); next(); }
      });
  }

  // ------------------------------------------------------------------ the record

  /* Straight into the upload outbox, due 2 hours from now: the page may not be opened again
     for hours, and the check must still reach the server on time. The same row the page
     sends (pushFatigueLog) — the page stages it again when it collects it, same id, same file.
     A test never leaves the phone. */
  static void stageUpload(Context c, JSONObject r){
    if (r.optBoolean("test") || Outbox.url(c).isEmpty()) return;
    try {
      long at = r.optLong("at"), ended = r.optLong("endedAt", at);
      JSONObject row = new JSONObject();
      row.put("id", r.optString("id"));
      row.put("started", iso(at));
      row.put("ended", iso(ended));
      row.put("localDay", r.optString("localDay"));
      row.put("checkId", r.optString("checkId"));
      row.put("label", r.optString("label"));
      row.put("anchor", r.optString("anchor"));
      row.put("offsetMin", r.optInt("offsetMin"));
      row.put("column", column(r.optString("anchor"), r.optInt("offsetMin")));
      row.put("test", false);
      row.put("dueAt", r.optLong("dueAt"));
      row.put("steps", r.optJSONObject("steps"));
      Outbox.put(c, row.optString("id"), row.toString(), "fatigue", "checks", "audio-timer",
                 ended + Outbox.HOLD_MS);
      UploadWorker.scheduleDue(c);
    } catch (Exception ignored){}                        // the page stages it when it collects it
  }

  private static String iso(long ms){
    java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
    f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
    return f.format(new Date(ms));
  }

  /* The page's fcColumn(): "+5min", "+1h", "+1h30", "-1h30 sleep", "end of day" (the symptoms
     asked with the daily anxiety check, which hangs on the clock). */
  static String column(String anchor, int offsetMin){
    if ("manual".equals(anchor)) return "manual_test";
    if ("day".equals(anchor)) return "end of day";
    int m = Math.max(0, offsetMin);
    boolean sleep = "sleep".equals(anchor);
    String d = m < 60 ? m + "min" : (m / 60) + "h" + (m % 60 != 0 ? String.format(Locale.US, "%02d", m % 60) : "");
    return (sleep ? "-" : "+") + d + (sleep ? " sleep" : "");
  }

  /* Whatever was done is kept, whatever was not is said: a step never reached — the whole
     check skipped from the ring, or the screen closed half-way — reads "skipped". */
  private void finishCheck(){
    if (saved) return;
    save();
    finish();
  }

  private void save(){
    saved = true;
    endStrap();
    if (manual) return;                    // each result was saved as it came
    try {
      if (symptoms != null) results.put("symptoms", symptoms.result());
      for (String s : steps) if (!results.has(s)) results.put(s, status("skipped"));
      record.put("steps", results);
      record.put("endedAt", System.currentTimeMillis());
      FatigueChecks.addResult(this, record);
      stageUpload(this, record);
      Toast.makeText(this, title(throatOnly()) + " saved — it is in the app's log.", Toast.LENGTH_SHORT).show();
    } catch (Exception ignored){}
  }

  @Override
  public void onBackPressed(){
    // An alarm is answered, not backed out of — every screen has its Skip. A manual test is
    // no alarm: Back leaves it (a test in progress is dropped; finished ones are saved).
    if (manual) finishCheck();
  }

  @Override
  protected void onDestroy(){
    if (live == this) live = null;
    quiet();
    ui.removeCallbacksAndMessages(null);
    if (!saved && index >= 0) finishCheck();      // closed half-way: keep what was done
    else endStrap();
    super.onDestroy();
  }
}
