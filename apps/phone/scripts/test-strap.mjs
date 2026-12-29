// Contact and strap-check rules, run on the page's own code: node scripts/test-strap.mjs
// The 19:16 values are Maxime's strap on 2026-12-28, wrongly shown as "no contact — ECG flat".
import fs from 'node:fs';
const s = fs.readFileSync(new URL('../index.html', import.meta.url), 'utf8');
const cut=(a,b)=>{const i=s.indexOf(a),j=s.indexOf(b,i);if(i<0||j<0)throw a;return s.slice(i,j)};
let now=1e6; const D={now:()=>now};
const m=new Function('Date',"let ecgBuf=[];"+cut("  const HR_SILENT = 1.5","  // Posture from the gravity")+cut("  const CHECK_STEPS","  let chk = null")+cut("  function rrRejects","  function strapShow")+
 "return {strapVerdict,lost:(p,ref,beat)=>{ecgBuf=Array(180).fill(0);ecgBuf[90]=p;ecgRef=ref;lastBeatAt=beat;return ecgLost()}}")(D);
const ok=(n,c)=>{console.log(c?'ok  ':'FAIL',n);if(!c)process.exitCode=1};
for(const [p,ref] of [[1722,9820],[1623,8663],[1403,7089]]){
 ok(`19:16 ${p}/${ref}, beats arriving -> on skin`,!m.lost(p,ref,now-900));
 ok(`${p}/${ref}, no beat for 4 s -> lost`,m.lost(p,ref,now-4000)); }
ok('strap off: 60 µV, no beat',m.lost(60,1900,now-4000));
const RR=[769,801,885,846,790,822,860,777];
const run=(amp,hit=()=>1)=>{const pk=[],ecg=[];let i=0;for(let t=800;t<=30000;t+=820)if(hit(t))pk.push({t,on:true,rr:[RR[i++%8]]});
 // intervals must add up: 820 ms average
 for(let t=0;t<30000;t+=250)ecg.push({t,p2p:amp(t)});return m.strapVerdict({from:0,to:30000,pk,ecg})};
const V=[9820,8663,7837,7089];
let r=run(t=>t<8000?V[t/2000|0]:1500);ok('spike in the still phase, then 1500 -> good',r.v==='good');
r=run(t=>t>20000&&t<26000?V[(t-20000)/1500|0]:1700);ok('spike on moving, beats regular -> good',r.v==='good');
r=run(t=>t>20000&&t<26000?60:1700,t=>t<20000||t>26000);ok('beats lost + flat -> unstable',r.v==='unstable');
r=run(()=>1700,t=>t<5000);ok('beats gone -> none',r.v==='none');
