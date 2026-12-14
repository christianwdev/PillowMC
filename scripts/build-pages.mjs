// Run from the repository root with Node 22+. Open _site/index.html locally.
import { createHash } from 'node:crypto';
import { cpSync, existsSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import {
  aotSeries, budgetSeries, compilerSeries, compressionSeries, connectedMemory,
  eventSeries, memorySeries, mobSeries, packetSeries, pi4Series, trackingSeries, wireSeries
} from './site-results.mjs';
import { posters } from './site-posters.mjs';

const read = file => readFileSync(file, 'utf8');
const world = JSON.parse(read('benchmarks/results/comparison_ryzen_9900x.json'));
const hopper = JSON.parse(read('benchmarks/results/hoppers_ryzen_9900x.json'));

function positive(value) {
  if (!(Number.isFinite(value) && value > 0)) throw new Error('Missing or invalid benchmark result');
  return value;
}

// Export only the plotted comparison series (Spigot, Vanilla, Paper, Fabric+C2ME, Raspberry Pi 4).
const data = { world: {}, hopper: {} };
data.aot = aotSeries(JSON.parse(read('benchmarks/results/aot_ryzen_9900x.json')),
  JSON.parse(read('benchmarks/results/aot_small_ryzen_9900x.json')));
data.events = eventSeries(JSON.parse(read('benchmarks/results/events_ryzen_9900x.json')));

const standard = JSON.parse(read('benchmarks/results/memory_ryzen_9900x.json'));
const rawMemory = memorySeries(standard);
data.memory = {};
for (const [phase, values] of Object.entries(rawMemory)) {
  data.memory[phase] = {
    pillow: values.pillow,
    vanilla: values.vanilla,
    spigot: values.spigot,
    paper: values.paper
  };
}

const small = JSON.parse(read('benchmarks/results/small_ryzen_9900x.json'));
const live = JSON.parse(read('benchmarks/results/live_ryzen_9900x.json'));
const elastic = JSON.parse(read('benchmarks/results/elastic_ryzen_9900x.json'));
data.budget = budgetSeries(small, live, standard, read('benchmarks/memory/small-linux.args'),
  elastic, read('benchmarks/memory/elastic-linux.args'));

const compilerTables = ['standard', 'small'].map(mode => {
  const study = JSON.parse(read('benchmarks/results/c2_' + mode + '_ryzen_9900x.json'));
  const {rows} = compilerSeries(study, mode === 'small' ? small : standard, standard,
    read('benchmarks/memory/' + mode + '-c2-linux.args'));
  const pillowRows = [rows[0], rows[1]];
  const labels = ['PillowMC', 'PillowMC · C2'];
  if (mode === 'small') {
    const tiered = compilerSeries(JSON.parse(read('benchmarks/results/tiered_small_ryzen_9900x.json')),
      small, standard, read('benchmarks/memory/small-tiered-linux.args'), 'tiered');
    pillowRows.push(tiered.rows[1]);
    labels.push('PillowMC · tuned');
  }
  const title = mode === 'small' ? '2 logical CPUs · 512 MiB Java heap limit' : '24 logical CPUs · 4 GiB Java heap limit';
  return '<table><caption>' + title + '</caption><thead><tr><th>Profile</th><th>Ready</th><th>1,024 chunks</th>' +
    '<th>Released</th></tr></thead><tbody>' + pillowRows.map(({ready, loaded, released}, index) =>
      '<tr><th scope="row">' + labels[index] + '</th><td>' + ready.toFixed(2) + ' s</td><td>' +
      loaded.toFixed(2) + ' MiB</td><td>' + released.toFixed(2) + ' MiB</td></tr>').join('') + '</tbody></table>';
});

const packets = JSON.parse(read('benchmarks/results/packets_ryzen_9900x.json'));
data.packets = packetSeries(packets);
data.wires = wireSeries(JSON.parse(read('benchmarks/results/wires_ryzen_9900x.json')));
data.mobs = mobSeries(JSON.parse(read('benchmarks/results/mob_contacts_ryzen_9900x.json')));
data.tracking = {
  12: trackingSeries(JSON.parse(read('benchmarks/results/tracking_ryzen_9900x.json'))),
  48: trackingSeries(JSON.parse(read('benchmarks/results/tracking_48_ryzen_9900x.json')), 48)
};
const compression = JSON.parse(read('benchmarks/results/compression_i5_12600k.json'));
data.compression = compressionSeries(compression);
data.pi4 = pi4Series(JSON.parse(read('benchmarks/results/pi4_wave_v_arm64.json')));

for (const cpu of ['one', 'many']) {
  data.world[cpu] = {};
  for (const phase of ['first', 'sustained', 'all']) {
    const rates = data.world[cpu][phase] = {};
    for (const engine of ['pillow', 'paper', 'c2me']) {
      rates[engine] = positive(world[cpu][engine][phase].cps);
    }
  }
}
for (const count of [10000, 50000, 100000]) {
  const rates = data.hopper[count] = {};
  for (const engine of ['pillow', 'vanilla', 'stock']) {
    rates[engine] = positive(hopper.mixed[engine][count].median_mspt);
  }
}

rmSync('_site', { recursive: true, force: true });
cpSync('site', '_site', { recursive: true });
posters(data);

const hashes = {};
for (const asset of ['style.css', 'downloads.js', 'site.js']) {
  hashes[asset] = createHash('sha256').update(read('site/' + asset)).digest('hex').slice(0, 12);
}
if (existsSync('site/wiki/wiki.css')) {
  hashes['wiki.css'] = createHash('sha256').update(read('site/wiki/wiki.css')).digest('hex').slice(0, 12);
}

// Keep new markup from loading cached scripts or styles from an older deployment.
let template = read('site/index.html').replace('COMPILER_TABLES', compilerTables.join(''));
const connected = connectedMemory(JSON.parse(read('benchmarks/results/elastic_connected_ryzen_9900x.json')),
  JSON.parse(read('benchmarks/results/elastic_plugins_48_ryzen_9900x.json')));
template = template.replace('CONNECTED_MEASUREMENTS', Object.entries(connected).map(([key, result]) =>
  '<tr><th scope="row">' + (key === 'pillow' ? 'PillowMC' : 'Stock Spigot') + '</th><td>' + result.pss.toFixed(2) +
  ' MiB</td><td>' + result.live.toFixed(2) + ' MiB</td></tr>').join(''));

const downloads = JSON.parse(read('site/downloads.json'));
template = template.replace('DOWNLOAD_DATA', () => JSON.stringify(downloads).replaceAll('<', '\\u003c'));
for (const asset of ['style.css', 'downloads.js', 'site.js']) {
  template = template.replaceAll('"' + asset + '"', '"' + asset + '?v=' + hashes[asset] + '"');
}
writeFileSync('_site/index.html', template.replace('BENCHMARK_DATA', JSON.stringify(data)));

// Cache-bust stylesheets on every Wiki page.
if (existsSync('_site/wiki')) {
  for (const file of readdirSync('_site/wiki')) {
    if (!file.endsWith('.html')) continue;
    let html = read('_site/wiki/' + file);
    html = html.replaceAll('"../style.css"', '"../style.css?v=' + hashes['style.css'] + '"');
    if (hashes['wiki.css']) {
      html = html.replaceAll('"wiki.css"', '"wiki.css?v=' + hashes['wiki.css'] + '"');
    }
    html = html.replaceAll('COMPILER_TABLES', compilerTables.join(''));
    html = html.replaceAll('CONNECTED_MEASUREMENTS', Object.entries(connected).map(([key, result]) =>
      '<tr><th scope="row">' + (key === 'pillow' ? 'PillowMC' : 'Stock Spigot') + '</th><td>' + result.pss.toFixed(2) +
      ' MiB</td><td>' + result.live.toFixed(2) + ' MiB</td></tr>').join(''));
    writeFileSync('_site/wiki/' + file, html);
  }
}
