import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {gunzipSync} from 'node:zlib';

// The control changes only Calcite's outbound pacing. Keep its default run
// and rotate all three positions so no configuration always goes first.
export const matchedPacing = {'chunk-send-cap':64,'chunk-send-multiplier':1,'chunk-send-boost':1,'chunk-send-batches':1};
export function swarmOrder(engines, round, control) {
  if (!control) return (round%2 ? engines : [...engines].reverse()).map(engine=>({engine}));
  assert.deepEqual(engines,['calcite','pillow'],'Pacing comparison requires both servers in default order');
  const runs = [{engine:'calcite'}, {engine:'pillow'}, {engine:'calcite',pacing:matchedPacing}];
  return [...runs.slice(round-1), ...runs.slice(0,round-1)];
}

export function inInitialView(spawn,x,z) {
  const dx = Math.max(0,Math.abs(x-Math.floor(spawn[0]/16))-2);
  const dz = Math.max(0,Math.abs(z-Math.floor(spawn[2]/16))-2);
  return dx*dx+dz*dz < 100;
}

export function destination(spawn,index,step) {
  const angle = index * Math.PI*(3-Math.sqrt(5));
  const dist = 0.21585*step;
  return [spawn[0]+Math.cos(angle)*dist,spawn[1],spawn[2]+Math.sin(angle)*dist];
}

// Evaluate identical external observations. Neither engine exposes its internal tick timer here.
export function scoreSwarm({clients,times,schedule},players,steps) {
  assert.equal(clients.length,players);
  assert.equal(schedule.length,steps);
  const messages = [];
  for (let i=0;i<players;i++) {
    for (let s=1+(i*19)%180;s<=steps;s+=200) messages.push('walk-'+i+'-'+s+'-end');
  }
  const delivery = [], views = [], drift = [];
  for (let i=0; i<steps; i++) {
    assert.ok(Number.isFinite(schedule[i]) && (i===0 || schedule[i]>schedule[i-1]));
    drift.push(Math.abs(schedule[i]-i*50));
  }
  for (const [i,c] of clients.entries()) {
    assert.ok(Number.isFinite(c.viewMs) && c.viewMs>0);
    assert.ok(Number.isFinite(c.joinMs) && c.joinMs>0 && (!i || c.joinMs>clients[i-1].joinMs));
    assert.equal(c.uniqueView,473,'Incomplete initial view');
    assert.ok([c.chunks,c.batches,c.initial].every(Number.isSafeInteger));
    assert.ok(c.batches>0 && c.initial>=473 && c.chunks>c.initial,'Incomplete chunk stream for '+i);
    assert.equal(c.spawn.length,3);
    assert.equal(c.spawn[1],-60,'Unexpected flat surface');
    const [x,,z] = destination(c.spawn,i,steps);
    assert.ok(c.centers.length>1);
    assert.deepEqual(c.centers.at(-1),[Math.floor(x/16),Math.floor(z/16)],'Walk endpoint for '+i);
    views.push(c.viewMs);
    assert.equal(Object.keys(c.deliveries).length,messages.length);
    for (const key of messages) {
      const elapsed = c.deliveries[key];
      assert.ok(Number.isFinite(elapsed) && elapsed>=0, 'Missing broadcast '+key+' for '+i);
      delivery.push(elapsed);
    }
  }
  const steady = times.filter(([,elapsed])=>elapsed>=0 && elapsed<=steps*50);
  assert.ok(steady.length>=3,'Too few time broadcasts');
  for (let i=1;i<steady.length;i++) {
    assert.ok(steady[i][0]-steady[i-1][0]===20 && steady[i][1]>steady[i-1][1],'Missing time broadcast');
  }
  const first = steady[0], last = steady.at(-1);
  assert.ok(first[1]<=2000 && last[1]>=steps*50-2000,'Clock does not span the walk');
  const tps = Math.min(20,1000*(last[0]-first[0])/(last[1]-first[1]));
  const pct = (items,p) => items.sort((a,b)=>a-b)[Math.ceil(items.length*p)-1];
  assert.ok(pct(drift,.95)<50,'Client driver fell behind');
  return {tps,lastJoinMs:clients.at(-1).joinMs,viewP50ms:pct(views,.5),viewP95ms:pct(views,.95),chatP95ms:pct(delivery,.95),
    delivered:delivery.length,clientDriftP95ms:pct(drift,.95),chunks:clients.reduce((n,c)=>n+c.chunks,0)};
}

export function reviewSwarm(data) {
  const {players,view,rounds,steps,engines,trials,smoke} = data;
  assert.equal(data.complete,true);
  assert.equal(view,10);
  assert.equal(typeof smoke,'boolean');
  assert.equal(rounds,smoke?1:3);
  assert.equal(steps,smoke?200:600);
  assert.ok(Number.isInteger(players) && players>=1 && players<=100);
  assert.ok(engines.length && new Set(engines).size===engines.length);
  if (data.comparePacing !== undefined) assert.equal(typeof data.comparePacing,'boolean');
  assert.equal(trials.length,rounds*(engines.length + (data.comparePacing ? 1 : 0)));
  assert.deepEqual(Object.keys(data.builds).sort(),[...engines].sort());
  assert.equal(new Set(Object.values(data.builds)).size,engines.length);
  let at=0;
  for(let round=1;round<=rounds;round++) for(const {engine,pacing} of swarmOrder(engines,round,data.comparePacing)) {
    assert.ok(['calcite','pillow'].includes(engine));
    assert.match(data.builds[engine],/^[a-f0-9]{64}$/);
    const t=trials[at++];
    assert.deepEqual([t.engine,t.round,t.pacing],[engine,round,pacing]);
    if (data.comparePacing) for (const c of t.clients) {
      assert.ok(c.initialBatches.length>0 && c.initialBatches.length<=c.batches);
      let chunks=0, last=0;
      for (const [count,ms] of c.initialBatches) {
        assert.ok(Number.isSafeInteger(count) && count>0 && Number.isFinite(ms) && ms>=last);
        if (engine==='pillow' || pacing) assert.ok(count<=25,'Chunk batch exceeded client request');
        chunks+=count;
        last=ms;
      }
      assert.equal(chunks,473);
      assert.equal(last,c.viewMs);
    }
    assert.deepEqual(t.metrics,scoreSwarm(t,players,steps));
  }
}

export function loadSwarm(file) {
  const bytes = readFileSync(file);
  const data = JSON.parse(bytes[0]===0x1f && bytes[1]===0x8b ? gunzipSync(bytes,{maxOutputLength:64*1024*1024}) : bytes);
  reviewSwarm(data);
  return data;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const data = loadSwarm(process.argv[2]);
  console.table(data.trials.map(t=>({server:t.pacing?'calcite-paced':t.engine,round:t.round,
    ...Object.fromEntries(Object.entries(t.metrics).map(([key,v])=>[key,Number(v.toFixed(3))]))})));
}
