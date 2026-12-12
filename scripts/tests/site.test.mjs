import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { compressionSeries, generationPair, memorySeries, packetSeries } from '../site-results.mjs';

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
  const {full, extended} = read('regressions'), builds = read('compression').hashes;
  for (const suite of [full, extended]) {
    assert.equal(suite.sha256, builds.candidate);
    assert.equal(suite.stock.sha256, builds.stock);
    assert.deepEqual(suite.results.map(r => r.name), ['Compile', ...suite.plan]);
    assert.ok(suite.results.every(r => r.status === 'passed'));
  }
  assert.equal(new Set(full.plan).size, 45);
  for (const route of ['NormalFlight','FastFlight','SlowClient','CompressedFlight','NativeFlight']) {
    const end = full.flight_last[route];
    assert.equal(end.phase, 'settle');
    assert.ok(end.loaded > 0 && end.received - end.forgotten === end.loaded);
    assert.equal(end.missing, 0);
    assert.equal(end.extra, 0);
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
