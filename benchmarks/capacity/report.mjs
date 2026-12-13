import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {fileURLToPath} from 'node:url';
import {capacity, limits, plugins, summarize, validateWork, workload} from './metrics.mjs';

// Treat a saved result as untrusted input. Recompute the score from every tick and cross-check the matrix.
export function review(report) {
  const {mode, servers, builds, profiles, levels, repeats, trials} = report;
  assert.equal(report.schema, 1);
  assert.equal(report.complete, true, 'Incomplete suite');
  assert.ok(mode === 'capacity' || mode === 'smoke');
  const smoke = mode === 'smoke';
  assert.equal(repeats, smoke ? 1 : 3);
  assert.deepEqual(report.limits, limits);
  for (const list of [levels, profiles, servers]) {
    assert.ok(list.length > 0 && new Set(list).size === list.length);
  }
  assert.ok(servers.every(s => s === 'stock' || s === 'pillow'));
  assert.ok(profiles.every(p => p === 'mixed' || p === 'heavy'));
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
    const {ticks, warmup} = workload(smoke, players);
    for (let round=1; round<=repeats; round++) {
      const order = round%2 ? servers : [...servers].reverse();
      for (const profile of profiles) for (const engine of order) {
        const t = trials[index++];
        assert.deepEqual([t.engine,t.profile,t.round,t.players,t.ticks,t.warmup], [engine,profile,round,players,ticks,warmup]);
        assert.deepEqual(Object.keys(t.versions).sort(), [...plugins].sort());
        assert.deepEqual(t.versions, trials[0].versions);
        validateWork(t,t.work,t.moves,t.traffic);
        assert.deepEqual(t.metrics, summarize(t.rows,t.ticks));
      }
    }
  }
  const scores = {};
  if (!smoke) {
    for (const engine of servers) for (const profile of profiles) {
      scores[engine+'/'+profile] = capacity(levels, trials.filter(t => t.engine === engine && t.profile === profile), repeats);
    }
    assert.deepEqual(report.capacity, scores);
  } else assert.equal(report.capacity, undefined, 'A smoke run cannot establish capacity');
  return scores;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const data = JSON.parse(readFileSync(process.argv[2], 'utf8'));
  const scores = review(data);
  console.table(data.trials.map(t => ({
    server:t.engine, profile:t.profile, players:t.players, round:t.round, TPS:t.metrics.tps.toFixed(2),
    slowest100:t.metrics.min100tps.toFixed(2), p50:t.metrics.p50ms.toFixed(2),
    p95:t.metrics.p95ms.toFixed(2), p99:t.metrics.p99ms.toFixed(2), over50:t.metrics.over50ms,
    MiBPerTick:(t.work.bytes/t.ticks/1048576).toFixed(2), generated:t.work.generated,
    result:data.mode === 'smoke' ? 'check' : t.metrics.pass ? 'pass' : 'miss'
  })));
  if (data.mode === 'smoke') console.log('Smoke only. No capacity estimate.');
  else console.table(scores);
}
