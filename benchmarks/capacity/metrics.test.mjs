import assert from 'node:assert/strict';
import test from 'node:test';
import {capacity, checkShutdown, limits, plugins, summarize, workload, validateWork} from './metrics.mjs';
import {review} from './report.mjs';

const sample = (length = 1200) => Array.from({length}, () => [12e6, 50e6]);

test('An early world save cannot substitute for shutdown or cause a false rejection', () => {
  const save = "Saving chunks for level 'ServerLevel[world]'/minecraft:overworld\n";
  const stop = 'CAPACITY_OK players=4\nStopping server\n';
  checkShutdown(save + stop + save);
  assert.throws(() => checkShutdown(save + stop));
  assert.throws(() => checkShutdown('CAPACITY_OK players=4\n' + save));
  assert.throws(() => checkShutdown('Stopping server\n' + save));
});

test('Wall time includes pauses and TPS cannot exceed the tick cap', () => {
  const rows = sample();
  assert.equal(summarize(rows, 1200).pass, true);
  assert.equal(summarize(rows.map(() => [10e6, 40e6]), 1200).tps, 20);
  const stalled = summarize(rows.map(() => [12e6, 60e6]), 1200);
  assert.equal(stalled.pass, false);
  assert.equal(stalled.p95ms, 12);
  assert.ok(stalled.tps < 17);
});

test('A stall across two fixed windows cannot hide in a healthy average', () => {
  const rows = sample();
  rows[99][1] += 160e6;
  rows[100][1] += 160e6;
  const result = summarize(rows, 1200);
  assert.ok(result.tps > 19.8 && result.min100tps < 19);
  assert.equal(result.pass, false);
});

test('Nearest ranks, over-budget ticks and invalid samples', () => {
  const rows = sample(100);
  for (let i=0; i<6; i++) rows[i][0] = 51e6;
  rows[0][0] = 80e6;
  const result = summarize(rows, 100);
  assert.deepEqual([result.over50ms, result.p95ms, result.p99ms, result.maxMs, result.pass], [6,51,51,80,false]);
  assert.throws(() => summarize(rows, 200));
  for (const bad of [[0,1], [NaN,1], [1,Infinity], [1], [-1,1]]) {
    rows[0] = bad;
    assert.throws(() => summarize(rows, 100));
  }
});

test('Incomplete, duplicate or smoke runs cannot establish capacity', () => {
  const levels = [4,8,16];
  const trials = levels.flatMap(players => [1,2,3].map(round =>
    ({...workload(false, players), round, metrics:{pass:players !== 8 || round !== 2}})));
  assert.deepEqual(capacity(levels,trials,3), {sustainedThrough:4, firstMiss:8});
  assert.throws(() => capacity(levels,trials.slice(1),3));
  assert.throws(() => capacity(levels,[trials[1],...trials.slice(1)],3));
  assert.throws(() => capacity(levels,trials.map(t => ({...t,ticks:100})),3));
  assert.throws(() => capacity(levels,trials,1));
  for (const t of trials) t.metrics.pass = true;
  assert.deepEqual(capacity(levels,trials,3), {sustainedThrough:16, firstMiss:null});
  trials[0].metrics.pass = false;
  assert.deepEqual(capacity(levels,trials,3), {sustainedThrough:null, firstMiss:4});
});

test('Every player and all scheduled plugin operations must be accounted for', () => {
  for (const n of [-4,0,2,5,260,NaN]) assert.throws(() => workload(false, n));
  for (const profile of ['mixed','heavy']) {
    const config = {...workload(true,4), profile};
    const work = {players:4, ticks:100, hits:5, pulses:5, bytes:1, generated:20, transferred:12,
      ...(profile === 'heavy' ? {queries:400, edits:1280, logs:40} : {queries:20, edits:64, logs:2})};
    const moves = [99,100,100,98];
    const clients = moves.map(() => ({sent:200, chunks:400, batches:20, streamed:50}));
    validateWork(config,work,moves,clients);
    for (const key in work) assert.throws(() => validateWork(config,{...work,[key]:0},moves,clients));
    assert.throws(() => validateWork(config,work,[100,0,100,100],clients));
    assert.throws(() => validateWork(config,work,moves,clients.slice(1)));
    for (const key in clients[0]) {
      const bad = structuredClone(clients);
      bad[0][key] = 0;
      assert.throws(() => validateWork(config,work,moves,bad));
    }
  }
});

test('Replay recomputes raw scores and rejects partial or mislabeled reports', () => {
  const builds = {stock:'a'.repeat(64), pillow:'b'.repeat(64)};
  const report = {
    schema:1, complete:true, mode:'capacity', levels:[4], profiles:['heavy'], repeats:3,
    servers:['stock','pillow'], builds, stockApi:builds.stock, pins:'c'.repeat(64), probe:'d'.repeat(64), limits,
    trials:[], capacity:{}
  };
  for (const round of [1,2,3]) {
    for (const engine of round === 2 ? ['pillow','stock'] : ['stock','pillow']) {
      const rows = sample();
      report.trials.push({
        ...workload(false,4), round, engine, profile:'heavy', rows, metrics:summarize(rows,1200),
        versions:Object.fromEntries(plugins.map(name => [name,'1'])),
        work:{players:4, ticks:1200, hits:60, pulses:60, bytes:100, generated:200, transferred:150,
          queries:4800, edits:15360, logs:480},
        moves:[1200,1200,1200,1200], traffic:Array.from({length:4}, () =>
          ({sent:1500, chunks:1000, batches:120, streamed:700}))
      });
      report.capacity[engine+'/heavy'] = {sustainedThrough:4,firstMiss:null};
    }
  }
  assert.deepEqual(review(report), report.capacity);
  for (const mutate of [
    r => r.complete = false, r => r.trials.pop(), r => r.trials.reverse(), r => r.limits.tps = 18,
    r => r.trials[0].rows[11][1] *= 200, r => r.trials[1].versions.WorldEdit = '2',
    r => r.trials[2].work.edits--, r => r.trials[3].traffic[2].sent--,
    r => r.trials[4].metrics.pass = false, r => r.capacity['stock/heavy'].sustainedThrough = 8
  ]) {
    const changed = structuredClone(report);
    mutate(changed);
    assert.throws(() => review(changed));
  }
});
