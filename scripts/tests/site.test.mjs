import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { compressionSeries, generationPair, memorySeries, mobSeries, packetSeries, trackingSeries, wireSeries } from '../site-results.mjs';

test('Player load requires alternating pairs, complete ticks and all expected query hits', () => {
  const data = read('tracking');
  const large = read('tracking_48');
  assert.deepEqual(data.builds, large.builds);
  trackingSeries(large, 48);
  assert.throws(() => trackingSeries(large, 12));
  const series = trackingSeries(data);
  const times = data.samples.filter(r => r.server === 'pillow').map(r => r.tick95).sort((a,b) => a-b);
  assert.ok(Math.abs(series.tick95.pillow - (times[1] + times[2]) / 2e6) < 1e-9);
  for (const change of [
    d => d.builds.pillow = d.builds.stock,
    d => d.samples.pop(),
    d => d.samples.reverse(),
    d => d.samples[3].round--,
    d => d.samples[5].runs--,
    d => d.samples[1].hits--,
    d => d.samples[4].tick95 = 1,
    d => d.samples[0].queryNs = Infinity,
    d => delete d.samples[7].bytes
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => trackingSeries(copy));
  }
});

test('Wire comparisons verify every pulse, listener mode and event trace', () => {
  const data = read('wires');
  assert.deepEqual(data.builds, read('mobs').builds);
  const series = wireSeries(data);
  for (const side of ['pillow','stock']) for (const state of ['plain','listeners']) {
    assert.ok(series[state].time[side] > 0 && series[state].allocation[side] > 0);
  }
  for (const change of [
    d => d.builds.pillow = d.builds.stock, d => d.samples.pop(), d => d.samples.reverse(),
    d => d.wires--, d => d.pulses--, d => d.warmup--, d => d.samples[2].listen = false,
    d => d.samples[1].physics++, d => d.samples[2].redstone--, d => d.samples[3].trace = '1',
    d => d.samples[9].ns = Infinity, d => d.samples[10].bytes = -2
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => wireSeries(copy));
  }
});

test('Active mob results require eight complete runs with matching callback counts', () => {
  const data = read('mobs');
  const result = mobSeries(data);
  const bytes = data.samples.filter(r => r.server === 'stock').map(r => r.bytes).sort((a,b) => a-b);
  assert.ok(Math.abs(result.allocation.stock - (bytes[1] + bytes[2]) / 200 / 1048576) < 1e-9);
  for (const change of [
    d => d.builds.pillow = d.builds.stock, d => d.warmup--, d => d.ticks--, d => d.events--,
    d => d.mobs--, d => d.samples.reverse(), d => d.samples.pop(), d => d.samples[2].bytes = -1,
    d => d.samples[4].tick95 = 1, d => d.samples[7].tick50 = NaN
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => mobSeries(copy));
  }
});

const read = name => JSON.parse(readFileSync('benchmarks/results/' + name + '_ryzen_9900x.json', 'utf8'));

test('Generation confirmation checks every window, area order, build and weighted rate', () => {
  const data = read('generation_pair'), original = read('comparison'), compression = read('compression');
  const check = pair => generationPair(pair, original, compression);
  assert.equal(check(data).many.pillow.sustained, 2343.03);
  for (const change of [
    d => d.builds.pillow = d.builds.calcite,
    d => d.seed = '0',
    d => d.many.calcite.forward.windows[2].chunks++,
    d => d.many.pillow.reverse.windows.reverse(),
    d => d.one.calcite.forward.windows[0].target_sectors = 0,
    d => d.one.pillow.forward.windows[3].wall_s++,
    d => d.one.calcite.sustained.cps++,
    d => d.many.pillow.all.cpu_ms_per_chunk++
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => check(copy));
  }
});

test('Compression chart checks inputs, rotations, byte counts and excludes warmup', () => {
  const data = read('compression'), packets = read('packets');
  const series = compressionSeries(data, packets);
  for (const row of data.samples) row.passes[0].ns = 1;
  assert.deepEqual(compressionSeries(data, packets), series);
  assert.equal(series.bytes.pillow, series.bytes.stock);
  assert.equal(Math.round(series.rate.native), 6572);
  for (const change of [
    d => d.samples.pop(),
    d => d.samples[1].rotation++,
    d => d.samples[2].passes.shift(),
    d => d.samples[0].passes[1].bytes++,
    d => d.samples[3].passes[3].cpu_ns = 0,
    d => d.samples[0].passes[1].allocated = -1,
    d => d.corpus_bytes++,
    d => d.payload.chunk = '1'.repeat(64),
    d => d.hashes.stock = d.hashes.candidate
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => compressionSeries(copy, packets));
  }
});

