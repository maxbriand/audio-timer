package com.maxbriand.audiotimer;

import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.os.Handler;
import android.os.SystemClock;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;

/* The real HrService and Alerts, one simulated second at a time (see engine.mjs). A scenario is
   one line of stdin: tokens in order, then the session is ended.
     set:min,max,delay   hr:N[,speed]  one second at N bpm (and a GPS fix at `speed` m/s)
     gap  one second without the strap   cool  the Cool down button   walk  start as the old walk
   One line out: {"rings": [[second, "high"|"low"|"ring"], …], "state": the closing frame}. */
public class Bench {
  static int now;
  static final List<String> rings = new ArrayList<>();
  static class Ears extends Alerts {
    Ears(Context c){ super(c); }
    @Override void vibrate(long[] p){
      rings.add("[" + now + ",\"" + (p.length > 6 ? "ring" : p[1] == 300 ? "high" : "low") + "\"]");
    }
  }
  static Object call(Object o, String m, Class<?>[] t, Object... a) throws Exception {
    Method x = HrService.class.getDeclaredMethod(m, t); x.setAccessible(true); return x.invoke(o, a);
  }
  static void set(Object o, String f, Object v) throws Exception {
    Field x = HrService.class.getDeclaredField(f); x.setAccessible(true); x.set(o, v);
  }
  static void run(String line) throws Exception {
    rings.clear(); now = 0; SystemClock.now = 1_000_000;
    HrService s = new HrService();
    set(s, "engine", new Handler()); set(s, "alerts", new Ears(s)); set(s, "lastTickAt", SystemClock.now);
    Field tf = HrService.class.getDeclaredField("tick"); tf.setAccessible(true);
    Runnable tick = (Runnable) tf.get(s);
    Class<?>[] act = {String.class, Intent.class};
    String[] tok = line.trim().split("\\s+");
    int min = 110, max = 160, delay = 4; boolean started = false, walk = false;
    for (String t : tok){
      if (t.startsWith("set:")){ String[] p = t.substring(4).split(","); min = Integer.parseInt(p[0]); max = Integer.parseInt(p[1]); delay = Integer.parseInt(p[2]); continue; }
      if (t.equals("walk")){ walk = true; continue; }
      if (!started){
        started = true;
        if (t.startsWith("hr:")) beat(s, t);
        call(s, "handle", act, HrService.ACTION_SESSION, new Intent().putExtra("start", true).putExtra("walk", walk)
          .putExtra("min", min).putExtra("max", max).putExtra("delay", delay).putExtra("hrmax", 189).putExtra("resting", 57)
          .putExtra("vib", true).putExtra("snd", false).putExtra("vol", 50));
      }
      if (t.equals("cool")){ call(s, "handle", act, HrService.ACTION_COOLDOWN, new Intent().putExtra("on", true)); continue; }
      SystemClock.now += 1000; now++;
      if (t.startsWith("hr:")) beat(s, t);
      tick.run();
    }
    call(s, "handle", act, HrService.ACTION_SESSION, new Intent().putExtra("start", false));
    System.out.println("{\"rings\":[" + String.join(",", rings) + "],\"state\":" + call(s, "state", new Class<?>[0]) + "}");
  }
  static void beat(HrService s, String t) throws Exception {
    String[] p = t.substring(3).split(",");
    call(s, "onHr", new Class<?>[]{byte[].class}, (Object) new byte[]{0, (byte) Integer.parseInt(p[0])});
    if (p.length > 1) call(s, "onFix", new Class<?>[]{Location.class}, new Location(Float.parseFloat(p[1])));
  }
  public static void main(String[] a) throws Exception {
    BufferedReader r = new BufferedReader(new InputStreamReader(System.in));
    for (String l; (l = r.readLine()) != null; ) if (!l.isBlank()) run(l);
  }
}
