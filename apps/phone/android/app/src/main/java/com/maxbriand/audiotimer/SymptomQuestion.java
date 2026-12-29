package com.maxbriand.audiotimer;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

/*
 * The symptoms step (Maxime, 2026-12-28): headache, dry eyes, tired or
 * painful eyes — asked by the checks that already ring (the fatigue checks and the midnight anxiety check), because
 * the buttons he had to think of tapping on Home stayed empty. It replaces those buttons and
 * the fatigue checks' single "Eyes" question, which asked about the same eyes.
 *
 * One screen, one tap per symptom, how it is right now, on the 0–5 scale decided for the eyes
 * on 2026-10-06 — its words made to fit them all, and always on screen. The first button
 * answers everything at once: "Nothing to report" is a zero each, and once something is rated
 * it says the rest is nothing. A symptom left alone when the screen is saved has NO value:
 * blank is "not answered", 0 is "nothing", and the two are never mixed.
 *
 * The answer, `steps.symptoms` of a check's record:
 *   {status: "done", scale: 5, headache: 2, dryEyes: 0, …, at}   — only the answered keys
 *   {status: "skipped"}
 *
 * Its first evening it asked "Eye pain" and "Tired eyes" apart (keys eyePain, tiredEyes); he
 * finds they come to the same, so they are one question with a key of its own. Answers given
 * under the two old keys stay as they are, everywhere.
 */
final class SymptomQuestion {
  static final String[] KEYS = {"headache", "dryEyes", "tiredPainfulEyes"};
  private static final String[] NAMES = {"Headache", "Dry eyes", "Tired or painful eyes"};
  private static final String[] LEVELS = {
    "Nothing",
    "I notice it, not uncomfortable",
    "Uncomfortable, but it doesn't change what I do",
    "I need extra breaks, but I can keep going",
    "I have to cut screen time or switch tasks",
    "I have to stop and close my eyes" };
  static final int SCALE = LEVELS.length - 1;

  /** The step is over: its result, answered or skipped. */
  interface Done { void onDone(JSONObject result); }

  private final Context c;
  private final int[] picked = new int[KEYS.length];      // -1: not answered
  private final Button[][] cells = new Button[KEYS.length][LEVELS.length];
  private Button main, partial;

  SymptomQuestion(Context c){ this.c = c; java.util.Arrays.fill(picked, -1); }

  private int dp(int v){ return FatigueQuestion.dp(c, v); }

  private int answered(){
    int n = 0;
    for (int v : picked) if (v >= 0) n++;
    return n;
  }

  /** What was tapped so far; "skipped" when nothing was. */
  JSONObject result(){
    JSONObject r = new JSONObject();
    try {
      if (answered() == 0) return r.put("status", "skipped");
      r.put("status", "done");
      r.put("scale", SCALE);
      for (int i = 0; i < KEYS.length; i++) if (picked[i] >= 0) r.put(KEYS[i], picked[i]);
      r.put("at", System.currentTimeMillis());
    } catch (Exception ignored){}
    return r;
  }

  private TextView text(String s, int size, int color, boolean bold, int gravity){
    TextView t = new TextView(c);
    t.setText(s);
    t.setTextSize(size);
    t.setTextColor(color);
    t.setGravity(gravity);
    if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
    return t;
  }

  private GradientDrawable pill(int color, int radius){
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(color);
    bg.setCornerRadius(dp(radius));
    return bg;
  }

  private Button wide(LinearLayout root, int height, int top, Runnable r){
    Button b = new Button(c);
    b.setAllCaps(false);
    b.setStateListAnimator(null);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT, dp(height));
    lp.setMargins(0, dp(top), 0, 0);
    b.setLayoutParams(lp);
    b.setOnClickListener(v -> r.run());
    root.addView(b);
    return b;
  }

  /** Filled into `root`, under whatever heading the check put there. */
  void build(LinearLayout root, final Done cb){
    root.addView(text("Any of these right now?", 24, FatigueQuestion.TEXT, true, Gravity.CENTER));

    StringBuilder words = new StringBuilder();
    for (int l = 0; l < LEVELS.length; l++) words.append(l == 0 ? "" : "\n").append(l).append("  ").append(LEVELS[l]);
    TextView legend = text(words.toString(), 13, FatigueQuestion.MUTED, false, Gravity.START);
    LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
      LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    llp.setMargins(0, dp(10), 0, 0);
    root.addView(legend, llp);

    for (int i = 0; i < KEYS.length; i++){
      final int s = i;
      TextView name = text(NAMES[i], 16, FatigueQuestion.TEXT, true, Gravity.START);
      LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
      nlp.setMargins(0, dp(12), 0, dp(4));
      root.addView(name, nlp);
      LinearLayout row = new LinearLayout(c);
      row.setOrientation(LinearLayout.HORIZONTAL);
      for (int l = 0; l < LEVELS.length; l++){
        final int level = l;
        Button b = new Button(c);
        b.setText(String.valueOf(l));
        b.setTextSize(17);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        b.setContentDescription(NAMES[i] + " " + l + ", " + LEVELS[l]);
        // Tapping the picked level again takes the answer back.
        b.setOnClickListener(v -> { picked[s] = picked[s] == level ? -1 : level; paint(); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        if (l > 0) lp.setMargins(dp(6), 0, 0, 0);
        row.addView(b, lp);
        cells[i][l] = b;
      }
      root.addView(row, new LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    main = wide(root, 58, 22, () -> {
      for (int i = 0; i < picked.length; i++) if (picked[i] < 0) picked[i] = 0;
      cb.onDone(result());
    });
    main.setTextSize(18);
    main.setTypeface(Typeface.DEFAULT_BOLD);
    main.setTextColor(FatigueQuestion.BG);
    main.setBackground(pill(FatigueQuestion.TEXT, 14));
    partial = wide(root, 48, 8, () -> cb.onDone(result()));
    partial.setTextSize(15);
    partial.setTextColor(FatigueQuestion.MUTED);
    partial.setBackgroundColor(Color.TRANSPARENT);
    paint();
  }

  private void paint(){
    for (int i = 0; i < cells.length; i++) for (int l = 0; l < cells[i].length; l++){
      boolean on = picked[i] == l;
      cells[i][l].setBackground(pill(on ? FatigueQuestion.ACCENT : FatigueQuestion.SURFACE, 12));
      cells[i][l].setTextColor(on ? FatigueQuestion.BG : FatigueQuestion.TEXT);
      cells[i][l].setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }
    int n = answered();
    main.setText(n == 0 ? "Nothing to report" : n < KEYS.length ? "Save — the rest is nothing" : "Save");
    partial.setText(n == 0 ? "Skip" : "Save — leave the rest blank");
    partial.setVisibility(n == KEYS.length ? android.view.View.INVISIBLE : android.view.View.VISIBLE);
  }
}
