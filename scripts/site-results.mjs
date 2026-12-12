import assert from 'node:assert/strict';

function median(values) {
  assert.equal(values.length, 3, 'Expected three independent runs');
  assert.ok(values.every(value => Number.isFinite(value) && value > 0), 'Invalid sample');
  return values.sort((a, b) => a - b)[1];
}

export function memorySeries(results) {
  const series = {};
  for (const phase of ['idle', '256', '1024', 'released']) {
    series[phase] = {};
    for (const name of ['pillow', 'paper', 'vanilla', 'spigot', 'calcite']) {
      const {runs, median_mib} = results.builds[name];
      const value = median(runs.map(run => {
        assert.equal(run.still_loaded, 0, 'Target chunks remained loaded');
        const {pss, pss_samples} = run.phases_kib[phase];
        assert.equal(pss_samples.length, 9);
        assert.equal([...pss_samples].sort((a,b) => a-b)[4], pss, 'PSS sample mismatch');
        return pss / 1024;
      }));
      assert.ok(Math.abs(value - median_mib[phase]) <= 0.00501, 'Memory median mismatch');
      series[phase][name] = median_mib[phase];
    }
  }
  return series;
}

export function compressionSeries(results, packets) {
  assert.deepEqual(results.payload, packets.payload);
  assert.equal(results.hashes.stock, packets.builds.stock);
  assert.notEqual(results.hashes.stock, results.hashes.candidate);
  assert.equal(results.corpus_bytes, results.payload.bytes_per_pass + 225 * 5);
  for (const key of ['candidate', 'libdeflate', 'plugin']) assert.match(results.hashes[key], /^[0-9a-f]{64}$/);
  assert.match(results.corpus, /^[0-9a-f]{64}$/);
  assert.equal(results.samples.length, 9);
  const series = {rate:{}, bytes:{}, heap:{}};
  const sizes = {};
  for (const engine of ['stock', 'jdk', 'native']) {
    const key = engine === 'jdk' ? 'pillow' : engine;
    const runs = results.samples.filter(sample => sample.engine === engine);
    assert.deepEqual(runs.map(r => r.rotation).sort(), [1, 2, 3]);
    const measurements = runs.map(({passes}) => {
      assert.deepEqual(passes.map(p => p.phase), [-1, 0, 1, 2, 3, 4]);
      const codec = engine === 'native' ? 'native' : 'jdk';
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
      series[count][key] = median(rows.map(row => {
        assert.deepEqual(row.cpus, Array.from({length:count}, (_, i) => i));
        assert.ok(Math.abs(225 * results.passes / row.ops_per_sec - row.wall_sec) < 0.00006, 'Incorrect rate');
        return row.ops_per_sec;
      }));
    }
  }
  return series;
}
