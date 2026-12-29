// The page's own record-keeping, cut out of index.html and fed the engine's frames.
import fs from 'node:fs';
export function pageOf(file = new URL('../../index.html', import.meta.url)){
  const s = fs.readFileSync(file, 'utf8');
  const cut = (a, b) => { const i = s.indexOf(a), j = s.indexOf(b, i); if (i < 0 || j < 0) throw new Error(a); return s.slice(i, j); };
  const code = cut('  const avgOf = xs', '  /* The runs from before this list') + cut('  function saveLog(){', '  // The runs are listed') +
    cut('  function logStart(){', '  /* RPE and the note') + cut('  function numbered(){', '\n') + '\n' + cut('  function applyNative(s){', '  function pushSettings');
  /** One session, as the phone lives it: start, the last live frame, the End tap, the closing frame. */
  return (state, o = {}) => new Function('o', 'state', `
    const store = {}, localStorage = { getItem: k => store[k] ?? null, setItem: (k, v) => store[k] = v, removeItem: k => delete store[k] };
    const NB = 5, NATIVE = true, UPLOAD_KEEP_DAYS = 10, settings = Object.assign({ min: 110, max: 160, delay: 4, hrmax: 189, resting: 57 }, o.settings);
    let sessLog = o.log || [], curSessionId = null, lastEndedId = null, walk = !!o.walk, maxSeen = false, nativeConnected, wantConnected, hr, phase = 'active',
      natElapsed, natPartEl, natReach, natRest, natGps, stage, cool, tIn, tBand, peak, partIn, reachedMin, outDir, alerting, outSince, parts = [], lastBattAt, lastPartsSig = '';
    const el = {}, $ = id => el[id] ||= {}, render = () => {}, renderPartsList = render, announce = render, spoken = String, pushLog = render, vaultSoon = render, paintKind = render;
    const setCur = id => curSessionId = id, elapsed = () => natElapsed, addPastRuns = render;
    ${code}
    logStart();
    applyNative({ ...state, phase: 'active', stage: 'reach', parts: state.parts.slice(0, -1) });
    if (o.limitsMoved) sessLog[sessLog.length - 1].limitsMoved = true;
    const id = logEnd();
    applyNative(state);
    for (const k of o.picks || []) pickKind(id, k);
    return { entry: sessLog.find(x => x.id === id), log: sessLog, past: pastRuns, kinds: typeof kinds === 'undefined' ? null : kinds };`)(o, state);
}
