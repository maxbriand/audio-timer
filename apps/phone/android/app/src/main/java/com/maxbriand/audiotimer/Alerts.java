package com.maxbriand.audiotimer;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

/**
 * Vibration and tone, natively. Both used to run in the WebView — the buzz
 * through a plugin call, the beep through WebAudio — so both went quiet
 * whenever the hidden page stopped being scheduled. Here they are driven
 * straight from the engine thread and answer to nothing else.
 *
 * The tone plays on the alarm stream on purpose: this is a warning you asked
 * for mid-run, so a silenced ringer should not swallow it.
 *
 * Reaching the range high is the exception ({@link #maxRing}, 2026-11-30): two short
 * beeps were easy to miss under a podcast, and a missed one kept the run going past the
 * high. It now rings for 10 s, through the Bluetooth headphones only (the media stream —
 * the alarm stream would also play from the phone in the pocket), with whatever was
 * playing (Spotify, AntennaPod…) paused for those 10 s through audio focus, and at a
 * volume of its own: the media volume is set to the ring volume for the ring and put
 * back after, so the ring is as loud on every run whatever the music was at.
 */
class Alerts {

    private static final int SAMPLE_RATE = 22050;
    private static final int PULSE_MS = 200, GAP_MS = 60;
    private static final int RAMP_MS = 4;               // clip the square-wave click

    // Same patterns and pitches the web version uses, so the app sounds the
    // same whichever shell it runs in.
    private static final long[] VIB_HIGH = { 0, 300, 120, 300, 120, 400 };
    private static final long[] VIB_LOW  = { 0, 600, 250, 600 };
    private static final long[] VIB_PART = { 0, 90, 70, 90 };

    static final int RING_MS = 10_000;
    private static final int FOCUS_WAIT_MS = 400;      // the player's fade-out before the first beep

    private final Context ctx;
    private volatile AudioTrack track;
    // The max ring in progress: the out-of-range buzz keeps quiet until it ends, or its
    // first repeat (4 s past the high) would cut it short.
    private volatile long ringUntil = 0;
    // Which ring owns the audio: each ring and each stop moves it on, so a ring that was
    // stopped never plays, and never puts back a volume a newer ring has set.
    private int gen = 0;
    private int savedVol = -1;
    private Object focus;                                // AudioFocusRequest (26+) or the listener

    Alerts(Context ctx) { this.ctx = ctx; }

    void buzz(String dir, boolean vib, boolean snd) {
        if (SystemClock.elapsedRealtime() < ringUntil) return;
        boolean high = "high".equals(dir);
        if (vib) vibrate(high ? VIB_HIGH : VIB_LOW);
        if (snd) tone(high ? 880 : 294, 3);
    }

    /** The range high reached: ring for `ms`, other audio paused, at `volPct` % of the
     *  media volume (0 keeps the volume as it is). The Test button calls it too, shorter. */
    void maxRing(boolean vib, boolean snd, int volPct, int ms) {
        ringUntil = SystemClock.elapsedRealtime() + ms;
        if (vib) {
            int n = Math.max(1, ms / 920);
            long[] p = new long[n * 4];
            for (int k = 0; k < n; k++) {
                p[k * 4] = k == 0 ? 0 : 460; p[k * 4 + 1] = 200; p[k * 4 + 2] = 60; p[k * 4 + 3] = 200;
            }
            vibrate(p);
        }
        if (snd) ringTone(volPct, ms);
    }

    void cancel() {
        ringUntil = 0;
        Vibrator v = vibrator();
        if (v != null) { try { v.cancel(); } catch (Exception e) { /* nothing playing */ } }
        stopTone();
    }

