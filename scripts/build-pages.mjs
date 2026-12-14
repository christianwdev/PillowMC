// Run from the repository root with Node 22+. Open _site/index.html locally.
import { createHash } from 'node:crypto';
import { cpSync, readFileSync, writeFileSync } from 'node:fs';
import { aotSeries, budgetSeries, compilerSeries, compressionSeries, connectedMemory, eventSeries, generationPair, memorySeries, mobSeries, packetSeries, trackingSeries, wireSeries } from './site-results.mjs';
import { posters } from './site-posters.mjs';

const read = file => readFileSync(file, 'utf8');
const world = JSON.parse(read('benchmarks/results/comparison_ryzen_9900x.json'));
const hopper = JSON.parse(read('benchmarks/results/hoppers_ryzen_9900x.json'));

function positive(value) {
  if (!(Number.isFinite(value) && value > 0)) throw new Error('Missing or invalid benchmark result');
  return value;
}

// Export just the plotted values. The full per-run records are linked on GitHub.
const data = { world: {}, hopper: {}, control: {}, spikes: {} };
data.aot = aotSeries(JSON.parse(read('benchmarks/results/aot_ryzen_9900x.json')),
  JSON.parse(read('benchmarks/results/aot_small_ryzen_9900x.json')));
data.events = eventSeries(JSON.parse(read('benchmarks/results/events_ryzen_9900x.json')));
const standard = JSON.parse(read('benchmarks/results/memory_ryzen_9900x.json'));
data.memory = memorySeries(standard);
const small = JSON.parse(read('benchmarks/results/small_ryzen_9900x.json'));
const live = JSON.parse(read('benchmarks/results/live_ryzen_9900x.json'));
const elastic = JSON.parse(read('benchmarks/results/elastic_ryzen_9900x.json'));
data.budget = budgetSeries(small, live, standard, read('benchmarks/memory/small-linux.args'),
  elastic, read('benchmarks/memory/elastic-linux.args'));
const compilerTables = ['standard', 'small'].map(mode => {
  const study = JSON.parse(read('benchmarks/results/c2_' + mode + '_ryzen_9900x.json'));
  const {rows, samples} = compilerSeries(study, mode === 'small' ? small : standard, standard,
    read('benchmarks/memory/' + mode + '-c2-linux.args'));
  const labels = ['PillowMC', 'PillowMC · C2', 'Calcite'];
  if (mode === 'small') {
    for (const [phase, values] of Object.entries(samples)) data.budget.small[phase].calcite = values.calcite;
    const tiered = compilerSeries(JSON.parse(read('benchmarks/results/tiered_small_ryzen_9900x.json')),
      small, standard, read('benchmarks/memory/small-tiered-linux.args'), 'tiered');
    rows.splice(2, 0, tiered.rows[1]);
    labels.splice(2, 0, 'PillowMC · tuned');
  }
  const title = mode === 'small' ? '2 logical CPUs · 512 MiB Java heap limit' : '24 logical CPUs · 4 GiB Java heap limit';
  return '<table><caption>' + title + '</caption><thead><tr><th>Server</th><th>Ready</th><th>Loaded</th>' +
    '<th>Released</th></tr></thead><tbody>' + rows.map(({ready, loaded, released}, index) =>
      '<tr><th scope="row">' + labels[index] + '</th><td>' + ready.toFixed(2) + ' s</td><td>' +
      loaded.toFixed(2) + '</td><td>' + released.toFixed(2) + '</td></tr>').join('') + '</tbody></table>';
});
const packets = JSON.parse(read('benchmarks/results/packets_ryzen_9900x.json'));
data.packets = packetSeries(packets);
data.wires = wireSeries(JSON.parse(read('benchmarks/results/wires_ryzen_9900x.json')));
data.mobs = mobSeries(JSON.parse(read('benchmarks/results/mob_contacts_ryzen_9900x.json')));
data.tracking = {
  12:trackingSeries(JSON.parse(read('benchmarks/results/tracking_ryzen_9900x.json'))),
  48:trackingSeries(JSON.parse(read('benchmarks/results/tracking_48_ryzen_9900x.json')), 48)
};
const compressionLegacy = JSON.parse(read('benchmarks/results/compression_ryzen_9900x.json'));
const compression = JSON.parse(read('benchmarks/results/compression_i5_12600k.json'));
data.compression = compressionSeries(compression);
data.pair = generationPair(JSON.parse(read('benchmarks/results/generation_pair_ryzen_9900x.json')), world, compressionLegacy);
for (const cpu of ['one', 'many']) {
  data.world[cpu] = {};
  for (const phase of ['first', 'sustained', 'all']) {
    const rates = data.world[cpu][phase] = {};
    for (const engine of ['pillow', 'calcite', 'paper', 'c2me']) {
      rates[engine] = positive(world[cpu][engine][phase].cps);
    }
  }
}
for (const count of [10000, 50000, 100000]) {
  const rates = data.hopper[count] = {};
  for (const engine of ['pillow', 'calcite', 'vanilla', 'stock']) {
    rates[engine] = positive(hopper.mixed[engine][count].median_mspt);
  }
}
for (const engine of ['pillow', 'calcite']) {
  data.control[engine] = positive(hopper.control[engine].active.median_mspt);
  const runs = hopper.mixed[engine][100000].runs;
  if (runs.length !== 5) throw new Error('Expected five runs for tick percentiles');
  data.spikes[engine] = ['p50', 'p95', 'p99'].map(key => {
    const values = runs.map(run => positive(run.final_tick_query_100_ticks_ms[key]));
    return values.sort((a, b) => a - b)[2];
  });
}

cpSync('site', '_site', { recursive: true });
posters(data);
for (const poster of ['world-generation', 'hoppers']) {
  const file = 'pillowmc-' + poster + '.png';
  cpSync('benchmarks/art/' + file, '_site/' + file);
}
// Keep new markup from loading cached scripts or styles from an older deployment.
let template = read('site/index.html').replace('COMPILER_TABLES', compilerTables.join(''));
const connected = connectedMemory(JSON.parse(read('benchmarks/results/elastic_connected_ryzen_9900x.json')),
  JSON.parse(read('benchmarks/results/elastic_plugins_48_ryzen_9900x.json')));
template = template.replace('CONNECTED_MEASUREMENTS', Object.entries(connected).map(([key, result]) =>
  '<tr><th scope="row">' + (key === 'pillow' ? 'PillowMC' : 'Spigot') + '</th><td>' + result.pss.toFixed(2) +
  '</td><td>' + result.live.toFixed(2) + '</td></tr>').join(''));
// Bundle the fallback with the page so it works from file:// and without GitHub.
const downloads = JSON.parse(read('site/downloads.json'));
template = template.replace('DOWNLOAD_DATA', () => JSON.stringify(downloads).replaceAll('<', '\\u003c'));
for (const asset of ['style.css', 'downloads.js', 'site.js']) {
  const version = createHash('sha256').update(read('site/' + asset)).digest('hex').slice(0, 12);
  template = template.replace('"' + asset + '"', '"' + asset + '?v=' + version + '"');
}
writeFileSync('_site/index.html', template.replace('BENCHMARK_DATA', JSON.stringify(data)));
