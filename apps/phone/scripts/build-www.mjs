/* Assemble www/ — the web assets Capacitor bundles into the APK.
 *
 * The repo root stays the source of truth: it is what GitHub Pages serves, so nothing here
 * may edit those files in place. This copies them into www/ and applies the two changes the
 * native shell needs, leaving the hosted PWA untouched.
 */
import { mkdir, readFile, readdir, writeFile, copyFile, rm } from 'node:fs/promises';
import { homedir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const WWW = join(ROOT, 'www');

// sw.js is deliberately absent: inside the APK every asset is already local, so a service
// worker adds nothing and its network-first page fetch would just stall each cold start
// against a localhost origin that serves from the bundle anyway.
const ASSETS = [
  'manifest.webmanifest',
  'icon-192.png',
  'icon-512.png',
  'icon-maskable-512.png'
];

await rm(WWW, { recursive: true, force: true });
await mkdir(WWW, { recursive: true });

let html = await readFile(join(ROOT, 'index.html'), 'utf8');

// Registering the worker would be harmless but pointless, and it keeps a second cache of the
// app around that can answer with a stale build after an APK upgrade. Drop it in the native
// build only — the hosted PWA still needs it to work offline.
const swLine = /\n[^\n]*serviceWorker[^\n]*register\('\.\/sw\.js'\)[^\n]*\n/;
if (!swLine.test(html)) throw new Error('service-worker registration line not found in index.html');
html = html.replace(swLine, '\n');

// The Live page's BLE bridge (native/ble.js → native-ble.js): the WebView has no Web
// Bluetooth, so inside the shell GATT rides the Capacitor plugin. Bundled and referenced
// in the native build only; the hosted PWA keeps talking navigator.bluetooth itself.
// It must load BEFORE the app script so window.NativeH10 exists when the page boots.
const { build } = await import('esbuild');
await build({
  entryPoints: [join(ROOT, 'native', 'ble.js')],
  bundle: true,
  minify: true,
  format: 'iife',
  outfile: join(WWW, 'native-ble.js')
});
html = html.replace('<script>', '<script src="native-ble.js"></script>\n<script>');

await writeFile(join(WWW, 'index.html'), html);
for (const a of ASSETS) await copyFile(join(ROOT, a), join(WWW, a));

// The averages of the runs already on the Mac, for the end screen's comparison (addPastRuns in
// index.html). Personal data: only ever in www/, which is not committed. No records, no file.
const CARDIO = process.env.CARDIO_DIR || join(homedir(), 'Documents/Body/sources/self-monitoring/cardio-sessions');
const mean = xs => { xs = xs.filter(v => typeof v === 'number' && isFinite(v));
  return xs.length ? xs.reduce((a, b) => a + b, 0) / xs.length : null; };
const runs = [], FIRST = 5;
for (const f of (await readdir(CARDIO).catch(() => [])).filter(f => /^\d{4}-\d\d-\d\d\.json$/.test(f)))
  for (const e of JSON.parse(await readFile(join(CARDIO, f), 'utf8')).sessions || []){
    // As runAvgs in index.html: the first FIRST parts only, and no row for a shorter run.
    const all = e.partsDetail || [], d = all.slice(0, FIRST), reach = mean(d.map(p => p.toMax)), rest = mean(d.map(p => p.recovery));
    if (e.activity === 'walk' || !e.ended || e.limitsMoved || all.length < FIRST || (reach == null && rest == null)) continue;
    runs.push({ id: e.id, started: e.started, min: e.minBpm, max: e.maxBpm, reach, rest, first: FIRST,
      kmh: typeof e.reachKmh === 'number' ? e.reachKmh : null });
  }
runs.sort((a, b) => Date.parse(a.started) - Date.parse(b.started));
if (runs.length) await writeFile(join(WWW, 'run-history.json'), JSON.stringify({ upTo: runs.at(-1).id, first: FIRST, runs }));
console.log(runs.length + ' past runs bundled for the comparison');

console.log(`www/ built — index.html + native-ble.js + ${ASSETS.length} assets`);
