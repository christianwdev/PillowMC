import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

function median(values) {
  assert.equal(values.length, 3, 'Expected three independent runs');
  assert.ok(values.every(value => Number.isFinite(value) && value > 0), 'Invalid sample');
  return values.sort((a, b) => a - b)[1];
}

export function aotSeries(aot, aotSmall) {
  assert.equal(aot.cpu, 'AMD Ryzen 9 9900X 12-Core Processor');
  assert.match(aot.java[1], /Temurin-25\.0\.5\.1\+2 /);
  assert.equal(aot.warmup_radius_chunks, 32);
  assert.deepEqual(aot.order, ['vector', 'standard', 'bundled-aot', 'classpath-aot', 'classpath']);
  const {bundled, classpath} = aot.caches;
  const hashes = [aot.jar_sha256, aot.native_sha256, bundled.sha256, classpath.sha256];
  for (const hash of hashes) assert.match(hash, /^[0-9a-f]{64}$/);
  assert.equal(new Set(hashes).size, hashes.length);
  for (const cache of [bundled, classpath]) {
    for (const key of ['linked_classes', 'method_profiles', 'bytes'])
      assert.ok(Number.isSafeInteger(cache[key]) && cache[key] > 0);
    assert.ok(Number.isFinite(cache.training_s) && cache.training_s > 0);
  }
  const series = {cache:{
    classes:bundled.linked_classes, profiles:bundled.method_profiles, mib:bundled.bytes / 1048576
  }};
  const allCpus = Array.from({length:24}, (_, i) => i);
  for (const cpu of ['many', 'one']) {
    const group = series[cpu] = {ready:{}, save:{}};
    for (const engine of aot.order) {
      const {forward, reverse} = aot[cpu][engine];
      const centers = [1000000,1004096,1008192,1012288];
      let ready = 0, warmup = 0;
      for (const pass of [forward, reverse]) {
        assert.equal(pass.engine, engine);
        assert.equal(pass.mode, 'pillow-pregen-disk');
        assert.equal(pass.seed, '114862964781274189');
        assert.equal(pass.threads, cpu === 'many' ? 16 : 1);
        assert.deepEqual(pass.cpus, cpu === 'many' ? allCpus : [pass === forward ? 3 : 9]);
        assert.deepEqual(pass.windows.map(w => w.center), centers.map(c => [c,c]));
        centers.reverse();
        for (const w of pass.windows) {
          assert.equal(w.chunks, cpu === 'many' ? 16641 : 4225);
          assert.ok(Number.isSafeInteger(w.target_sectors) && w.target_sectors >= w.chunks);
        }
        for (const stage of [pass.stages.ready, pass.stages.warmup])
          assert.ok(Number.isFinite(stage.wall_s) && stage.wall_s > 0);
        ready += pass.stages.ready.wall_s;
        warmup += pass.stages.warmup.wall_s;
      }
      group.ready[engine] = ready / 2;
      group.save[engine] = (ready + warmup) / 2;
    }
  }
  // Saved-world runs have no spawn warmup and use three-start medians.
  series.small = {ready:{}};
  for (const engine of ['standard', 'bundled-aot', 'classpath-aot']) {
    series.small.ready[engine] = median(aotSmall[engine].map(run => {
      assert.deepEqual(run.cpus, [3,9]);
      assert.equal(run.still_loaded, 0);
      for (const key of ['idle','256','1024','released']) {
        const sample = run.kib[key];
        assert.equal(sample.processes, 1);
        assert.ok(sample.rss >= sample.pss && sample.pss >= sample.uss && sample.uss > 0);
      }
      return run.startup_s;
    }));
  }
  return series;
}

