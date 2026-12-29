/* Runs the phone's session engine on the Mac: the real HrService.java and Alerts.java, compiled
   against the Android SDK, over a handful of stand-in Android classes (the SDK's own only
   throw). Time, beats and GPS fixes are simulated; Bluetooth, sound and MIUI are not there. */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
const here = new URL('.', import.meta.url).pathname;
const JAVA = path.join(here, '../../android/app/src/main/java/com/maxbriand/audiotimer');
const FAKES = {
  'android/os/SystemClock': 'public class SystemClock { public static long now; public static long elapsedRealtime(){ return now; } }',
  'android/os/Handler': `public class Handler { public Handler(){} public Handler(Looper l){}
    public boolean post(Runnable r){ r.run(); return true; } public boolean postDelayed(Runnable r, long ms){ return true; }
    public void removeCallbacks(Runnable r){} public void removeCallbacksAndMessages(Object o){} }`,
  'android/os/Looper': 'public class Looper {}',
  'android/location/Location': `public class Location { final float v; public Location(float v){ this.v = v; }
    public boolean hasSpeed(){ return true; } public boolean hasAccuracy(){ return true; } public float getAccuracy(){ return 5; } public float getSpeed(){ return v; } }`,
  'android/bluetooth/BluetoothGattCallback': 'public abstract class BluetoothGattCallback {}',
  'android/content/Intent': `public class Intent { final java.util.Map<String, Object> m = new java.util.HashMap<>(); public Intent(){} public Intent(Context c, Class<?> k){}
    public Intent putExtra(String k, boolean v){ m.put(k, v); return this; } public Intent putExtra(String k, int v){ m.put(k, v); return this; }
    public boolean hasExtra(String k){ return m.containsKey(k); } public String getStringExtra(String k){ return (String) m.get(k); }
    public boolean getBooleanExtra(String k, boolean d){ return (Boolean) m.getOrDefault(k, d); } public int getIntExtra(String k, int d){ return (Integer) m.getOrDefault(k, d); } }`,
  'android/content/Context': `public class Context { public Object getSystemService(String n){ return null; } public int checkSelfPermission(String p){ return 0; }
    public Context getApplicationContext(){ return this; }
    public SharedPreferences getSharedPreferences(String n, int m){ return (SharedPreferences) fake(SharedPreferences.class); }
    static Object fake(Class<?> c){ return java.lang.reflect.Proxy.newProxyInstance(c.getClassLoader(), new Class<?>[]{c}, (p, m, a) ->
      m.getReturnType().isInterface() ? fake(m.getReturnType()) : m.getReturnType() == boolean.class ? false : m.getReturnType() == int.class ? 0 : null); } }`,
  'android/app/Service': 'public class Service extends android.content.Context { }',
  'org/json/JSONObject': `public class JSONObject { public static final Object NULL = new Object(){ public String toString(){ return "null"; } };
    final java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
    public JSONObject put(String k, Object v){ m.put(k, v); return this; } public JSONObject put(String k, int v){ return put(k, (Object) v); }
    public JSONObject put(String k, long v){ return put(k, (Object) v); } public JSONObject put(String k, double v){ return put(k, (Object) v); }
    public JSONObject put(String k, boolean v){ return put(k, (Object) v); }
    public double optDouble(String k, double d){ return m.get(k) instanceof Number ? ((Number) m.get(k)).doubleValue() : d; }
    public double getDouble(String k){ return ((Number) m.get(k)).doubleValue(); } public String optString(String k){ return m.containsKey(k) ? "" + m.get(k) : ""; }
    public boolean isNull(String k){ return m.get(k) == null || m.get(k) == NULL; }
    static String s(Object v){ return v instanceof String ? "\\"" + v + "\\"" : "" + v; }
    public String toString(){ StringBuilder b = new StringBuilder("{"); for (var e : m.entrySet()) b.append(b.length() > 1 ? "," : "").append(s(e.getKey())).append(":").append(s(e.getValue())); return b + "}"; } }`,
  // The engine only parses its own list back, to push a copy: the text itself will do.
  'org/json/JSONArray': `public class JSONArray { final java.util.List<Object> l = new java.util.ArrayList<>(); String raw; public JSONArray(){} public JSONArray(String s){ raw = s; }
    public int length(){ return l.size(); } public Object remove(int i){ return l.remove(i); } public JSONArray put(Object o){ l.add(o); return this; }
    public JSONArray put(double o){ return put((Object) o); } public JSONArray put(int o){ return put((Object) o); }
    public JSONObject getJSONObject(int i){ return (JSONObject) l.get(i); } public JSONObject optJSONObject(int i){ return (JSONObject) l.get(i); }
    public String toString(){ if (raw != null) return raw; StringBuilder b = new StringBuilder("["); for (Object o : l) b.append(b.length() > 1 ? "," : "").append(JSONObject.s(o)); return b + "]"; } }`
};
/** Compiles once; returns scenarios[] → results[]. `src`: another folder holding HrService.java. */
export function engine(src = JAVA){
  const sdk = path.join(process.env.ANDROID_HOME || path.join(os.homedir(), 'Library/Android/sdk'), 'platforms');
  const jar = path.join(sdk, fs.readdirSync(sdk).filter(d => /^android-\d+$/.test(d)).sort((a, b) => a.slice(8) - b.slice(8)).pop(), 'android.jar');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'zone-engine-')), fakes = dir + '/fakes', out = dir + '/out', files = [];
  for (const [k, code] of Object.entries(FAKES)){
    const f = path.join(fakes, k + '.java');
    fs.mkdirSync(path.dirname(f), { recursive: true });
    fs.writeFileSync(f, 'package ' + path.dirname(k).replace(/\//g, '.') + ';\n' + code);
    files.push(f);
  }
  const opts = { stdio: ['pipe', 'pipe', 'pipe'], maxBuffer: 1 << 28 };
  // The app against the real SDK, the stand-ins and the bench apart: only the names must meet.
  const app = path.join(dir, 'app'), pkg = path.join(app, 'src');
  fs.mkdirSync(pkg, { recursive: true });
  fs.writeFileSync(pkg + '/R.java', 'package com.maxbriand.audiotimer; class R { static class mipmap { static int ic_launcher; } }');
  fs.writeFileSync(pkg + '/MainActivity.java', 'package com.maxbriand.audiotimer; class MainActivity {}');
  fs.writeFileSync(pkg + '/FatigueChecks.java', 'package com.maxbriand.audiotimer; class FatigueChecks { static double[] hrv(java.util.List<Float> chain){ return null; } }');
  execFileSync('javac', ['-nowarn', '-cp', jar, '-d', app + '/out', ...['R', 'MainActivity', 'FatigueChecks'].map(n => pkg + '/' + n + '.java'),
    ...['HrService', 'Alerts', 'NightTrack'].map(n => path.join(src, n + '.java'))], opts);
  execFileSync('javac', ['-nowarn', '-cp', jar, '-d', out, ...files], opts);
  execFileSync('javac', ['-nowarn', '-cp', [out, app + '/out', jar].join(':'), '-d', out, here + 'Bench.java'], opts);
  const cp = [out, app + '/out', jar].join(':');
  return lines => execFileSync('java', ['-cp', cp, 'com.maxbriand.audiotimer.Bench'],
    { ...opts, input: lines.join('\n') + '\n' }).toString().trim().split('\n').map(l => JSON.parse(l));
}