test('Published plugin claims agree with the two writers, both readers and fresh generation', () => {
  const probe = read('plugins'), reload = read('plugin_reload'), fresh = read('plugin_generation');
  const checks = {WorldEdit:2448, WorldGuard:36, GriefPrevention:35, 'Multiverse-Core':1,
    PlaceholderAPI:3, LuckPerms:3, CoreProtect:2};
  const fields = ['BLOCKS','BIOMES','HEIGHTMAPS','LIGHT','BLOCKENTITIES','STRUCTURES','PACKETS','MASTER'];
  function differences(a, b) {
    for (const obj of [a,b]) for (const name of fields) assert.match(obj[name], /^[a-f0-9]{64}$/);
    return fields.filter(k => a[k] !== b[k]);
  }
  assert.deepEqual(probe.stock.dependencies, probe.pillow.dependencies);
  for (const side of ['stock', 'pillow']) {
    assert.equal(probe[side].binary, reload.binaries[side]);
    const saved = reload.writers[side];
    assert.deepEqual(saved.cross_read, checks);
    for (const phase of ['write','read']) {
      const run = probe[side].phases[phase];
      assert.equal(run.phase, phase);
      assert.deepEqual(run.versions, probe.stock.phases.write.versions);
      assert.deepEqual(run.checks, checks);
    }
    for (const key of ['VoidGen','TerraformGenerator','Chunky']) {
      const original = fresh[key], copy = saved[key];
      assert.equal(copy.runs.length, 2);
      assert.equal(original.runs.length, 2);
      assert.equal(copy.saved_settings, original.runs[0][side].settings);
      assert.equal(reload.harness, original.runs[0][side].harness);
      assert.ok(Number.isInteger(copy.frozen_time));
      const first = original.runs[0][side].hashes, second = original.runs[1][side].hashes;
      assert.equal(differences(first, second).length === 0, key === 'VoidGen');
      for (const {stock, pillow} of original.runs)
        assert.equal(differences(stock.hashes, pillow.hashes).length === 0, key === 'VoidGen');
      const actual = copy.runs.map(r => differences(r.stock, r.pillow));
      assert.deepEqual(actual, copy.differences);
      assert.deepEqual(actual.flat(), key === 'VoidGen' ? ['LIGHT', 'PACKETS', 'MASTER'] : []);
      if (key !== 'VoidGen') for (const reader of ['stock','pillow'])
        assert.deepEqual(differences(copy.runs[0][reader], copy.runs[1][reader]), []);
    }
  }
});

test('Reported regression suite and all settled client views belong to the measured build', () => {
  const {full, runtime_rechecks: pairs} = read('regressions'), {builds} = read('mobs');
  assert.deepEqual(pairs.map(p => p.cpus), ['0-1','2-3','4-5','6-23','0-23']);
  assert.equal(pairs[0].matching_hashes.length, 5);
  assert.match(pairs[0].matching_hashes[4], /^CHUNK_PACKETS=chunk=[0-9a-f]{64} light=[0-9a-f]{64}$/);
  for (const pair of pairs) assert.deepEqual(pair.matching_hashes, pairs[0].matching_hashes);
  assert.equal(full.sha256, builds.pillow);
  assert.equal(full.stock.sha256, builds.stock);
  assert.deepEqual(full.results.map(r => r.name), ['Compile', ...full.plan]);
  assert.ok(full.results.every(r => r.status === 'passed'));
  assert.equal(new Set(full.plan).size, 51);
  for (const name of ['Tracking','StockTracking','Movement','Gameplay','ActiveMobs','StockActiveMobs','ChunkWrites','LightPackets','StockLightPackets',
    'NativePackets','VectorKernels','TerrainKernels','plugins']) assert.ok(full.plan.includes(name));
  for (const route of ['NormalFlight','FastFlight','SlowClient','CompressedFlight','NativeFlight']) {
    const end = full.flight_last[route];
    assert.equal(end.phase, 'settle');
    assert.ok(end.loaded > 0 && end.received - end.forgotten === end.loaded);
    assert.equal(end.missing, 0);
    assert.equal(end.extra, 0);
  }
});