// This later two-engine trial has its own affinity and order. Keep its samples
// separate from the four-engine chart and the pregeneration calculator.
export function generationPair(results, original, compression) {
  assert.equal(results.builds.pillow, compression.hashes.candidate);
  assert.equal(results.builds.calcite, original.assets.calcite.sha256);
  assert.equal(results.seed, original.seed);
  const series = {one:{}, many:{}};
  for (const cpu of ['one','many']) {
    const radius = cpu === 'one' ? 32 : 64;
    for (const engine of ['pillow','calcite']) {
      const run = results[cpu][engine];
      const workers = cpu === 'one' ? 1 : engine === 'pillow' ? 16 : 24;
      const expected = (radius * 2 + Number(engine === 'pillow')) ** 2;
      const centers = [1000000,1004096,1008192,1012288];
      for (const pass of [run.forward, run.reverse]) {
        assert.equal(pass.seed, original.seed);
        assert.equal(pass.threads, workers);
        assert.deepEqual(pass.windows.map(w => w.center), centers.map(c => [c,c]));
        for (const w of pass.windows) {
          assert.equal(w.chunks, expected);
          assert.ok(w.target_sectors >= expected && w.wall_s > 0 && w.bench_cpu_s > 0);
        }
        centers.reverse();
      }
      const all = [...run.forward.windows, ...run.reverse.windows];
      const groups = {first:[all[0],all[4]], sustained:all.filter((_,i) => i % 4), all};
      const row = series[cpu][engine] = {};
      for (const [phase, samples] of Object.entries(groups)) {
        const sum = key => samples.reduce((n, w) => n + w[key], 0);
        const reported = run[phase];
        assert.equal(reported.chunks, sum('chunks'));
        assert.ok(Math.abs(reported.cps - sum('chunks') / sum('wall_s')) <= 0.00501);
        assert.ok(Math.abs(reported.cpu_ms_per_chunk - sum('bench_cpu_s') * 1000 / sum('chunks')) <= 0.00501);
        row[phase] = reported.cps;
      }
    }
  }
  return series;
}

const jvms = ['pillow', 'vanilla', 'spigot'];

export function connectedMemory({passed, ...settings}, {passed: expected, ...reference}) {
  assert.deepEqual(settings, reference);
  assert.deepEqual(passed.map(r => r.server), ['stock','pillow','pillow','stock','pillow','stock','stock','pillow']);
  const values = {pillow:[], stock:[]};
  for (const {memory, ...row} of passed) {
    assert.deepEqual(row, expected.find(r => r.server === row.server));
    assert.ok(Number.isSafeInteger(memory.live_bytes) && memory.live_bytes > 0);
    assert.equal(memory.samples_kib.length, 9);
    const samples = memory.samples_kib.map(({rss, pss}) => {
      assert.ok(Number.isSafeInteger(rss) && Number.isSafeInteger(pss) && rss >= pss && pss > 0);
      return pss;
    });
    values[row.server].push({pss:samples.sort((a,b) => a-b)[4] / 1024, live:memory.live_bytes / 1048576});
  }
  function middle(runs, key) {
    const sorted = runs.map(r => r[key]).sort((a,b) => a-b);
    return (sorted[1] + sorted[2]) / 2;
  }
  return Object.fromEntries(Object.entries(values).map(([key, runs]) =>
    [key, {pss:middle(runs, 'pss'), live:middle(runs, 'live')}]));
}

