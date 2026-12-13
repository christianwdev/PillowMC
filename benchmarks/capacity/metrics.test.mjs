import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {capacity, checkShutdown, limits, plugins, sampleMix, stackPlugins, summarize, workload, validateCircuits, validateFeeders, validateWork} from './metrics.mjs';
import {inInitialView,loadSwarm,matchedPacing,reviewSwarm,scoreSwarm,swarmOrder} from './swarm-report.mjs';
import {review} from './report.mjs';

const sample = (length = 1200) => Array.from({length}, () => [12e6, 50e6]);

test('Workload concentration requires multiple substantial categories and enough samples', () => {
  const counts = {redstone:400,hoppers:300,entities:200,edits:100};
  assert.equal(sampleMix(counts).distributed,true);
  assert.equal(sampleMix({...counts,redstone:401}).distributed,false);
  assert.equal(sampleMix({...counts,redstone:399}).distributed,false);
  assert.equal(sampleMix({...counts,edits:1,other:99}).distributed,false);
  for (const bad of [{},{redstone:-1},{redstone:1.5},{unknown:10}]) assert.throws(()=>sampleMix(bad));
});

test('The original 41-plugin calibration is distributed and cannot count as a capacity run', () => {
  const file = new URL('../results/capacity_full_balanced_profile_i5_12600k.json', import.meta.url);
  const report = JSON.parse(readFileSync(file,'utf8'));
  assert.deepEqual(review(report),{});
  const mix = sampleMix(report.trials[0].samples);
  assert.equal(mix.distributed,true);
  assert.equal(mix.substantial,5);
  assert.throws(()=>review({...report,sampled:false}));
  assert.throws(()=>review({...report,mode:'capacity'}));
});

test('The merged build triggers the concentration warning without changing the workload', () => {
  const load = name => JSON.parse(readFileSync(new URL('../results/'+name,import.meta.url)));
  const profile = load('capacity_full_balanced_profile_m21_i5_12600k.json');
  const full = load('capacity_full_balanced_i5_12600k.json');
  assert.deepEqual(review(profile),{});
  assert.equal(profile.mode,'calibration');
  for (const key of ['builds','runner','probe','fullProbe','pins','fullPins','dependencies','profiles','levels','limits'])
    assert.deepEqual(profile[key],full[key],key);
  const mix = sampleMix(profile.trials[0].samples);
  assert.equal(mix.total,4485);
  assert.equal(mix.substantial,3);
  assert.equal(mix.distributed,false);
  assert.equal(mix.largest,mix.shares.hoppers);
});

test('All balanced starts replay with full-stack activity and per-station throughput', () => {
  const file = new URL('../results/capacity_full_balanced_i5_12600k.json', import.meta.url);
  const report = JSON.parse(readFileSync(file,'utf8'));
  assert.deepEqual(review(report),{'pillow/balanced':{sustainedThrough:null,firstMiss:40}});
  assert.ok(report.trials.every(t=>t.work.hoppers===5130 && t.work.scans===48000 && t.work.payments===2400));
  assert.equal(report.schema,2);
  const missing=structuredClone(report);
  delete missing.trials[0].feeders;
  assert.throws(()=>review(missing),/stations/);
  assert.throws(()=>review({...report,schema:1}));
  report.trials[2].work.transferred=5130*120-1;
  assert.throws(()=>review(report),/throughput/);
});

test('A fast station cannot conceal a starved hopper, including the single barrel-fed line', () => {
  const stations = [Array(513).fill(150),Array(513).fill(120)];
  const total = 513*270;
  validateFeeders(8,1200,stations,total);
  assert.throws(()=>validateFeeders(8,1200,stations,total+1),/totals/);
  assert.throws(()=>validateFeeders(8,1200,stations.slice(1),total),/stations/);
  assert.throws(()=>validateFeeders(8,1200,[stations[0],[]],total),/counts/);
  for (const index of [0,256,512]) {
    const changed=structuredClone(stations);
    changed[1][index]--;
    changed[1][1]++;
    assert.throws(()=>validateFeeders(8,1200,changed,total),/Individual hopper/);
  }
});

test('Balanced gameplay verifies work independently of the stress circuit setting', () => {
  const config = {...workload('smoke',4),profile:'balanced'};
  const work = {players:4,ticks:100,hits:5,pulses:5,bytes:1,generated:10,transferred:5130,
    queries:400,edits:51200,logs:200,edges:200,pigs:128,scans:400,hoppers:513};
  const moves = [99,100,100,98];
  const clients = moves.map(()=>({sent:200,chunks:400,batches:20,streamed:50}));
  validateWork(config,work,moves,clients);
  for (const key of ['queries','edits','logs','edges','pigs','scans','hoppers','transferred'])
    assert.throws(()=>validateWork(config,{...work,[key]:work[key]-1},moves,clients));
  assert.throws(()=>validateWork({...config,circuits:2},work,moves,clients));
});