for (const clients of [12, 48]) test('Seven plugins with ' + clients + ' clients and across a restart', () => {
  const {builds} = read('mobs'), operations = read('mobs_operations');
  const session = read(clients === 12 ? 'mobs_plugins' : 'mobs_plugins_48');
  assert.equal(session.joinIntervalMs, clients === 12 ? 0 : 200);
  assert.equal(session.preventCramming, clients === 48);
  assert.deepEqual(session.builds, builds);
  assert.equal(session.lock, operations.lock);
  assert.deepEqual(operations.stock.dependencies, operations.pillow.dependencies);
  assert.deepEqual(session.passed.map(row => row.server), ['stock','pillow']);
  for (const row of session.passed) {
    assert.equal(row.clients, clients);
    assert.equal(row.stands, 1024);
    assert.equal(row.queryHits, 512 * clients * 100);
    assert.equal(operations[row.server].binary, builds[row.server]);
    for (const phase of ['write','read']) {
      const result = operations[row.server].phases[phase];
      assert.equal(result.phase, phase);
      assert.deepEqual(result.checks, read('plugins').stock.phases.write.checks);
      assert.deepEqual(Object.keys(result.versions).sort(), [...session.plugins].sort());
      assert.deepEqual(result.versions, operations.stock.phases.write.versions);
    }
  }
});

test('Live heap diagnostics cover all phases and no retained sections', () => {
  const {builds} = read('mobs'), runs = read('mobs_heap');
  for (const key of ['stock','pillow']) {
    const cooldown = read('mobs_cooldown')[key];
    assert.equal(cooldown.sha256, builds[key]);
    assert.equal(cooldown.phases.released.sections, 0);
    assert.equal(cooldown.phases.late.sections, 0);
    assert.ok(cooldown.phases.late.live_bytes > 0);
    assert.equal(runs[key].length, 3);
    for (const run of runs[key]) {
      assert.equal(run.sha256, builds[key]);
      for (const phase of ['idle','loaded','released']) assert.ok(run.phases[phase].live_bytes > 0);
      assert.ok(run.phases.loaded.sections >= 1024 * 24);
      assert.equal(run.phases.released.sections, 0);
    }
  }
});

test('Published gameplay and live heap tables agree with the raw runs', () => {
  const workload = readFileSync('benchmarks/tracking/README.md', 'utf8');
  const memory = readFileSync('benchmarks/memory/README.md', 'utf8');
  const mobs = mobSeries(read('mobs')), wires = wireSeries(read('wires')), heap = read('mobs_heap');
  for (const [key, label] of [['pillow','PillowMC'], ['stock','Stock Spigot']]) {
    const mobRow = [label, mobs.tick50[key].toFixed(2) + ' ms', mobs.tick95[key].toFixed(2) + ' ms',
      mobs.allocation[key].toFixed(2) + ' MiB'];
    assert.ok(workload.includes('| ' + mobRow.join(' | ') + ' |'), label + ' active mobs');
    for (const [mode, name] of [['plain','Off'], ['listeners','On']]) {
      const row = [name, label, wires[mode].time[key].toFixed(2) + ' µs', wires[mode].allocation[key].toFixed(2) + ' KiB'];
      assert.ok(workload.includes('| ' + row.join(' | ') + ' |'), label + ' wire ' + mode);
    }
    const middle = field => (heap[key].map(({phases: p}) => field(p)).sort((a,b) => a-b)[1] / 1048576).toFixed(2) + ' MiB';
    const phases = [middle(p => p.idle.live_bytes), middle(p => p.loaded.live_bytes),
      middle(p => p.loaded.live_bytes - p.idle.live_bytes), middle(p => p.released.live_bytes)];
    assert.ok(memory.includes('| ' + [label,...phases].join(' | ') + ' |'), label + ' live heap');
  }
});

test('Memory chart checks the sample medians and unloading', () => {
  const data = read('memory');
  assert.equal(Object.keys(memorySeries(data)['1024']).length, 5);
  for (const change of [
    d => d.builds.pillow.runs.pop(),
    d => d.builds.calcite.runs[0].still_loaded++,
    d => d.builds.spigot.runs[1].phases_kib.idle.pss++,
    d => d.builds.paper.median_mib.released++,
    d => d.builds.vanilla.runs[0].phases_kib['256'].pss_samples.pop()
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => memorySeries(copy));
  }
});

test('Packet chart checks rotations, CPU masks, payload, build identity and elapsed time', () => {
  const data = read('packets');
  for (const rows of Object.values(packetSeries(data))) assert.deepEqual(Object.keys(rows), ['pillow', 'stock']);
  for (const change of [
    d => d.samples.pop(),
    d => d.samples[0].rotation = 3,
    d => d.samples[0].cpus[0]++,
    d => d.samples[0].wall_sec++,
    d => d.samples.at(-1).ops_per_sec = 0,
    d => d.payload.light = '',
    d => d.builds.stock = d.builds.baseline
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => packetSeries(copy));
  }
});