export function budgetSeries(small, live, standard, args, elastic, elasticArgs) {
  for (const study of [small, live, elastic]) {
    assert.deepEqual(study.order, [...jvms, 'vanilla', 'spigot', 'pillow', 'spigot', 'pillow', 'vanilla']);
    assert.equal(study.java[0], standard.java[0]);
    assert.equal(study.minecraft, standard.minecraft);
    assert.equal(study.properties, standard.properties);
    for (const name of jvms) {
      assert.equal(study.builds[name].sha256, standard.builds[name].sha256, 'Unmatched JAR');
    }
  }
  assert.equal(small.cpus.length, 2);
  assert.equal(new Set(small.cpus).size, 2);
  assert.ok(small.cpus.every(cpu => standard.cpus.includes(cpu)));
  assert.deepEqual(live.cpus, standard.cpus);
  assert.deepEqual(elastic.cpus, standard.cpus);
  assert.deepEqual(elastic.environment, {MALLOC_ARENA_MAX:'4'});
  for (const [study, profile, heap] of [[small, args, '-Xmx512M'], [elastic, elasticArgs, '-Xmx4G']]) {
    assert.equal(study.seed, live.seed);
    assert.equal(study.profile_sha256, createHash('sha256').update(profile).digest('hex'));
    assert.deepEqual(study.flags, [...profile.trim().split(/\r?\n/).filter(line => line.startsWith('-')), '-Xlog:gc:file=gc.log']);
    assert.ok(study.flags.includes(heap));
  }
  assert.deepEqual(live.flags, ['-Xms512M', '-Xmx4G', '-XX:NativeMemoryTracking=summary', '-Xlog:gc:file=gc.log']);
  const heap = {idle:{}, 1024:{}, released:{}};
  for (const name of jvms) {
    const build = live.builds[name];
    for (const trial of build.runs) {
      assert.ok(trial.phases.loaded.sections >= 1024 * 24);
      assert.equal(trial.phases.released.sections, 0);
      for (const key of ['idle', 'loaded', 'released']) {
        const phase = trial.phases[key];
        assert.ok(Number.isSafeInteger(phase.live_bytes) && phase.live_bytes > 0);
        const commitments = phase.committed_kib;
        assert.ok(commitments['Java Heap'] * 1024 >= phase.live_bytes);
        for (const label of ['Metaspace', 'GC', 'Code', 'Class']) {
          assert.ok(Number.isSafeInteger(commitments[label]) && commitments[label] > 0);
        }
        if (name === 'pillow' && key === 'loaded') assert.ok(phase.row_dictionaries > 0);
        else assert.equal(phase.row_dictionaries, 0);
      }
    }
    for (const key of Object.keys(heap)) {
      const phase = key === '1024' ? 'loaded' : key;
      const value = median(build.runs.map(r => r.phases[phase].live_bytes)) / 1048576;
      assert.ok(Math.abs(value - build.median_mib[phase]) <= 0.00501);
      heap[key][name] = build.median_mib[phase];
    }
    for (const limited of [small.builds[name], elastic.builds[name]]) {
      for (const run of limited.runs) {
        assert.ok(run.gc.count > 0 && run.gc.longest_ms > 0 && run.gc.total_ms >= run.gc.longest_ms);
        for (const p of Object.values(run.phases_kib)) assert.ok(run.peak_rss_kib >= p.rss && p.rss >= p.pss);
      }
      assert.ok(Math.abs(median(limited.runs.map(r => r.peak_rss_kib)) / 1024 - limited.median_mib.peak_rss) <= 0.00501);
    }
  }
  return {small: samplePss(small, jvms), elastic: samplePss(elastic, jvms), live: heap};
}

export function memorySeries(results) {
  assert.equal(results.rounds, 3);
  assert.equal(results.cpus.length, 24);
  assert.equal(results.java_heap, '-Xms512M -Xmx4G');
  const engines = ['pillow', 'paper', 'vanilla', 'spigot', 'calcite'];
  for (const name of engines) {
    const {runs, median_mib} = results.builds[name];
    assert.ok(Math.abs(median(runs.map(r => r.peak_rss_kib)) / 1024 - median_mib.peak_rss) <= 0.00501);
  }
  return samplePss(results, engines);
}

