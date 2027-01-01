// The run's end screen, run on the page's own code: node scripts/test-runs.mjs [run.json]
// The numbers below are made up. RUN_HISTORY=file prints the screen for real runs instead.
import fs from 'node:fs';
const s = fs.readFileSync(new URL('../index.html', import.meta.url), 'utf8');
const cut = (a, b) => { const i = s.indexOf(a), j = s.indexOf(b, i); if (i < 0 || j < 0) throw new Error(a); return s.slice(i, j); };
const code = cut('  const avgOf = xs', '  const RUN_AVGS_KEEP') + cut('  const COMPARE_RUNS', "  $('avgClose')");
export function screen(e, pastRuns){
  const el = {}, $ = id => el[id] ||= { textContent: '', showModal(){} };
  const fmt = t => Math.floor(t / 60) + ':' + String(Math.floor(t % 60)).padStart(2, '0');
  new Function('$', 'fmt', 'pastRuns', 'e', code + ';showAverages(e)')($, fmt, pastRuns, e);
  return Object.fromEntries(Object.entries(el).map(([k, v]) => [k, String(v.textContent).replace(/\n/g, ' | ')]));
}
if (process.env.RUN_HISTORY){
  console.log(screen(JSON.parse(fs.readFileSync(process.argv[2], 'utf8')), JSON.parse(fs.readFileSync(process.env.RUN_HISTORY, 'utf8')).runs));
} else {
  const run = (started, reach, rest, max = 160) => ({ id: started, started, min: 110, max, reach, rest, kmh: 8, first: 5 });
  const now = (parts, more) => ({ id: 'now', started: '2027-01-10T10:00:00Z', minBpm: 110, maxBpm: 160, reachKmh: 8,
    partsDetail: parts.map(([toMax, recovery]) => ({ toMax, recovery })), ...more });
  const ok = (n, c, got) => { console.log(c ? 'ok  ' : 'FAIL', n, c ? '' : got); if (!c) process.exitCode = 1; };
  const old = run('2026-12-18T17:00:00Z', 100, 150), neu = run('2027-01-05T10:00:00Z', 100, 150);
  const five = (a, b) => Array(5).fill([a, b]);
  let r = screen(now(five(102, 148)), [neu]);
  ok('against a run timed as now', r.avgTop === 'Top 1 of 2' && /before: 1:40 .* 0:02 longer/.test(r.avgReachVs), r);
  r = screen(now(five(102, 148)), [old]);
  ok('an old run gains 4 s of climb and loses 4 s of rest', r.avgTop === 'Top 2 of 2' && /reach 1:44, rest 2:26/.test(r.avgLast), r);
  ok('the stored run is left as measured', old.reach === 100 && old.rest === 150);
  ok('other limits: says so', /^Not compared: no earlier run of 5 parts or more at 110–160 bpm \(the last one was at 110–155\)/.test(screen(now(five(1, 1)), [run('2027-01-05T10:00:00Z', 1, 1, 155)]).avgVs));
  ok('limits moved: says so', /range was changed/.test(screen(now(five(1, 1), { limitsMoved: true }), [neu]).avgVs));
  ok('high never reached: says so', /no climb reached 160/.test(screen(now(five(null, null)), [neu]).avgVs));
  r = screen(now([...five(100, 150), [400, 900], [500, 900]]), [neu]);
  ok('only the first 5 parts count', r.avgReach === '1:40' && r.avgRest === '2:30' && r.avgParts === '7' && /same/.test(r.avgReachVs), r);
  r = screen(now([[100, 150], [100, 150], [100, 150], [100, 150]]), [neu]);
  ok('fewer than 5 parts: no averages, says so', r.avgReach === '—' && r.avgRest === '—' && r.avgTop === '' && r.avgLast === '' && /^No averages: .* this run has 4/.test(r.avgVs), r);
  r = screen(now(five(102, 148)), [{ ...neu, first: undefined }]);
  ok('a stored run averaged over every part is not compared', r.avgTop === '' && /^Not compared: no earlier run of 5 parts/.test(r.avgVs), r);
}
