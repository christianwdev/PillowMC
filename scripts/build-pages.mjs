import { execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import {
  aotSeries, budgetSeries, compilerSeries, compressionSeries, connectedMemory, generationPair,
  eventSeries, mobSeries, packetSeries, pi4Series, trackingSeries, wireSeries, versionRates, publicMemory
} from './site-results.mjs';
import { posters } from './site-posters.mjs';
import { releaseCatalog } from '../site/src/releases.mjs';

const target = process.argv.find(arg => arg.startsWith('--target='))?.slice(9) ?? 'gh-pages';
if (!['gh-pages','cloudflare'].includes(target)) throw new Error('Invalid build target');
const dev = process.argv.includes('--dev');
const github = !dev && target === 'gh-pages';
const base = github ? '/PillowMC/' : '/';
const output = github ? '_site' : 'dist';

const read = file => readFileSync(file, 'utf8');
const result = name => JSON.parse(read('benchmarks/results/' + name + '_ryzen_9900x.json'));
const world = result('comparison');
const worldPillow = result('generation_pair');
const hopper = result('hoppers');

function positive(value) {
  if (!(Number.isFinite(value) && value > 0)) throw new Error('Missing or invalid benchmark result');
  return value;
}

// Export only the plotted comparison series (Spigot, Vanilla, Paper, Fabric+C2ME, Raspberry Pi 4).
const data = { world: {}, hopper: {} };
data.aot = aotSeries(result('aot'),
  result('aot_small'));
data.events = eventSeries(result('events_b2'));

const standard = result('memory');
data.memory = publicMemory(result('memory_b2'));

const small = result('small');
const live = result('live');
const liveB2 = result('live_b2');
const elastic = result('elastic');
data.budget = budgetSeries(small, live, standard, read('benchmarks/memory/small-linux.args'),
  elastic, read('benchmarks/memory/elastic-linux.args'));
data.budget.small = publicMemory(result('small_b2'), true);
for (const [k, phase] of [['idle', 'idle'], ['1024', 'loaded'], ['released', 'released']]) {
  data.budget.live[k] = {
    pillow: positive(liveB2.builds.pillow.median_mib[phase]),
    vanilla: positive(liveB2.builds.vanilla.median_mib[phase]),
    spigot: positive(liveB2.builds.spigot.median_mib[phase])
  };
}

const compilerTables = ['standard', 'small'].map(mode => {
  const study = JSON.parse(read('benchmarks/results/c2_' + mode + '_ryzen_9900x.json'));
  const {rows} = compilerSeries(study, mode === 'small' ? small : standard, standard,
    read('benchmarks/memory/' + mode + '-c2-linux.args'));
  const pillowRows = [rows[0], rows[1]];
  const labels = ['PillowMC', 'PillowMC · C2'];
  if (mode === 'small') {
    const tiered = compilerSeries(result('tiered_small'),
      small, standard, read('benchmarks/memory/small-tiered-linux.args'), 'tiered');
    pillowRows.push(tiered.rows[1]);
    labels.push('PillowMC · tuned');
  }
  const title = mode === 'small' ? '2 logical CPUs · 512 MiB Java heap limit' : '24 logical CPUs · 4 GiB Java heap limit';
  return {title, rows: pillowRows.map(({ready, loaded, released}, i) => ({label:labels[i], ready, loaded, released}))};
});

const packets = result('packets');
data.packets = packetSeries(packets);
data.wires = wireSeries(result('wires_b2'));
data.mobs = mobSeries(result('mob_contacts_b2'));
data.tracking = {
  12: trackingSeries(result('tracking_b2')),
  48: trackingSeries(result('tracking_48_b2'), 48)
};
const compression = result('compression_b2');
data.compression = compressionSeries(compression);
const pi = JSON.parse(read('benchmarks/results/pi4_wave_v_arm64.json'));
data.pi4 = pi4Series(pi);
data.pi4.startup = {
  pillow:positive(pi.generation_625_chunks.pillow_wave_v_vector.startup_s),
  stock:positive(pi.generation_625_chunks.stock_spigot.startup_s)
};
const {adaptive, fixed_6} = result('compact').results;
if (adaptive.overworld.records !== 75690 || fixed_6.overworld.records !== adaptive.overworld.records)
  throw new Error('Mismatched storage workloads');
data.storage = {pillow: positive(adaptive.overworld.region_bytes)/1048576, fixed: positive(fixed_6.overworld.region_bytes)/1048576};
const validated = generationPair(worldPillow, world, result('compression'));

for (const cpu of ['one', 'many']) {
  data.world[cpu] = {};
  for (const phase of ['first', 'sustained', 'all']) {
    const rates = data.world[cpu][phase] = {};
    rates.pillow = validated[cpu].pillow[phase];
    for (const engine of ['paper', 'c2me']) {
      const sample = world[cpu][engine][phase];
      if (Math.abs(positive(sample.chunks) / positive(sample.wall_s) - positive(sample.cps)) > 0.00501)
        throw new Error('Mismatched generation rate for ' + engine);
      rates[engine] = sample.cps;
    }
  }
}
for (const count of [10000, 50000, 100000]) {
  const rates = data.hopper[count] = {};
  for (const engine of ['pillow', 'vanilla', 'stock']) {
    rates[engine] = positive(hopper.mixed[engine][count].median_mspt);
  }
}

const connected = connectedMemory(result('elastic_connected'),
  result('elastic_plugins_48'));

const catalog = JSON.parse(read('site/downloads.json'));
const all5 = existsSync('benchmarks/results/all5_ryzen_9900x.json') ? result('all5') : null;
const showcase2641 = existsSync('benchmarks/results/showcase_2641_ryzen_9900x.json') ? result('showcase_2641') : null;
const versions = versionRates(all5, catalog.versions.map(v => v.minecraft)).map(row => {
  const run = all5?.versions?.[row.minecraft];
  if (!run?.r2048 || !row.cps) return {...row, run:null};
  const {chunks, seconds} = run.r2048;
  if (run.error_lines !== 0 || run.r2048.cps !== row.cps ||
      Math.abs(positive(chunks) / positive(seconds) - row.cps) > 0.5)
    throw new Error('Mismatched generation run for ' + row.minecraft);
  return {...row, run:{chunks, seconds, boot:positive(run.boot_seconds)}};
});
if (all5 && versions.some(v => !v.cps)) console.warn('Incomplete multi-version pregen data. Using labeled reference rates where needed.');
const latestRun = versions[0];
const ryzenGen2641 = showcase2641 && latestRun?.cps
  ? {
      pillow: positive(latestRun.cps),
      stock: positive(showcase2641.stock_generation.cps)
    }
  : data.world.many.sustained;
const ryzenMem2641 = showcase2641
  ? {
      pillow: positive(showcase2641.boot_and_idle_2g.pillow.idle_rss_mib),
      stock: positive(showcase2641.boot_and_idle_2g.stock.idle_rss_mib)
    }
  : data.memory[1024];
const ryzenBoot2641 = showcase2641
  ? {
      pillow: positive(showcase2641.boot_and_idle_2g.pillow.warm_wall_s),
      stock: positive(showcase2641.boot_and_idle_2g.stock.warm_wall_s)
    }
  : {pillow:data.aot.many.ready['bundled-aot'], standard:data.aot.many.ready.standard};
const benchmarks = {
  versions,
  reference: showcase2641 ? showcase2641.minecraft : worldPillow.minecraft,
  legacyReference: worldPillow.minecraft,
  ryzen: {
    generation: ryzenGen2641,
    memory: ryzenMem2641,
    startup: ryzenBoot2641,
    gameplay: data.hopper[100000],
    storage: data.storage
  },
  pi4: {
    generation:{pillow:data.pi4.genCps.pillow, stock:data.pi4.genCps.stock},
    memory:data.pi4.ram1g.peak, startup:data.pi4.startup
  },
  compilerTables, connected
};
mkdirSync('site/src/data', {recursive:true});
writeFileSync('site/src/data/benchmarks.json', JSON.stringify(benchmarks, null, 2) + '\n');

let snapshot;
if (process.env.RELEASES_SNAPSHOT_PATH) {
  try { snapshot = JSON.parse(read(process.env.RELEASES_SNAPSHOT_PATH)); }
  catch (error) { console.warn('Using committed release snapshot:', error.message); }
}
const releases = releaseCatalog(catalog, snapshot);

// Pages workflows call this entry point directly on a clean checkout.
if (!existsSync('site/node_modules/vite/package.json')) {
  const windows = process.platform === 'win32';
  execFileSync(windows ? 'npm.cmd' : 'npm', ['ci','--prefix','site','--include=dev','--no-audit','--no-fund'],
    {stdio:'inherit', shell:windows});
}
const {build, createServer} = await import('../site/vite.mjs');
const config = {root:resolve('site'), base, define:{__RELEASES__:JSON.stringify(releases)}};
if (dev) {
  const posterDir = resolve('site/node_modules/.posters');
  mkdirSync(posterDir, {recursive:true});
  posters(data, posterDir);
  const server = await createServer({...config, plugins:[{
    name:'local-posters',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        if (!/^\/pillowmc-[a-z0-9-]+\.svg$/.test(req.url) || !existsSync(posterDir + req.url)) return next();
        res.setHeader('Content-Type', 'image/svg+xml');
        res.end(read(posterDir + req.url));
      });
    }
  }]});
  await server.listen();
  server.printUrls();
} else {
  await build({...config, build:{outDir:resolve(output), emptyOutDir:true}});
  const ssr = resolve('site/node_modules/.ssr');
  await build({...config, publicDir:false, build:{ssr:'src/server.tsx', outDir:ssr, emptyOutDir:true}});
  const {routes, render} = await import(pathToFileURL(resolve(ssr, 'server.js')));
  const template = read(output + '/index.html');
  for (const route of routes) {
    const {head, html} = render(route);
    mkdirSync(output + route, {recursive:true});
    writeFileSync(output + route + '/index.html', template.replace('<!--head-->', () => head)
      .replace('<!--app-->', () => html));
  }
  const urls = routes.map(route => '<url><loc>https://pillowmc.net' + route + '</loc></url>');
  writeFileSync(output + '/sitemap.xml', '<?xml version="1.0" encoding="UTF-8"?>\n' +
    '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">\n' + urls.join('\n') + '\n</urlset>\n');
  posters(data, output);
  console.log('Prerendered ' + routes.length + ' routes in ' + output + ' with base ' + base);
}
