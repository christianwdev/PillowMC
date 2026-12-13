import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {capacity, limits, sampleMix, stackPlugins, summarize, validateCircuits, validateFeeders, validateWork, workload} from './metrics.mjs';

// Treat a saved result as untrusted input. Recompute the score from every tick and cross-check the matrix.
export function review(report) {
  const {mode, servers, builds, profiles, levels, repeats, trials} = report;
  assert.ok([1,2].includes(report.schema));
  assert.equal(report.complete, true, 'Incomplete suite');
  const plugins = stackPlugins(report.stack);
  if (report.stack === 'full') {
    assert.ok([0,100].includes(report.settle), 'Invalid pre-login interval');
    for (const digest of [report.fullPins, report.fullProbe]) assert.match(digest, /^[0-9a-f]{64}$/);
  } else {
    assert.ok(report.settle === undefined || report.settle === 0);
    assert.equal(report.fullPins, undefined);
    assert.equal(report.fullProbe, undefined);
  }
  assert.equal(repeats, mode === 'capacity' ? 3 : 1);
  assert.deepEqual(report.limits, limits);
  for (const list of [levels, profiles, servers]) {
    assert.ok(list.length > 0 && new Set(list).size === list.length);
  }
  assert.ok(servers.every(s => s === 'stock' || s === 'pillow'));
  assert.ok(profiles.every(p => ['mixed','heavy','stress','balanced'].includes(p)));
  if (report.sampled) {
    assert.equal(mode,'calibration');
    assert.match(report.classifier,/^[0-9a-f]{64}$/);
  }
  validateCircuits(profiles, report.circuits);
  assert.deepEqual(Object.keys(builds).sort(), [...servers].sort());
  assert.equal(new Set(Object.values(builds)).size, servers.length);
  for (const digest of [report.pins, report.stockApi, report.probe, ...Object.values(builds)])
    assert.match(digest, /^[0-9a-f]{64}$/);
  if (servers.includes('stock')) assert.equal(builds.stock, report.stockApi);
  assert.equal(trials.length, levels.length * repeats * profiles.length * servers.length);
  let index = 0, last = 0;
  for (const players of levels) {
    assert.ok(players > last);
    last = players;
    const {ticks, warmup} = workload(mode, players);
    for (let round=1; round<=repeats; round++) {
      const order = round%2 ? servers : [...servers].reverse();
      for (const profile of profiles) for (const engine of order) {
        const t = trials[index++];
        assert.equal(t.stack, report.stack, 'Plugin stack changed');
        assert.equal(t.settle, report.settle, 'Pre-login interval changed');
        assert.equal(t.circuits, profile === 'stress' ? report.circuits : undefined, 'Circuit count changed');
        assert.deepEqual([t.engine,t.profile,t.round,t.players,t.ticks,t.warmup], [engine,profile,round,players,ticks,warmup]);
        assert.deepEqual(Object.keys(t.versions).sort(), [...plugins].sort());
        assert.deepEqual(t.versions, trials[0].versions);
        if (t.stack === 'full' || t.hooks !== undefined) {
          assert.deepEqual(Object.keys(t.hooks).sort(), [...plugins].sort());
          for (const {listeners,pendingTasks} of Object.values(t.hooks)) {
            assert.ok([listeners,pendingTasks].every(n => Number.isSafeInteger(n) && n >= 0));
          }
        }
        validateWork(t,t.work,t.moves,t.traffic);
        if (report.schema===2 && profile==='balanced') validateFeeders(players,ticks,t.feeders,t.work.transferred);
        else assert.equal(t.feeders,undefined);
        if (report.sampled) sampleMix(t.samples);
        else assert.equal(t.samples,undefined);
        if (t.hostCpu !== undefined) {
          const {cores,elapsedMs,idleMs} = t.hostCpu;
          assert.ok(Number.isSafeInteger(cores) && cores > 0 && Number.isFinite(elapsedMs) && elapsedMs > 0);
          assert.ok(Number.isSafeInteger(idleMs) && idleMs >= 0 && t.work.threadCpuNs > 0);
        }
        assert.deepEqual(t.metrics, summarize(t.rows,t.ticks));
      }
    }
  }
  const scores = {};
  if (mode === 'capacity') {
    for (const engine of servers) for (const profile of profiles) {
      scores[engine+'/'+profile] = capacity(levels, trials.filter(t => t.engine === engine && t.profile === profile), repeats);
    }
    assert.deepEqual(report.capacity, scores);
  } else assert.equal(report.capacity, undefined, 'A short run cannot establish capacity');
  return scores;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const data = JSON.parse(readFileSync(process.argv[2], 'utf8'));
  const scores = review(data);
  console.log('Plugin stack', data.stack ?? 'core', '('+stackPlugins(data.stack).length+' plugins)');
  console.table(data.trials.map(t => ({
    server:t.engine, profile:t.profile, players:t.players, circuits:t.profile==='balanced'?2:t.circuits ?? 0, round:t.round, TPS:t.metrics.tps.toFixed(2),
    slowest100:t.metrics.min100tps.toFixed(2), p50:t.metrics.p50ms.toFixed(2),
    p95:t.metrics.p95ms.toFixed(2), p99:t.metrics.p99ms.toFixed(2), over50:t.metrics.over50ms,
    MiBPerTick:(t.work.bytes/t.ticks/1048576).toFixed(2), generated:t.work.generated,
    result:data.mode === 'capacity' ? (t.metrics.pass ? 'pass' : 'miss') : 'check'
  })));
  if (data.trials.every(t => t.hostCpu)) console.table(data.trials.map(t => ({
    server:t.engine, profile:t.profile, players:t.players, round:t.round,
    threadCpuMsPerTick:(t.work.threadCpuNs/t.ticks/1e6).toFixed(2),
    jvmCpuMsPerTick:(t.work.processCpuNs/t.ticks/1e6).toFixed(2),
    hostIdlePct:(100*t.hostCpu.idleMs/t.hostCpu.cores/t.hostCpu.elapsedMs).toFixed(1)
  })));
  if (data.stack === 'full') console.table(data.trials.map(t => ({
    server:t.engine, profile:t.profile, players:t.players, round:t.round,
    listeners:Object.values(t.hooks).reduce((n,h) => n+h.listeners,0),
    pendingTasks:Object.values(t.hooks).reduce((n,h) => n+h.pendingTasks,0),
    paymentPairs:t.work.payments, xpAwards:t.work.skillXp, questChecks:t.work.questChecks,
    tabUpdates:t.work.tabUpdates, holograms:t.work.holograms, menus:t.work.menus
  })));
  if (data.profiles.includes('balanced')) console.table(data.trials.filter(t=>t.profile==='balanced').map(t=>({
    server:t.engine, players:t.players, round:t.round, hoppers:t.work.hoppers, transferred:t.work.transferred,
    itemsPerSecond:(t.work.transferred*1e9/t.metrics.elapsedNs).toFixed(1),
    pigs:t.work.pigs, scans:t.work.scans, edits:t.work.edits, edges:t.work.edges
  })));
  if (data.sampled) console.table(data.trials.map(t=>{
    const {total,shares,distributed}=sampleMix(t.samples);
    return {server:t.engine,profile:t.profile,players:t.players,total,distributed,
      ...Object.fromEntries(Object.entries(shares).map(([k,v])=>[k,(v*100).toFixed(1)+'%']))};
  }));
  if (data.mode !== 'capacity') console.log(data.mode + ' only. No capacity estimate.');
  else console.table(scores);
}