// Only compare the native server with runs using the same CPU affinity.
export function compilerSeries(study, reference, standard, args, variant = 'c2') {
  const small = reference.cpus.length === 2;
  assert.ok(variant === 'c2' || (small && variant === 'tiered'));
  const hasNative = small && variant === 'c2';
  assert.deepEqual(study.cpus, reference.cpus);
  assert.equal(study.properties, reference.properties);
  assert.equal(study.minecraft, standard.minecraft);
  assert.equal(study.seed, standard.properties.match(/^level-seed=(\d+)$/m)[1]);
  assert.equal(study.cpu, standard.cpu);
  assert.equal(study.kernel, standard.kernel);
  assert.deepEqual(study.java, standard.java);
  assert.deepEqual(study.order, hasNative
    ? ['pillow','calcite','calcite','pillow','pillow','calcite'] : ['pillow','pillow','pillow']);
  assert.deepEqual(study.environment, {MALLOC_ARENA_MAX:small ? '2' : '4'});
  assert.equal(study.profile_sha256, createHash('sha256').update(args).digest('hex'));
  assert.deepEqual(study.flags, [...args.trim().split(/\r?\n/).filter(s => s.startsWith('-')), '-Xlog:gc:file=gc.log']);
  assert.equal(study.flags.includes('-XX:-TieredCompilation'), variant === 'c2');
  assert.deepEqual(study.flags.filter(s => s.startsWith('-Xm')), small ? ['-Xms96M','-Xmx512M'] : ['-Xms512M','-Xmx4G']);
  const names = hasNative ? ['pillow','calcite'] : ['pillow'];
  const samples = samplePss(study, names);
  for (const name of names) {
    const {runs, sha256, median_mib} = study.builds[name];
    assert.equal(sha256, standard.builds[name].sha256);
    assert.ok(Math.abs(median(runs.map(r => r.peak_rss_kib)) / 1024 - median_mib.peak_rss) <= 0.00501);
    for (const r of runs) {
      for (const p of Object.values(r.phases_kib)) assert.ok(r.peak_rss_kib >= p.rss && p.rss >= p.pss);
      if (name === 'pillow') assert.ok(r.gc.count > 0 && r.gc.total_ms >= r.gc.longest_ms && r.gc.longest_ms > 0);
    }
  }
  const builds = [reference.builds.pillow, study.builds.pillow];
  if (variant === 'c2') builds.push(small ? study.builds.calcite : standard.builds.calcite);
  const rows = builds.map(build => ({
    ready:median(build.runs.map(r => r.startup_s)), loaded:build.median_mib[1024], released:build.median_mib.released
  }));
  return {rows, samples};
}

function samplePss(results, engines) {
  const series = {};
  for (const phase of ['idle', '256', '1024', 'released']) {
    series[phase] = {};
    for (const name of engines) {
      const {runs, median_mib} = results.builds[name];
      const value = median(runs.map(run => {
        assert.equal(run.still_loaded, 0, 'Target chunks remained loaded');
        const {pss, pss_samples} = run.phases_kib[phase];
        assert.equal(pss_samples.length, 9);
        assert.ok(pss_samples.every(n => Number.isSafeInteger(n) && n > 0));
        assert.equal([...pss_samples].sort((a,b) => a-b)[4], pss, 'PSS sample mismatch');
        return pss / 1024;
      }));
      assert.ok(Math.abs(value - median_mib[phase]) <= 0.00501, 'Memory median mismatch');
      series[phase][name] = median_mib[phase];
    }
  }
  return series;
}

export function compressionSeries(results, packets = null) {
  if (packets) {
    assert.deepEqual(results.payload, packets.payload);
    assert.equal(results.hashes.stock, packets.builds.stock);
  } else {
    assert.ok(Number.isSafeInteger(results.payload?.bytes_per_pass) && results.payload.bytes_per_pass > 0);
    assert.match(results.payload.chunk, /^[0-9a-f]{64}$/);
    assert.match(results.payload.light, /^[0-9a-f]{64}$/);
    assert.match(results.hashes.stock, /^[0-9a-f]{64}$/);
  }
  assert.notEqual(results.hashes.stock, results.hashes.candidate);
  assert.equal(results.corpus_bytes, results.payload.bytes_per_pass + 225 * 5);
  for (const key of ['candidate', 'libdeflate', 'plugin']) assert.match(results.hashes[key], /^[0-9a-f]{64}$/);
  assert.match(results.corpus, /^[0-9a-f]{64}$/);
  const hasFast = results.samples.some(sample => sample.engine === 'fast');
  const engines = hasFast ? ['stock', 'jdk', 'fast', 'native'] : ['stock', 'jdk', 'native'];
  assert.equal(results.samples.length, engines.length * 3);
  const series = {rate:{}, bytes:{}, heap:{}};
  const sizes = {};
  for (const engine of engines) {
    const key = hasFast
      ? (engine === 'fast' ? 'pillow' : engine)
      : (engine === 'jdk' ? 'pillow' : engine);
    const runs = results.samples.filter(sample => sample.engine === engine);
    assert.deepEqual(runs.map(r => r.rotation).sort(), [1, 2, 3]);
    const measurements = runs.map(({passes}) => {
      assert.deepEqual(passes.map(p => p.phase), [-1, 0, 1, 2, 3, 4]);
      const codec = (engine === 'native' || engine === 'fast') ? engine : 'jdk';
      for (const p of passes) {
        assert.equal(p.packets, 2700);
        assert.ok([p.bytes, p.ns, p.cpu_ns].every(n => Number.isSafeInteger(n) && n > 0));
        assert.ok(Number.isSafeInteger(p.allocated) && p.allocated >= 0);
        sizes[codec] ??= p.bytes;
        assert.equal(p.bytes, sizes[codec]);
      }
      const sum = k => passes.slice(1).reduce((n, p) => n + p[k], 0);
      return {rate: 13500e9 / sum('ns'), heap: sum('allocated') / 13500, bytes: sum('bytes') / 13500};
    });
    for (const metric of Object.keys(series)) {
      series[metric][key] = median(measurements.map(m => m[metric]));
    }
  }
  return series;
}

