// One Cardio button: is it a run or a brisk walk, and what rings meanwhile. The phone's engine
// and the page's own code, on simulated heart rates (all numbers made up): see engine/engine.mjs.
import { engine } from './engine/engine.mjs';
import { pageOf } from './engine/page.mjs';
const ok = (n, c, got) => { console.log(c ? 'ok  ' : 'FAIL', n, c ? '' : JSON.stringify(got)); if (!c) process.exitCode = 1; };
const at = (bpm, sec, speed = 1.3) => Array(sec).fill('hr:' + bpm + ',' + speed);
const to = (a, b, sec, speed) => Array.from({ length: sec }, (_, i) => 'hr:' + Math.round(a + (b - a) * (i + 1) / sec) + ',' + (speed || 2.4));
const gap = sec => Array(sec).fill('gap');
const part = [...to(110, 162, 90), ...to(162, 109, 120, 1.1)];
const S = {
  walk: [...to(80, 112, 120, 1.3), ...Array(20).fill([...at(113, 12), ...at(106, 25)]).flat(), ...to(106, 95, 60, 1.5)],
  run: [...to(80, 110, 60), ...part, ...part.slice(0, 150), 'cool', ...part.slice(150), ...at(100, 60)],
  run5: [...to(80, 110, 60), ...Array(5).fill(part).flat(), 'cool', ...at(100, 60)],
  runLow: [...to(80, 110, 60), ...part, ...at(105, 20)],
  runHigh: [...to(80, 160, 60), ...at(166, 30)],
  under: [...to(80, 159, 100), ...at(159, 300), ...to(159, 90, 100)],
  justOn: [...to(80, 155, 100), ...at(160, 5), ...to(155, 90, 100)],
  touch: [...to(80, 155, 100), ...at(163, 3), ...to(155, 90, 100)],
  early: [...to(80, 110, 60), ...to(110, 150, 200), ...at(148, 30)],
  coolEarly: [...to(80, 110, 60), ...to(110, 140, 100), 'cool', ...to(140, 100, 90)],
  coolThenMax: [...to(80, 110, 60), ...to(110, 140, 100), 'cool', ...at(161, 10), ...to(160, 100, 90)],
  walkGap: [...at(113, 60), ...gap(40), ...at(104, 60), ...gap(20), ...at(112, 60)],
  runGap: [...to(80, 110, 60), ...to(110, 162, 90), ...gap(30), ...to(150, 109, 60), ...at(112, 10), ...gap(30), ...at(104, 10)],
  never: gap(60),
  low155: ['set:110,155,4', ...to(80, 156, 100), ...at(156, 5), ...to(156, 90, 90)]
};
const names = Object.keys(S), res = engine()(names.map(n => S[n].join(' '))), R = Object.fromEntries(names.map((n, i) => [n, res[i]]));
const page = pageOf(), kind = (n, o) => page(R[n].state, o).entry;
const kinds = n => R[n].rings.map(r => r[1]).join(' ');

ok('a walk crossing 110 forty times never rings', !R.walk.rings.length && R.walk.state.reachedMin, R.walk.rings);
let e = kind('walk');
ok('…and is filed as a walk: no parts, no cool down, no run speeds', e.activity === 'walk' &&
  !['parts', 'partsDetail', 'warmupSeconds', 'cooldownSeconds', 'reachKmh', 'restKmh', 'reachGpsSeconds', 'restGpsSeconds'].some(k => k in e), e);
const v = S.walk.slice(1).map(t => +t.split(',')[1]), kmh = v.reduce((a, b) => a + b) / v.length * 3.6;
ok('…its speed is distance over time from the first second to the last', e.walkKmh === Math.round(kmh * 10) / 10 && e.walkGpsSeconds >= v.length, [e.walkKmh, kmh, e.walkGpsSeconds, v.length]);
e = kind('run');
ok('a run: a ring at each high and each low', kinds('run') === 'ring ring ring ring', R.run.rings);
ok('…two whole parts, a warm-up, a cool down, its two speeds', e.activity === 'run' && e.parts === 2 && e.partsDetail.every(p => p.toMax > 60 && p.recovery > 60) &&
  e.warmupSeconds > 50 && e.cooldownSeconds > 50 && e.reachKmh > e.restKmh && !('walkKmh' in e), e);
ok('after the high, staying under the low sets the low alarm off', / low/.test(kinds('runLow')), R.runLow.rings);
ok('staying over the high sets the high alarm off, after the ring', /^ring high high/.test(kinds('runHigh')), R.runHigh.rings);
ok('five minutes at 159 of 160: a walk, silent', kind('under').activity === 'walk' && !R.under.rings.length, R.under.rings);
ok('160 held the 4 s of the alert delay: a run, and it rings', kind('justOn').activity === 'run' && kinds('justOn').startsWith('ring'), R.justOn.rings);
ok('163 for 3 s, a spike: a walk, silent', kind('touch').activity === 'walk' && !R.touch.rings.length && kind('touch').peakBpm === 163, R.touch.rings);
ok('the limit is the setting: 156 is a run at 155', page(R.low155.state, { settings: { max: 155 } }).entry.activity === 'run' && R.low155.rings.length > 0);
ok('a run stopped before the high: taken for a walk, silent', kind('early').activity === 'walk' && !R.early.rings.length, R.early.rings);
e = kind('early', { picks: ['run'] });
ok('…one tap makes it a run, with its part and its speed', e.activity === 'run' && e.parts === 1 && e.partsDetail[0].toMax === null && e.reachKmh > 0 && !('walkKmh' in e), e);
ok('…and back again leaves the walk as it was', (a => JSON.stringify({ ...a, id: 0, started: 0, ended: 0 }))(kind('early', { picks: ['run', 'walk'] })) ===
  (a => JSON.stringify({ ...a, id: 0, started: 0, ended: 0 }))(kind('early')));
let p = page(R.run5.state, { picks: ['walk'] });
ok('a run put right as a walk (false spike): a walk record, out of the runs compared', p.entry.activity === 'walk' && p.entry.walkKmh > 0 && !('parts' in p.entry) && !p.past.length, p);
p = page(R.run5.state);
ok('…a run of 5 parts left alone is in the runs compared, over its first 5', p.entry.parts === 5 && p.past.length === 1 && p.past[0].first === 5, p);
ok('…a run of fewer than 5 parts is not', page(R.run.state).past.length === 0);
ok('limits moved mid-run: kept on the run, never on a walk', page(R.run.state, { limitsMoved: true }).entry.limitsMoved === true && !('limitsMoved' in page(R.walk.state, { limitsMoved: true }).entry));
ok('Cool down before the high was reached: silent, a walk', !R.coolEarly.rings.length && kind('coolEarly').activity === 'walk', R.coolEarly.rings);
ok('…the high reached after it: a run', kind('coolThenMax').activity === 'run', R.coolThenMax);
ok('strap lost twice on a walk: silent, still a walk', !R.walkGap.rings.length && kind('walkGap').activity === 'walk', R.walkGap.rings);
ok('strap lost on a run: still a run, its alarms still there', kind('runGap').activity === 'run' && /low/.test(kinds('runGap')), R.runGap.rings);
ok('strap never there: silent, a walk with no peak', kind('never').activity === 'walk' && kind('never').peakBpm === 0 && !R.never.rings.length);
const old = { id: 'old', activity: 'walk', started: new Date().toISOString(), ended: new Date().toISOString(), walkKmh: 5, peakBpm: 159, maxBpm: 155 }, was = JSON.stringify(old);
ok('a session already in the log is left as it is', JSON.stringify(page(R.run.state, { log: [old] }).log[0]) === was);
