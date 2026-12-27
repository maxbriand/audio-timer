package com.maxbriand.audiotimer;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
  // Set by ShakeService's full-screen intent: this launch exists to thaw a frozen WebView
  // so a queued night-time shake can land, so it must show over the keyguard. Every other
  // launch clears the flags again — the app has no business over the lock screen otherwise.
  static final String EXTRA_WAKE_FOR_SHAKE = "wakeForShake";
  /* Set by the wake-up alarm's "I'm up" — as a direct activity launch, because Android 12
     forbids a notification action that trampolines through a receiver. */
  static final String EXTRA_WAKE_UP = "wakeUp";

  private void applyWakeUp(Intent intent){
    if (intent == null || !intent.getBooleanExtra(EXTRA_WAKE_UP, false)) return;
    WakeAlarm.up(this, System.currentTimeMillis());
    android.app.NotificationManager nm =
      (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    if (nm != null) nm.cancel(WakeAlarmReceiver.NOTIF_ID);
    intent.removeExtra(EXTRA_WAKE_UP);
  }

  private void applyWakeFlags(Intent intent){
    boolean wake = intent != null && intent.getBooleanExtra(EXTRA_WAKE_FOR_SHAKE, false);
    if (Build.VERSION.SDK_INT >= 27){
      setShowWhenLocked(wake);
      setTurnScreenOn(wake);
    }
  }

  @Override
  protected void onNewIntent(Intent intent){
    super.onNewIntent(intent);
    applyWakeFlags(intent);
    applyWakeUp(intent);
  }

  @Override
  public void onResume(){
    super.onResume();
    // A fatigue check left half-way for another app is still waiting: back to it.
    FatigueCheckActivity.bringBack(this);
  }

  @Override
  public void onCreate(Bundle savedInstanceState) {
    applyWakeFlags(getIntent());
    applyWakeUp(getIntent());
    registerPlugin(ShakeWatchPlugin.class);
    registerPlugin(LogUploadPlugin.class);
    registerPlugin(MelatoninAlarmPlugin.class);
    registerPlugin(WalkAlarmPlugin.class);
    registerPlugin(ZoneServicePlugin.class);
    registerPlugin(WakeAlarmPlugin.class);
    registerPlugin(PhoneUsagePlugin.class);
    registerPlugin(FatigueChecksPlugin.class);
    registerPlugin(AnxietyCheckPlugin.class);
    registerPlugin(VaultPlugin.class);
    registerPlugin(ArmedAlarmsPlugin.class);
    super.onCreate(savedInstanceState);
    /* Back steps back inside the page — out of a sheet, Settings, the log, a sub-page — and
       leaves the app only from the main screen. Without this Android finished the activity on
       the first Back, wherever you were (2026-11-16). The page pushes a history entry for
       everything it opens on top (see "Android Back" in index.html). */
    getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true){
      @Override public void handleOnBackPressed(){
        android.webkit.WebView wv = getBridge() != null ? getBridge().getWebView() : null;
        if (wv != null && wv.canGoBack()){ wv.goBack(); return; }
        setEnabled(false);
        getOnBackPressedDispatcher().onBackPressed();
        setEnabled(true);
      }
    });
    // Android 13+ hides the shake-watch notification unless this is granted. The service
    // runs either way — the notification is just how the night-time watch stays honest.
    if (Build.VERSION.SDK_INT >= 33
        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
    }
  }
}