// Four paired rounds alternate startup order. Each tick percentile is from
// one server's 100-tick ring, so aggregate the per-run values independently.
function checkPairs(builds, samples, metrics = ['tick50','tick95','bytes']) {
  assert.match(builds.stock, /^[0-9a-f]{64}$/);
  assert.match(builds.pillow, /^[0-9a-f]{64}$/);
  assert.notEqual(builds.pillow, builds.stock);
  assert.equal(samples.length, 8);
  for (const [index, row] of samples.entries()) {
    assert.equal(row.server, ['stock','pillow','pillow','stock'][index % 4]);
    assert.equal(row.round, Math.floor(index / 2) + 1);
    for (const key of metrics) assert.ok(Number.isSafeInteger(row[key]) && row[key] > 0);
    if (metrics.includes('tick95')) assert.ok(row.tick95 >= row.tick50);
  }
}

function middle(rows, fn) {
  assert.equal(rows.length, 4);
  const values = rows.map(fn).sort((a,b) => a - b);
  return (values[1] + values[2]) / 2;
}

export function eventSeries({builds, samples, checksum, singleCalls, multiCalls}) {
  checkPairs(builds, samples, ['singleNs','multiNs']);
  assert.equal(singleCalls, 2000000);
  assert.equal(multiCalls, 500000);
  assert.equal(checksum, 'c97dee11');
  for (const row of samples) {
    assert.equal(row.checksum, checksum);
    for (const bytes of [row.singleBytes, row.multiBytes])
      assert.ok(Number.isSafeInteger(bytes) && bytes >= 0);
  }
  const series = {};
  for (const [mode, calls] of Object.entries({single:singleCalls, multi:multiCalls})) {
    const group = series[mode] = {calls};
    for (const server of ['pillow','stock']) {
      const rows = samples.filter(r => r.server === server);
      group[server] = middle(rows, r => r[mode + 'Ns']) / 1e6;
    }
  }
  return series;
}

export function wireSeries({builds, warmup, pulses, wires, samples}) {
  assert.equal(warmup, 512);
  assert.equal(pulses, 2048);
  assert.equal(wires, 12);
  assert.equal(samples.length, 16);
  const series = {};
  for (const [index, row] of samples.entries()) {
    assert.equal(row.listen, [false,true,true,false][Math.floor(index / 2) % 4]);
    assert.equal(row.round, Math.floor(index / 4) + 1);
    assert.equal(row.physics, row.listen ? 3110 * pulses : 0);
    assert.equal(row.redstone, row.listen ? 72 * pulses : 0);
    assert.match(row.trace, /^[0-9a-f]{1,16}$/);
  }
  for (const listen of [false,true]) {
    const pair = samples.filter(row => row.listen === listen);
    checkPairs(builds, pair, ['ns','bytes']);
    assert.equal(new Set(pair.map(row => row.trace)).size, 1);
    const group = series[listen ? 'listeners' : 'plain'] = {time:{}, allocation:{}};
    for (const server of ['pillow','stock']) {
      const rows = pair.filter(row => row.server === server);
      group.time[server] = middle(rows, r => r.ns / pulses / 1000);
      group.allocation[server] = middle(rows, r => r.bytes / pulses / 1024);
    }
  }
  return series;
}