test('Shared bot test rejects missing views, movement, broadcasts and client overload', () => {
  const t = {clients:[{viewMs:500,joinMs:50,initial:473,uniqueView:473,chunks:533,batches:25,
    spawn:[0,-60,0],centers:[[0,0],[2,0]],deliveries:{'walk-0-1-end':10}}],
    times:Array.from({length:10},(_,i)=>[i*20,i*1000]),schedule:Array.from({length:200},(_,i)=>i*50)};
  const metrics = scoreSwarm(t,1,200);
  assert.equal(metrics.tps,20);
  const report = {complete:true,players:1,view:10,smoke:true,rounds:1,steps:200,engines:['calcite'],
    builds:{calcite:'a'.repeat(64)},trials:[{...t,metrics,round:1,engine:'calcite'}]};
  reviewSwarm(report);
  assert.throws(()=>reviewSwarm({...report,complete:false}));
  for (const mutate of [s=>s.clients[0].uniqueView--,s=>s.clients[0].deliveries={},
    s=>s.clients[0].centers.pop(),s=>s.schedule.pop(),s=>s.times[1][0]++,s=>s.clients[0].chunks=473,
    s=>s.schedule=s.schedule.map(n=>n+55)]) {
    const d=structuredClone(t);
    mutate(d);
    assert.throws(()=>scoreSwarm(d,1,200));
  }
});

test('Initial views cover exactly the 473 chunks around each spawn, including negative coordinates', () => {
  for (const spawn of [[0,-60,0],[-0.5,-60,16],[16.5,-60,-17]]) {
    let chunks = 0;
    for (let x=-16;x<=16;x++) for(let z=-16;z<=16;z++) if (inInitialView(spawn,x,z)) chunks++;
    assert.equal(chunks,473);
  }
  assert.equal(inInitialView([-0.5,-60,16],-12,1),true);
  assert.equal(inInitialView([-0.5,-60,16],11,1),false);
  assert.equal(inInitialView([0,-60,0],8,10),false);
});

test('Pacing control rotates the same binaries, preserves the defaults and rejects mislabeled runs', () => {
  const engines=['calcite','pillow'];
  const orders=[1,2,3].map(i=>swarmOrder(engines,i,true));
  for (let i=0;i<3;i++) assert.equal(new Set(orders.map(o=>JSON.stringify(o[i]))).size,3);
  assert.throws(()=>swarmOrder(['calcite'],1,true));
  const t = {clients:[{viewMs:1000,joinMs:50,initial:473,uniqueView:473,chunks:533,batches:25,
    initialBatches:Array.from({length:20},(_,i)=>[i===0?9:i===19?14:25,50*(i+1)]),
    spawn:[0,-60,0],centers:[[0,0],[2,0]],deliveries:{'walk-0-1-end':10}}],
    times:Array.from({length:10},(_,i)=>[i*20,i*1000]),schedule:Array.from({length:200},(_,i)=>i*50)};
  const metrics=scoreSwarm(t,1,200);
  const report={complete:true,players:1,view:10,smoke:true,rounds:1,steps:200,engines,comparePacing:true,
    builds:{calcite:'a'.repeat(64),pillow:'b'.repeat(64)},
    trials:orders[0].map(config=>({...structuredClone(t),metrics,round:1,...config}))};
  reviewSwarm(report);
  assert.deepEqual(report.trials[2].pacing,matchedPacing);
  for(const mutate of [
    r=>r.trials[2].pacing['chunk-send-boost']=4,
    r=>r.trials[0].pacing=matchedPacing,
    r=>r.trials[1].clients[0].initialBatches.pop(),
    r=>r.trials[2].clients[0].initialBatches[0][0]++,
    r=>r.trials[1].clients[0].initialBatches.at(-1)[1]++,
    r=>r.trials[2].clients[0].initialBatches.splice(0,2,[34,100]),
    r=>r.trials.pop(),r=>r.comparePacing=false
  ]) {
    const broken=structuredClone(report);
    mutate(broken);
    assert.throws(()=>reviewSwarm(broken));
  }
});

