import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {capacity, checkShutdown, limits, plugins, summarize, workload, validateCircuits, validateWork} from './metrics.mjs';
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
    ({...workload('capacity', players), round, metrics:{pass:players !== 8 || round !== 2}})));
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
  for (const n of [-4,0,2,5,260,NaN]) assert.throws(() => workload('capacity', n));
  for (const profile of ['mixed','heavy']) {
    const config = {...workload('smoke',4), profile};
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

test('Stress intensity stays within build height and is opt-in', () => {
  for (const n of [undefined,0,-1,1.1,161,Infinity,'8']) assert.throws(() => validateCircuits(['stress'],n));
  for (const n of [1,17,160]) validateCircuits(['heavy','stress'],n);
  assert.throws(() => validateCircuits(['mixed','heavy'],1));
});

test('The recorded stress baseline replays as three valid overloaded trials', () => {
  const file = new URL('../results/capacity_stress_i5_12600k.json', import.meta.url);
  const report = JSON.parse(readFileSync(file, 'utf8'));
  assert.deepEqual(review(report), {'pillow/stress':{sustainedThrough:null,firstMiss:16}});
  assert.equal(report.circuits, 38);
  assert.ok(report.trials.every(t => !t.metrics.pass && t.work.edges === 182400));
  report.trials[1].circuits--;
  assert.throws(() => review(report), /Circuit count changed/);
});

test('Stress requires every edge, plugin operation and farm mob even at 10 TPS', () => {
  const trial = {...workload('smoke',4), profile:'stress', circuits:17};
  const work = {players:4, ticks:100, hits:5, pulses:5, bytes:1, generated:20, transferred:12,
    pigs:48, edges:1700, queries:2100, edits:6400, logs:200};
  const moves = [99,100,100,98];
  const traffic = moves.map(() => ({sent:200, chunks:400, batches:20, streamed:50}));
  validateWork(trial, work, moves, traffic);
  for (const key of ['edges','pigs','queries','edits','logs']) {
    for (const value of [undefined,work[key]-1,work[key]+1])
      assert.throws(() => validateWork(trial, {...work,[key]:value}, moves, traffic));
  }
  const metrics = summarize(Array.from({length:100}, () => [99e6,100e6]),100);
  assert.deepEqual([metrics.tps,metrics.over50ms,metrics.pass],[10,100,false]);
});

test('Calibration uses the full warmup and rejects changed loads or a capacity claim', () => {
  const rows = sample(300);
  const trial = {players:4, warmup:300, ticks:300, round:1, engine:'pillow', profile:'stress', circuits:1,
    hostCpu:{cores:16,elapsedMs:15000,idleMs:100000},
    rows, metrics:summarize(rows,300), versions:Object.fromEntries(plugins.map(name => [name,'1'])),
    work:{players:4, ticks:300, hits:15, pulses:15, bytes:100, generated:20, transferred:37,
      pigs:48, edges:300, queries:1500, edits:19200, logs:600, threadCpuNs:3e9, processCpuNs:8e9},
    moves:[300,300,300,300], traffic:Array.from({length:4}, () => ({sent:600, chunks:200, batches:20, streamed:100}))};
  const report = {schema:1, complete:true, mode:'calibration', repeats:1, servers:['pillow'], levels:[4],
    profiles:['stress'], circuits:1, builds:{pillow:'a'.repeat(64)}, stockApi:'b'.repeat(64),
    pins:'c'.repeat(64), probe:'d'.repeat(64), limits, trials:[trial]};
  assert.deepEqual(review(report), {});
  for (const patch of [{circuits:2},{circuits:undefined},{mode:'capacity'},{mode:'smoke'},
    {mode:'unknown'},{capacity:{}},{trials:[{...trial,warmup:100}]}]) {
    assert.throws(() => review({...report,...patch}));
  }
  for (const patch of [{hostCpu:{...trial.hostCpu,cores:0}},{hostCpu:{...trial.hostCpu,idleMs:-1}},
    {work:{...trial.work,threadCpuNs:0}},{work:{...trial.work,processCpuNs:undefined}}]) {
    assert.throws(() => review({...report,trials:[{...trial,...patch}]}));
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
        ...workload('capacity',4), round, engine, profile:'heavy', rows, metrics:summarize(rows,1200),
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