export function mobSeries({builds, samples, mobs, warmup, ticks, events}) {
  checkPairs(builds, samples);
  assert.equal(mobs, 640);
  assert.equal(warmup, 120);
  assert.equal(ticks, 100);
  assert.equal(events, mobs * ticks);
  const series = {tick50:{}, tick95:{}, allocation:{}};
  for (const server of ['pillow','stock']) {
    const rows = samples.filter(row => row.server === server);
    series.tick50[server] = middle(rows, r => r.tick50 / 1e6);
    series.tick95[server] = middle(rows, r => r.tick95 / 1e6);
    series.allocation[server] = middle(rows, r => r.bytes / ticks / 1048576);
  }
  return series;
}

export function trackingSeries({builds, samples}, players = 12) {
  checkPairs(builds, samples);
  const series = {tick50:{}, tick95:{}, tracking:{}, queries:{}};
  for (const row of samples) {
    assert.equal(row.players, players);
    assert.equal(row.stands, 1024);
    assert.equal(row.runs, 100);
    assert.equal(row.hits, row.players * row.stands / 2 * row.runs);
    for (const key of ['ns','queryNs','queryBytes'])
      assert.ok(Number.isSafeInteger(row[key]) && row[key] > 0);
  }
  for (const server of ['pillow','stock']) {
    const rows = samples.filter(row => row.server === server);
    series.tick50[server] = middle(rows, r => r.tick50 / 1e6);
    series.tick95[server] = middle(rows, r => r.tick95 / 1e6);
    series.tracking[server] = middle(rows, r => r.ns / r.runs / 1e3);
    series.queries[server] = middle(rows, r => r.queryNs / r.runs / 1e3);
  }
  return series;
}

export function packetSeries(results) {
  assert.equal(results.samples.length, 18);
  assert.equal(results.passes, 2400);
  assert.ok(results.payload.bytes_per_pass > 0);
  for (const key of ['chunk', 'light']) assert.match(results.payload[key], /^[0-9a-f]{64}$/);
  const series = {};
  const names = {candidate: 'pillow', baseline: 'baseline', stock: 'stock'};
  assert.equal(new Set(Object.keys(names).map(key => results.builds[key])).size, 3);
  for (const count of [1, 6]) {
    series[count] = {};
    for (const [build, key] of Object.entries(names)) {
      assert.match(results.builds[build], /^[0-9a-f]{64}$/);
      const rows = results.samples.filter(row => row.build === build && row.cpus.length === count);
      assert.deepEqual(rows.map(row => row.rotation).sort(), [1, 2, 3]);
      const rate = median(rows.map(row => {
        assert.deepEqual(row.cpus, Array.from({length:count}, (_, i) => i));
        assert.ok(Math.abs(225 * results.passes / row.ops_per_sec - row.wall_sec) < 0.00006, 'Incorrect rate');
        return row.ops_per_sec;
      }));
      // Validate all rotations, but publish only one build per server.
      if (build !== 'baseline') series[count][key] = rate;
    }
  }
  return series;
}