test('The default and pacing-control walks replay from the recorded endpoints and chat receipts', () => {
  for (const [name,count] of [['capacity_swarm_100_i5_12600k.json.gz',9], ['capacity_swarm_100_ryzen_9900x.json.gz',6]]) {
    const report=loadSwarm(new URL('../results/' + name,import.meta.url));
    assert.deepEqual(report.engines,['calcite','pillow']);
    assert.equal(report.trials.length,count);
    assert.equal(report.trials.filter(t=>t.pacing).length,count-6);
    assert.ok(report.trials.every(t=>t.metrics.delivered===30000));
    report.trials.reverse();
    assert.throws(()=>reviewSwarm(report));
  }
});

test('The Ryzen 9 9900X 41-plugin calibrated Stock vs PillowMC profile replays cleanly', () => {
  const file = new URL('../results/capacity_full_balanced_profile_ryzen_9900x.json', import.meta.url);
  const report = JSON.parse(readFileSync(file,'utf8'));
  assert.deepEqual(review(report),{});
  assert.equal(report.trials.length,2);
  for (const trial of report.trials) {
    const mix = sampleMix(trial.samples);
    assert.equal(mix.distributed,true);
    assert.ok(mix.substantial>=4);
  }
});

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

test('Full stack uses unique pinned plugin JARs and retains the seven core plugins', () => {
  assert.deepEqual(stackPlugins(), plugins);
  assert.throws(() => stackPlugins('other'));
  const names = stackPlugins('full');
  assert.ok(names.length >= 40);
  assert.deepEqual(names.slice(0,plugins.length),plugins);
  assert.equal(new Set(names.map(n => n.toLowerCase())).size,names.length);
  const pins = Object.values(JSON.parse(readFileSync(new URL('./full.lock.json',import.meta.url),'utf8')));
  assert.equal(new Set(pins.map(p => p.sha512)).size,pins.length);
  assert.equal(new Set(pins.map(p => p.slug)).size,pins.length);
  for (const pin of pins) {
    assert.match(pin.slug,/^[a-z0-9.-]+$/);
    assert.match(pin.sha512,/^[a-f0-9]{128}$/);
    assert.ok(pin.url.startsWith('https://cdn.modrinth.com/data/'+pin.project+'/versions/'+pin.release+'/'));
    assert.ok(pin.url.endsWith('.jar'));
  }
});

test('Full plugin transactions must match the measured player and station schedules', () => {
  const config = {...workload('smoke',8), stack:'full', profile:'heavy'};
  const actions = {payments:40, skillXp:40, questChecks:40, tabUpdates:40, holograms:10, menus:8};
  const work = {players:8, ticks:100, hits:10, pulses:10, bytes:1, generated:20, transferred:24,
    pigs:12, edges:0, queries:800, edits:2560, logs:80,...actions};
  const moves = Array(8).fill(100);
  const clients = moves.map(() => ({sent:200, chunks:400, batches:20, streamed:50}));
  validateWork(config,work,moves,clients);
  for (const [key,count] of Object.entries(actions)) {
    for (const value of [undefined,count-1,count+1])
      assert.throws(() => validateWork(config,{...work,[key]:value},moves,clients));
  }
  assert.throws(() => validateWork({...config,stack:'core'}, work, moves, clients));
});

test('Both full-stack calibration traces replay with matching stack and login settings', () => {
  const file = new URL('../results/capacity_full_calibration_i5_12600k.json', import.meta.url);
  const report = JSON.parse(readFileSync(file,'utf8'));
  assert.deepEqual(review(report), {});
  assert.deepEqual(report.servers,['stock','pillow']);
  assert.equal(report.stack,'full');
  assert.equal(report.settle,100);
  for (const mutate of [
    r => r.stack = 'core', r => r.trials[0].stack = 'core', r => r.trials[1].settle = 0,
    r => r.fullPins = undefined, r => r.fullProbe = undefined,
    r => delete r.trials[0].versions.AuraSkills, r => delete r.trials[1].hooks.Quests,
    r => r.trials[0].hooks.TAB.pendingTasks = -1, r => r.trials[1].work.payments--
  ]) {
    const changed = structuredClone(report);
    mutate(changed);
    assert.throws(() => review(changed));
  }
});

test('The recorded full server baseline requires all three overloaded starts', () => {
  const file = new URL('../results/capacity_full_stress_i5_12600k.json', import.meta.url);
  const report = JSON.parse(readFileSync(file,'utf8'));
  assert.deepEqual(review(report), {'pillow/stress':{sustainedThrough:null,firstMiss:16}});
  assert.equal(report.circuits,24);
  assert.equal(report.stack,'full');
  assert.ok(report.trials.every(t => !t.metrics.pass && t.work.edges === 115200 && t.work.menus === 192));
  report.trials.pop();
  assert.throws(() => review(report));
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