    private Vibrator vibrator() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                return vm == null ? null : vm.getDefaultVibrator();
            }
            return (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        } catch (Exception e) { return null; }
    }

    /** Pattern is [delay, on, off, on, …] — Android's waveform shape. */
    void vibrate(long[] pattern) {
        Vibrator v = vibrator();
        if (v == null || pattern.length == 0) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, -1));
            else v.vibrate(pattern, -1);
        } catch (Exception e) { /* vibrator busy or absent */ }
    }

    private void tone(final int freq, final int pulses) {
        stopTone();
        new Thread(() -> {
            AudioTrack t = null;
            try {
                short[] buf = square(freq, pulses);
                t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                    .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                    .setBufferSizeInBytes(buf.length * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
                t.write(buf, 0, buf.length);
                track = t;
                t.play();
                Thread.sleep(buf.length * 1000L / SAMPLE_RATE + 120);
            } catch (Exception e) {
                // A device that refuses the track must not take the vibration
                // (or the session) down with it.
            } finally {
                if (t != null) { try { t.release(); } catch (Exception e) { /* already released */ } }
                if (track == t) track = null;
            }
        }, "zone-tone").start();
    }

    private void stopTone() {
        AudioTrack t = track;
        track = null;
        if (t != null) { try { t.stop(); t.release(); } catch (Exception e) { /* already stopped */ } }
        synchronized (this) { gen++; }
        restoreAudio();
    }

    private void ringTone(final int volPct, final int ms) {
        stopTone();
        final int mine;
        synchronized (this) { mine = ++gen; }
        new Thread(() -> {
            AudioTrack t = null;
            try {
                takeAudio(volPct);
                Thread.sleep(FOCUS_WAIT_MS);
                short[] buf = ringBuf(660, ms);
                t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                    .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                    .setBufferSizeInBytes(buf.length * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
                t.write(buf, 0, buf.length);
                synchronized (this) {
                    if (gen != mine) return;             // stopped while the player faded out
                    track = t;
                }
                t.play();
                Thread.sleep(buf.length * 1000L / SAMPLE_RATE + 120);
            } catch (Exception e) {
                // A device that refuses the track must not take the session down with it.
            } finally {
                if (t != null) { try { t.release(); } catch (Exception e) { /* already released */ } }
                boolean last;
                synchronized (this) { last = gen == mine; }
                if (last) { if (track == t) track = null; restoreAudio(); }
            }
        }, "zone-ring").start();
    }

    /** Pause the other audio (transient focus: players pause, and resume once it is given
     *  back) and set the media volume to the ring's. */
    private synchronized void takeAudio(int volPct) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            if (focus == null) {
                if (Build.VERSION.SDK_INT >= 26) {
                    AudioFocusRequest r = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                        .setOnAudioFocusChangeListener(c -> { })
                        .build();
                    am.requestAudioFocus(r);
                    focus = r;
                } else {
                    AudioManager.OnAudioFocusChangeListener l = c -> { };
                    am.requestAudioFocus(l, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
                    focus = l;
                }
            }
            if (volPct > 0 && savedVol < 0) {
                savedVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                int top = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int v = Math.max(1, Math.min(top, Math.round(top * Math.min(volPct, 100) / 100f)));
                am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
            }
        } catch (Exception e) { /* no focus or no volume: the ring still plays */ }
    }

    /** The volume put back, then the focus: the player resumes at its own volume. */
    private synchronized void restoreAudio() {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            if (savedVol >= 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVol, 0);
        } catch (Exception e) { /* volume locked */ }
        savedVol = -1;
        try {
            if (focus != null) {
                if (Build.VERSION.SDK_INT >= 26 && focus instanceof AudioFocusRequest)
                    am.abandonAudioFocusRequest((AudioFocusRequest) focus);
                else am.abandonAudioFocus((AudioManager.OnAudioFocusChangeListener) focus);
            }
        } catch (Exception e) { /* already gone */ }
        focus = null;
    }

    /** Two beeps, then a pause, over and over for `ms`: 200 on, 60 off, 200 on, 460 off. */
    private short[] ringBuf(int freq, int ms) {
        int n = SAMPLE_RATE * ms / 1000;
        int cycle = SAMPLE_RATE * 920 / 1000, pulse = SAMPLE_RATE * PULSE_MS / 1000;
        int second = SAMPLE_RATE * (PULSE_MS + GAP_MS) / 1000;
        int halfPeriod = Math.max(1, SAMPLE_RATE / (freq * 2));
        int ramp = SAMPLE_RATE * RAMP_MS / 1000;
        short[] buf = new short[n];
        for (int i = 0; i < n; i++) {
            int c = i % cycle;
            int at = c < second ? c : c - second;          // position inside the first or the second beep
            if (at >= pulse) continue;
            double env = 1.0;
            if (at < ramp) env = at / (double) ramp;
            else if (at > pulse - ramp) env = (pulse - at) / (double) ramp;
            buf[i] = (short) (((i / halfPeriod) % 2 == 0 ? 9000 : -9000) * env);
        }
        return buf;
    }

    private short[] square(int freq, int pulses) {
        int slot = PULSE_MS + GAP_MS;
        int n = SAMPLE_RATE * pulses * slot / 1000;
        short[] buf = new short[n];
        int halfPeriod = Math.max(1, SAMPLE_RATE / (freq * 2));
        int ramp = SAMPLE_RATE * RAMP_MS / 1000;
        int pulseSamples = SAMPLE_RATE * PULSE_MS / 1000;
        int slotSamples = SAMPLE_RATE * slot / 1000;
        for (int i = 0; i < n; i++) {
            int at = i % slotSamples;
            if (at >= pulseSamples) continue;
            double env = 1.0;
            if (at < ramp) env = at / (double) ramp;
            else if (at > pulseSamples - ramp) env = (pulseSamples - at) / (double) ramp;
            buf[i] = (short) (((i / halfPeriod) % 2 == 0 ? 9000 : -9000) * env);
        }
        return buf;
    }
}