export function pi4Series(pi4) {
  assert.match(pi4.builds.pillow_sha256, /^[0-9a-f]{64}$/);
  assert.match(pi4.builds.stock_sha256, /^[0-9a-f]{64}$/);
  assert.notEqual(pi4.builds.pillow_sha256, pi4.builds.stock_sha256);
  const g = pi4.generation_625_chunks;
  for (const k of ['stock_spigot', 'pillow_wave_v_vector', 'pillow_wave_v_scalar']) {
    assert.equal(g[k].chunks, 625);
    assert.ok(g[k].cps > 0 && g[k].wall_s > 0 && g[k].peak_rss_mb > 0);
  }
  const m1g = pi4.memory_1024_chunks_1g_g1gc;
  const m512 = pi4.memory_1024_chunks_512m_serialgc;
  for (const m of [m1g, m512]) {
    for (const k of ['stock_spigot', 'pillow_wave_v']) {
      assert.ok(m[k].peak_rss_mb > 0);
      for (const p of ['idle', '256_chunks', '1024_chunks', 'released']) {
        assert.ok(m[k].phases[p].rss_mb > 0);
        assert.equal(m[k].phases[p].swap_mb, 0);
      }
    }
  }
  return {
    hardware: pi4.host.hardware,
    genCps: {
      pillow: g.pillow_wave_v_vector.cps,
      scalar: g.pillow_wave_v_scalar.cps,
      stock: g.stock_spigot.cps
    },
    genWall: {
      pillow: g.pillow_wave_v_vector.wall_s,
      scalar: g.pillow_wave_v_scalar.wall_s,
      stock: g.stock_spigot.wall_s
    },
    genPeakRss: {
      pillow: g.pillow_wave_v_vector.peak_rss_mb,
      scalar: g.pillow_wave_v_scalar.peak_rss_mb,
      stock: g.stock_spigot.peak_rss_mb
    },
    ram1g: {
      idle: { pillow: m1g.pillow_wave_v.phases.idle.rss_mb, stock: m1g.stock_spigot.phases.idle.rss_mb },
      256: { pillow: m1g.pillow_wave_v.phases['256_chunks'].rss_mb, stock: m1g.stock_spigot.phases['256_chunks'].rss_mb },
      1024: { pillow: m1g.pillow_wave_v.phases['1024_chunks'].rss_mb, stock: m1g.stock_spigot.phases['1024_chunks'].rss_mb },
      released: { pillow: m1g.pillow_wave_v.phases.released.rss_mb, stock: m1g.stock_spigot.phases.released.rss_mb },
      peak: { pillow: m1g.pillow_wave_v.peak_rss_mb, stock: m1g.stock_spigot.peak_rss_mb }
    },
    ram512: {
      idle: { pillow: m512.pillow_wave_v.phases.idle.rss_mb, stock: m512.stock_spigot.phases.idle.rss_mb },
      256: { pillow: m512.pillow_wave_v.phases['256_chunks'].rss_mb, stock: m512.stock_spigot.phases['256_chunks'].rss_mb },
      1024: { pillow: m512.pillow_wave_v.phases['1024_chunks'].rss_mb, stock: m512.stock_spigot.phases['1024_chunks'].rss_mb },
      released: { pillow: m512.pillow_wave_v.phases.released.rss_mb, stock: m512.stock_spigot.phases.released.rss_mb },
      peak: { pillow: m512.pillow_wave_v.peak_rss_mb, stock: m512.stock_spigot.peak_rss_mb }
    }
  };
}

// Keep a slot for each release. Missing measurements stay null, even when the
// estimator can use the independently measured 26.3 reference as a proxy.
export function versionRates(report, versions) {
  const rows = report?.versions ?? report?.results ?? report ?? {};
  return versions.map(minecraft => {
    const row = Array.isArray(rows)
      ? rows.find(item => (item.minecraft ?? item.version) === minecraft)
      : rows[minecraft];
    const measured = row?.pregen ?? row?.generation ?? row;
    const cps = measured?.cps ?? measured?.chunks_per_second ?? row?.pregen_cps ?? null;
    if (cps !== null) assert.ok(Number.isFinite(cps) && cps > 0, 'Invalid pregen rate for ' + minecraft);
    return { minecraft, cps };
  });
}

// Public comparison sets use the same sample checks as the original memory
// study, with only the three engines shared by both heap sizes plus Paper.
export function publicMemory(results, small = false) {
  const engines = small ? jvms : [...jvms, 'paper'];
  const phases = samplePss(results, engines);
  phases.peak = Object.fromEntries(engines.map(name => {
    const {runs, median_mib} = results.builds[name];
    const measured = median(runs.map(run => run.peak_rss_kib)) / 1024;
    assert.ok(Math.abs(measured - median_mib.peak_rss) <= 0.00501, 'Peak memory mismatch');
    return [name, median_mib.peak_rss];
  }));
  return phases;
}
