package com.maxbriand.audiotimer;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/*
 * The anxiety check's hour has come: put it on the screen.
 *
 * Same shape as FatigueCheckReceiver — a receiver may not start an activity from the
 * background, so the ring is a full-screen notification built and posted by Ring: on a
 * locked or dark phone Android opens AnxietyCheckActivity itself, on a phone in use it is a
 * heads-up with the alarm sound, one tap away.
 */
public class AnxietyCheckReceiver extends BroadcastReceiver {
  static final String CHANNEL = "anxiety-check";
  static final int NOTIF_ID = Ring.ID_ANXIETY_CHECK;   // ids live in Ring: one per ring

  static final String EXTRA_TEST = "ringTest";

  @Override
  public void onReceive(Context c, Intent intent){
    if (intent.getBooleanExtra(EXTRA_TEST, false)){       // ⚙'s Test: AnxietyCheck.ringTest
      show(c, System.currentTimeMillis(), true);
      return;
    }
    if (!AnxietyCheck.on(c)) return;                      // switched off since it was armed
    long due = AnxietyCheck.nextAt(c);
    AnxietyCheck.fire(c, due == 0 || due > System.currentTimeMillis() ? System.currentTimeMillis() : due);
  }

  static void show(Context c, long dueAt, boolean test){
    Intent full = AnxietyCheckActivity.intent(c, dueAt, test);
    PendingIntent fullPi = PendingIntent.getActivity(c, 5, full,
      PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    // The ring's notification: Ring keeps it non-ongoing (MIUI drops ongoing ones), alarm sound.
    Notification.Builder b = Ring.builder(c, CHANNEL, "Anxiety check");
    b.setContentTitle(test ? "Anxiety check — test" : "Anxiety check")
     .setContentText("Today, overall, did you feel tense or worried?")
     .setContentIntent(fullPi)
     .setFullScreenIntent(fullPi, true);
    Ring.post(c, NOTIF_ID, b);
  }
}
