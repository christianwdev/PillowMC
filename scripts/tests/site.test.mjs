import { test } from 'node:test';
import { execFileSync } from 'node:child_process';
import assert from 'node:assert/strict';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { runInNewContext } from 'node:vm';
import { aotSeries, budgetSeries, compilerSeries, compressionSeries, connectedMemory, eventSeries, generationPair, memorySeries, mobSeries, packetSeries, pi4Series, trackingSeries, wireSeries } from '../site-results.mjs';

test('Every homepage section and wiki page is linked cleanly with valid targets', () => {
  const html = readFileSync('site/index.html', 'utf8');
  const nav = html.match(/<nav\b[^>]*>([\s\S]*?)<\/nav>/)[1];
  const sections = [...html.matchAll(/<section\b[^>]*\bid="([^"]+)"/g)].map(match => match[1]);
  const links = [...nav.matchAll(/href="#([^"]+)"/g)].map(match => match[1]);
  assert.deepEqual(sections, ['why', 'downloads', 'benchmarks', 'estimate', 'wiki-hub']);
  assert.ok(html.includes('<title>PillowMC</title>') && html.includes('<h1>PillowMC</h1>'));
  assert.match(html, /href="#downloads">.*Download 26\.3/);
  assert.match(html, /href="#benchmarks">See benchmarks/);
  assert.match(html, /href="wiki\/index\.html".*Read the Wiki/);
  assert.equal(new Set(sections).size, sections.length);
  assert.deepEqual(links.sort(), sections.sort());
  for (const [, id] of html.matchAll(/href="#([^"]+)"/g)) assert.ok(html.includes(' id="' + id + '"'), id);
  for (const selectId of ['mem-host', 'play-test', 'est-host', 'opt-platform', 'opt-heap', 'opt-profile']) {
    assert.ok(html.includes('id="' + selectId + '"'), 'Missing dropdown #' + selectId);
  }
  assert.ok(!html.includes('id="world-host"'), 'Homepage should not duplicate world generation into a second conflicting card');

  const wikiPages = ['index.html', 'configuration.html', 'commands.html', 'tuning.html', 'storage.html', 'benchmarks.html', 'developers.html'];
  for (const page of wikiPages) {
    const content = readFileSync('site/wiki/' + page, 'utf8');
    assert.ok(content.includes('wiki.css'), page);
    assert.ok(content.includes('aria-current="page"'), page);
    for (const other of wikiPages) assert.ok(content.includes('href="' + other + '"'), page + ' -> ' + other);
  }
});

const catalog = JSON.parse(readFileSync('site/downloads.json', 'utf8'));
const downloads = {};
runInNewContext(readFileSync('site/downloads.js', 'utf8'), downloads);

test('Download catalog identifies a verified source fallback, workflow and both helpers', () => {
  assert.equal(catalog.repo, 'christianwdev/PillowMC');
  const base = 'https://github.com/' + catalog.repo;
  assert.equal(catalog.releases, base + '/releases');
  assert.equal(catalog.workflow, base + '/blob/main/.github/workflows/release.yml');
  assert.deepEqual(catalog.helpers, {unix:base + '/blob/main/scripts/pillow-aot.sh',
    windows:base + '/blob/main/scripts/pillow-aot.ps1'});
  assert.deepEqual(catalog.versions.map(v => v.minecraft), ['26.3', '26.4.1', '26.2', '26.1.2', '1.21.11']);
  assert.equal(catalog.versions[0].latest.commit, '530d234');
  assert.equal(new Set(catalog.versions.map(v => v.minecraft)).size, catalog.versions.length);
  for (const {minecraft, java, jar, latest} of catalog.versions) {
    assert.match(minecraft, /^\d+\.\d+(\.\d+)?$/);
    assert.equal(java, minecraft === '1.21.11' ? '21+' : '25+');
    assert.equal(jar, 'pillowmc-' + minecraft + '.jar');
    assert.equal(latest.branch, 'main');
    assert.match(latest.commit, /^[a-f0-9]{7,40}$/);
    assert.equal(new Date(latest.date).toISOString().slice(0,10), latest.date);
    assert.equal(latest.source, base + '/tree/' + latest.commit + '#build-from-source');
    assert.match(latest.instructions, /BuildTools.*apply-patches\.ps1/);
  }
});

test('Release list accepts matching server assets only and preserves published checksums', () => {
  const version = catalog.versions[0], tag = 'v26.3-b1', sha = 'f'.repeat(64);
  const name = 'pillowmc-26.3-' + tag + '.jar';
  const url = catalog.releases + '/download/' + tag + '/' + name;
  const jar = {name, browser_download_url:url, digest:'sha256:' + sha, state:'uploaded'};
  const release = {tag_name:tag, published_at:'2026-12-14T00:00:00Z', assets:[jar],
    target_commitish:'main', body:'- **Commit**: 9b74a8c'};
  const parse = items => downloads.publishedBuilds(items, catalog.repo, version);
  assert.equal(parse([]).length, 0);
  const builds = parse([null, {}, {...release, draft:true}, {...release, published_at:null},
    {...release, assets:[{...jar, name:'sources.jar'}]}, {...release, assets:[{...jar, browser_download_url:'https://example.com/a.jar'}]},
    {...release, tag_name:'v26.4'}, {...release, assets:[]}, release]);
  assert.equal(builds.length, 1);
  assert.equal(builds[0].download, url);
  assert.equal(builds[0].changelog, catalog.releases + '/tag/' + tag);
  assert.equal(builds[0].commit, '9b74a8c');
  assert.equal(builds[0].sha, sha);
  delete jar.digest;
  release.body = '- **SHA-256 (' + name + ')**: ' + sha;
  assert.equal(parse([release])[0].sha, sha);
  release.body = null;
  release.assets.push({name:name + '.sha256', browser_download_url:url + '.sha256'});
  const [partial] = parse([release]);
  assert.equal(partial.commit, null);
  assert.equal(partial.sha, undefined);
  assert.equal(partial.checksum, url + '.sha256');
});

test('Baked-in published snapshot resolves latest tags and verified JAR downloads for all 5 versions', () => {
  assert.ok(Array.isArray(catalog.published) && catalog.published.length >= 5);
  const latest = downloads.latestBuildsByVersion(catalog.published, catalog.repo, catalog.versions);
  for (const v of catalog.versions) {
    const build = latest[v.minecraft];
    assert.ok(build, 'Missing published build for MC ' + v.minecraft);
    assert.match(build.tag, new RegExp('^v' + v.minecraft.replaceAll('.', '\\.') + '(?:\\.\\d+)?$'));
    assert.match(build.sha, /^[0-9a-f]{64}$/);
    assert.ok(build.download.startsWith(catalog.releases + '/download/' + build.tag + '/'));
    assert.match(build.commit, /^[0-9a-f]{7,40}$/);
    assert.equal(downloads.releaseChannel(build), 'Stable');
  }
  const v263 = downloads.publishedBuilds(catalog.published, catalog.repo, catalog.versions[0]);
  assert.ok(v263.length >= 6, 'Expected full 26.3 release history');
  assert.equal(v263[0].tag, 'v26.3.0');
  assert.equal(v263[1].tag, 'v26.3-rc1');
  assert.equal(v263[2].tag, 'v26.3-b5');
  assert.equal(v263[3].tag, 'v26.3-b4');
  assert.equal(v263[4].tag, 'v26.3-b2');
  assert.equal(v263[5].tag, 'v26.3-b1');
  assert.equal(downloads.releaseChannel(v263[0]), 'Stable');
  assert.equal(downloads.releaseChannel(v263[1]), 'RC');
  assert.equal(downloads.releaseChannel(v263[2]), 'Beta');
  assert.equal(downloads.releaseChannel(v263[5]), 'Stable');
});

test('All 48 launch combinations keep training and native settings aligned and exclude Vector from AOT', () => {
  const {jar} = catalog.versions[0];
  for (const platform of ['unix','windows']) for (const heap of ['512M','2G','4G','8G'])
    for (const profile of ['standard','aot','vector']) for (const native of [true,false]) {
      const {launch, setup} = downloads.launchCommands({platform, heap, profile, native, jar});
      assert.ok(launch.includes('-Xmx' + heap + ' ') && launch.endsWith('-jar ' + jar + ' --nogui'));
      assert.equal(launch.includes('-XX:AOTCache=pillow.aot'), profile === 'aot');
      assert.equal(launch.includes('--add-modules=jdk.incubator.vector'), profile === 'vector');
      assert.equal(launch.includes('--enable-native-access=ALL-UNNAMED'), native);
      assert.equal(launch.includes('-Dpillowmc.libdeflate='), native);
      if (profile !== 'aot') assert.equal(setup, '');
      else {
        const prefix = platform === 'unix' ? './scripts/pillow-aot.sh --jar pillowmc-26.3.jar --accept-eula --heap '
          : '.\\scripts\\pillow-aot.ps1 -Jar pillowmc-26.3.jar -AcceptEula -Heap ';
        assert.ok(setup.startsWith(prefix + heap));
        assert.equal(setup.includes(platform === 'unix' ? '--libdeflate' : '-Libdeflate'), native);
        if (native) assert.ok(setup.includes(launch.match(/-Dpillowmc\.libdeflate=([^"]+)/)[1]));
      }
    }
  const j21 = downloads.launchCommands({platform: 'unix', heap: '2G', profile: 'aot', native: false, jar: 'pillowmc-1.21.11.jar', java: '21+'});
  assert.ok(!j21.launch.includes('-XX:+UseCompactObjectHeaders') && !j21.launch.includes('-XX:AOTCache='), 'Java 21+ launch must omit Java 25-only flags');
  assert.equal(j21.setup, '');
});

test('AOT startup matches both passes, the saved-world medians and published cache measurements', () => {
  const data = read('aot'), small = read('aot_small');
  const result = aotSeries(data, small);
  const docs = readFileSync('benchmarks/memory/aot.md', 'utf8');
  for (const [cpu, count] of [['many',24], ['one',1], ['small',2]]) {
    const names = {standard:'Standard JAR', 'bundled-aot':'JAR with AOT', 'classpath-aot':'Direct classpath with AOT'};
    if (cpu !== 'small') Object.assign(names, {classpath:'Direct classpath', vector:'JAR with Vector API'});
    for (const [engine, label] of Object.entries(names)) {
      const ready = result[cpu].ready[engine].toLocaleString('en-US', {minimumFractionDigits:2, maximumFractionDigits:2});
      const save = result[cpu].save?.[engine].toLocaleString('en-US', {minimumFractionDigits:2, maximumFractionDigits:2});
      const row = count === 2 ? [label,ready] : [count,label,ready,save];
      assert.ok(docs.includes('| ' + row.join(' | ') + ' |'), row.join(' '));
    }
  }
  assert.equal(result.small.save, undefined);
  assert.equal(result.cache.classes, 4299);
  assert.equal(result.cache.profiles, 15088);
  assert.equal(result.cache.mib.toFixed(1), '145.7');
  for (const change of [
    d => d.java[1] = 'JDK 21', d => d.cpu = 'unknown', d => d.native_sha256 = d.jar_sha256,
    d => d.caches.bundled.linked_classes = 0, d => d.caches.classpath.method_profiles = NaN,
    d => d.caches.bundled.bytes = -1, d => d.order.reverse(), d => d.warmup_radius_chunks++,
    d => d.one.standard.forward.cpus = [9], d => d.one.classpath.reverse.threads++,
    d => d.many.vector.reverse.engine = 'standard', d => d.many.standard.forward.seed = '0',
    d => d.many['bundled-aot'].reverse.stages.ready.wall_s = Infinity,
    d => d.one['classpath-aot'].forward.stages.warmup.wall_s = 0,
    d => d.one.standard.reverse.windows.reverse(), d => d.many.classpath.reverse.windows[0].chunks--
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => aotSeries(copy, small));
  }
  for (const change of [d => d.standard.pop(), d => d['bundled-aot'][1].still_loaded++,
    d => d.standard[0].cpus.pop(), d => d['classpath-aot'][2].startup_s = -1,
    d => d.standard[2].kib[1024].processes++, d => delete d.standard[1].kib.released]) {
    const copy = structuredClone(small);
    change(copy);
    assert.throws(() => aotSeries(data, copy));
  }
});

test('Event dispatch validates all four alternating pairs and computes median total milliseconds', () => {
  const data = read('events');
  assert.deepEqual(eventSeries(data), {
    single:{calls:2000000, pillow:10.8677885, stock:16.416803},
    multi:{calls:500000, pillow:15.29195, stock:26.1460175}
  });
  for (const change of [
    d => d.builds.pillow = d.builds.stock, d => d.samples.reverse(), d => d.samples.pop(),
    d => d.samples[2].round++, d => d.singleCalls--, d => d.multiCalls++, d => d.checksum = 'wrong',
    d => d.samples[5].checksum = 'bad', d => d.samples[4].singleNs = Infinity, d => d.samples[1].multiNs = 0,
    d => d.samples[7].multiBytes = -1, d => delete d.samples[0].singleBytes
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => eventSeries(copy));
  }
});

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
  assert.deepEqual(data.builds, read('mob_contacts').builds);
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
  const data = read('mob_contacts');
  const result = mobSeries(data);
  const summary = [result.tick50.pillow, result.tick50.stock].map(value => value.toFixed(2) + ' ms/tick').join(' | ');
  assert.ok(readFileSync('README.md', 'utf8').includes('640 pigs | ' + summary + ' |'));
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
  assert.equal(check(data).many.pillow.sustained, 2597.18);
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
  assert.equal(Math.round(series.rate.native), 6633);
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

  // Four-engine FastDeflater benchmark (stock, jdk fallback, fast default, native libdeflate)
  const fastData = JSON.parse(readFileSync('benchmarks/results/compression_i5_12600k.json', 'utf8'));
  const fastSeries = compressionSeries(fastData);
  assert.equal(fastSeries.bytes.jdk, fastSeries.bytes.stock);
  assert.ok(fastSeries.rate.pillow > fastSeries.rate.stock * 3.5);
  assert.ok(fastSeries.rate.native > fastSeries.rate.stock * 3.5);
  assert.ok(fastSeries.bytes.native < fastSeries.bytes.pillow);
  assert.ok(fastSeries.heap.pillow < 20 && fastSeries.heap.stock > 40000);
  for (const row of fastData.samples) row.passes[0].ns = 1;
  assert.deepEqual(compressionSeries(fastData), fastSeries);
  for (const change of [
    d => d.samples.pop(),
    d => d.samples[0].passes[1].bytes++,
    d => d.corpus_bytes++,
    d => d.hashes.stock = d.hashes.candidate
  ]) {
    const copy = structuredClone(fastData);
    change(copy);
    assert.throws(() => compressionSeries(copy));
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
  checkPlugins(clients, builds, operations, session);
});

function checkPlugins(clients, builds, operations, session) {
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
}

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

test('Published gameplay tables agree with the raw runs', () => {
  const workload = readFileSync('benchmarks/tracking/README.md', 'utf8');
  const mobs = mobSeries(read('mob_contacts')), wires = wireSeries(read('wires'));
  for (const [key, label] of [['pillow','PillowMC'], ['stock','Stock Spigot']]) {
    const mobRow = [label, mobs.tick50[key].toFixed(2) + ' ms', mobs.tick95[key].toFixed(2) + ' ms',
      mobs.allocation[key].toFixed(2) + ' MiB'];
    assert.ok(workload.includes('| ' + mobRow.join(' | ') + ' |'), label + ' active mobs');
    for (const [mode, name] of [['plain','Off'], ['listeners','On']]) {
      const row = [name, label, wires[mode].time[key].toFixed(2) + ' µs', wires[mode].allocation[key].toFixed(2) + ' KiB'];
      assert.ok(workload.includes('| ' + row.join(' | ') + ' |'), label + ' wire ' + mode);
    }
  }
  const events = read('events');
  assert.deepEqual(events.builds, read('mob_contacts').builds);
  assert.equal(events.samples.length, 8);
  assert.ok(events.samples.every(s => s.checksum === events.checksum && s.singleNs > 0 && s.multiNs > 0));
});

const profile = readFileSync('benchmarks/memory/small-linux.args', 'utf8');
const profileHash = createHash('sha256').update(profile).digest('hex');

test('Memory build regression evidence covers the entire suite and the small-profile recheck', () => {
  const {builds} = read('live');
  checkRegressions(read('memory_regressions'), {pillow:builds.pillow.sha256, stock:builds.spigot.sha256},
    ['FlatPalette','LegacyBlocks','StateTransitions','TickQueues','ChunkWrappers','SaveSnapshots','Reload','NormalFlight']);
});

test('Active mob measurements match the regression, plugin restart and 512 MiB connected runs', () => {
  const {builds} = read('mob_contacts');
  const checks = read('mob_contact_checks');
  checkRegressions(checks, builds, ['Gameplay','Movement','ActiveMobs','StockActiveMobs','FastFlight']);
  for (const batch of [checks.suite, checks.recheck]) {
    assert.equal(batch.flight.FastFlight.saved, 3725);
    for (const state of Object.values(batch.flight)) assert.equal(state.saved, state.loaded);
  }
  assert.deepEqual(checks.connected.profile, {name:'small-linux', sha256:profileHash});
  assert.equal(checks.additional_small_flights.length, 2);
  for (const run of checks.additional_small_flights) {
    assert.equal(run.sha256, builds.pillow);
    assert.deepEqual(run.profile, checks.connected.profile);
    assert.equal(run.phase, 'settle');
    assert.equal(run.saved, 3725);
    assert.equal(run.loaded, run.saved);
    assert.equal(run.received - run.forgotten, run.loaded);
    assert.equal(run.missing + run.extra, 0);
  }
  checkPlugins(48, builds, checks.operations, checks.connected);
});

function checkRegressions({suite, recheck, profile_sha256}, builds, expected) {
  assert.equal(profile_sha256, profileHash);
  for (const batch of [suite, recheck]) {
    assert.equal(batch.pillow, builds.pillow);
    assert.equal(batch.spigot, builds.stock);
    for (const state of Object.values(batch.flight)) {
      assert.equal(state.phase, 'settle');
      assert.equal(state.loaded, state.received - state.forgotten);
      assert.ok(state.loaded > 0 && !state.missing && !state.extra);
    }
  }
  assert.equal(Object.keys(suite.flight).length, 5);
  assert.equal(Object.keys(recheck.flight).length, 1);
  const cases = new Set(['Compile', ...execFileSync(process.execPath, ['scripts/test.mjs', '--list'], {encoding:'utf8'})
    .split(/\r?\n/).filter(line => /^\w+ \w+$/.test(line)).map(line => line.split(' ')[1])]);
  const recorded = suite.results.map(r => r.name);
  assert.ok(recorded.length >= 57 && recorded[0] === 'Compile');
  assert.equal(new Set(recorded).size, recorded.length);
  assert.ok(recorded.every(name => cases.has(name)));
  assert.ok(suite.results.every(r => r.status === 'passed'));
  assert.deepEqual(recheck.results.map(r => r.name).sort(), ['Compile', ...expected].sort());
  assert.ok(recheck.results.every(x => x.status === 'passed'));
}

for (const mode of ['small', 'elastic']) {
  test(mode + ' plugin runs used seven pinned plugins and the measured JARs and profile', () => {
    const study = read(mode);
    for (const clients of [12,48]) {
      const result = read(mode + (clients === 12 ? '_plugins' : '_plugins_48'));
      assert.equal(result.profile.sha256, study.profile_sha256);
      assert.equal(result.profile.name, mode + '-linux');
      if (mode === 'elastic') assert.deepEqual(result.environment, study.environment);
      assert.equal(result.lock, read('mobs_plugins').lock);
      assert.deepEqual(result.plugins, read('mobs_plugins').plugins);
      assert.equal(result.joinIntervalMs, clients === 48 ? 200 : 0);
      assert.equal(result.preventCramming, clients === 48);
      assert.deepEqual(result.passed.map(row => row.server), ['stock','pillow']);
      for (const row of result.passed) {
        assert.equal(result.builds[row.server], study.builds[row.server === 'stock' ? 'spigot' : 'pillow'].sha256);
        assert.deepEqual(row, {server:row.server, clients, stands:1024, queryHits:clients * 512 * 100});
      }
    }
  });
}

test('All seven plugin operations survived restart on the measured binaries', () => {
  const report = read('memory_operations');
  const reference = read('elastic_plugins_48');
  assert.equal(report.lock, reference.lock);
  assert.equal(report.profiled, false);
  assert.equal(Object.keys(report.stock.dependencies).length, 15);
  assert.deepEqual(report.stock.dependencies, report.pillow.dependencies);
  for (const name of ['stock', 'pillow']) {
    assert.equal(report[name].binary, reference.builds[name]);
    for (const phase of ['write', 'read']) {
      const result = report[name].phases[phase];
      assert.equal(result.phase, phase);
      assert.deepEqual(result.checks, read('plugins').stock.phases.write.checks);
      assert.deepEqual(Object.keys(result.versions).sort(), [...reference.plugins].sort());
      assert.deepEqual(result.versions, report.stock.phases.write.versions);
    }
  }
});

test('Memory under plugin load uses the same verified workload in both starting orders', () => {
  const data = read('elastic_connected'), reference = read('elastic_plugins_48');
  const table = connectedMemory(data, reference);
  const docs = readFileSync('benchmarks/memory/README.md', 'utf8');
  for (const [key, label] of [['pillow','PillowMC'], ['stock','Spigot']]) {
    assert.ok(docs.includes('| ' + label + ' | ' + table[key].pss.toFixed(2) + ' MiB | ' + table[key].live.toFixed(2) + ' MiB |'));
  }
  for (const change of [
    d => d.profile.sha256 = 'wrong',
    d => d.passed[0].queryHits--,
    d => d.passed[1].memory.samples_kib.pop(),
    d => d.passed[2].memory.samples_kib[0].pss = 0,
    d => d.passed[3].memory.live_bytes = -1,
    d => d.passed.pop()
  ]) {
    const copy = structuredClone(data);
    change(copy);
    assert.throws(() => connectedMemory(copy, reference));
  }
});

test('Small host stress test keeps the same two JARs and covers each release', () => {
  const study = read('small');
  const repeat = read('small_cycles');
  assert.equal(repeat.cycles, 5);
  assert.deepEqual(repeat.cpus, study.cpus);
  assert.deepEqual(repeat.runs.map(r => r.profile), ['pillow','spigot']);
  for (const {profile, pss_kib} of repeat.runs) {
    assert.equal(study.builds[profile].sha256, repeat.builds[profile]);
    assert.deepEqual(repeat.profiles[profile], [profile, ['java', ...study.flags.slice(0, -1)]]);
    assert.ok(pss_kib.idle > 0 && pss_kib.settled > 0);
    for (let index=1; index<=repeat.cycles; index++) {
      assert.ok(pss_kib['loaded' + index] > 0 && pss_kib['released' + index] > 0);
    }
  }
});

test('Live heap and Linux process comparisons agree with their independent raw samples and tables', () => {
  const small = read('small'), live = read('live'), standard = read('memory');
  const elastic = read('elastic');
  const elasticArgs = readFileSync('benchmarks/memory/elastic-linux.args', 'utf8');
  const {small: pss, live: heap, elastic: tuned} = budgetSeries(small, live, standard, profile, elastic, elasticArgs);
  const docs = readFileSync('benchmarks/memory/README.md', 'utf8');
  const mib = v => v.toFixed(2) + ' MiB';
  for (const [k,name] of Object.entries({pillow:'PillowMC',spigot:'Spigot',vanilla:'Vanilla'})) {
    assert.ok(docs.includes('| ' + [name,...[heap.idle[k],heap[1024][k],heap.released[k]].map(mib)].join(' | ') + ' |'));
    const row = [pss.idle[k], pss[256][k], pss[1024][k], pss.released[k], small.builds[k].median_mib.peak_rss];
    assert.ok(docs.includes('| ' + [name,...row.map(mib)].join(' | ') + ' |'));
    const large = [tuned.idle[k], tuned[256][k], tuned[1024][k], tuned.released[k], elastic.builds[k].median_mib.peak_rss];
    assert.ok(docs.includes('| ' + [name,...large.map(mib)].join(' | ') + ' |'));
  }
  for (const change of [
    (s,l) => l.builds.vanilla.runs[1].phases.released.sections++,
    (s,l) => l.builds.pillow.runs[0].phases.loaded.row_dictionaries = 0,
    (s,l) => l.builds.pillow.runs[0].phases.loaded.committed_kib['Java Heap'] = 1,
    (s,l) => l.builds.spigot.median_mib.idle++,
    (s,l) => l.cpus.pop(),
    s => s.cpus.push(3),
    s => s.flags.pop(),
    s => s.order.reverse(),
    s => s.builds.pillow.runs[1].gc.longest_ms = 0,
    s => s.builds.pillow.runs[0].phases_kib.idle.pss_samples[0] = -1,
    s => s.builds.vanilla.runs[1].peak_rss_kib = 1,
    s => s.builds.spigot.sha256 = s.builds.pillow.sha256,
    s => s.builds.pillow.runs[2].still_loaded++
  ]) {
    const a = structuredClone(small), b = structuredClone(live);
    change(a,b);
    assert.throws(() => budgetSeries(a,b,standard,profile,elastic,elasticArgs));
  }
  for (const change of [
    e => e.environment.MALLOC_ARENA_MAX = '8',
    e => e.cpus.pop(),
    e => e.flags.pop(),
    e => e.builds.spigot.runs[1].phases_kib.released.pss++,
    e => e.builds.pillow.runs[1].still_loaded++
  ]) {
    const altered = structuredClone(elastic);
    change(altered);
    assert.throws(() => budgetSeries(small,live,standard,profile,altered,elasticArgs));
  }
});

for (const [mode, variant] of [['standard','c2'], ['small','c2'], ['small','tiered']]) {
  const key = variant + '_' + mode;
  test(key + ' comparison checks native affinity, JVM settings, timings and equal builds', () => {
    const study = read(key), standard = read('memory');
    const small = mode === 'small';
    const reference = small ? read('small') : standard;
    const args = readFileSync('benchmarks/memory/' + mode + '-' + variant + '-linux.args', 'utf8');
    const {rows, samples} = compilerSeries(study, reference, standard, args, variant);
    assert.equal(rows[0].loaded, reference.builds.pillow.median_mib[1024]);
    assert.equal(rows[1].loaded, samples[1024].pillow);
    if (variant === 'c2') assert.equal(rows[2].loaded, (small ? study : standard).builds.calcite.median_mib[1024]);
    else {
      assert.equal(rows.length, 2);
      assert.deepEqual(study.flags, read('c2_small').flags.filter(flag => flag !== '-XX:-TieredCompilation'));
    }
    const docs = readFileSync('benchmarks/memory/README.md', 'utf8');
    for (const row of rows) {
      assert.ok(docs.includes('| ' + row.ready.toFixed(2) + ' s | ' + row.loaded.toFixed(2) +
        ' MiB | ' + row.released.toFixed(2) + ' MiB |'));
    }
    for (const change of [
      d => d.flags.pop(), d => d.cpus.pop(), d => d.order.shift(),
      d => d.environment.MALLOC_ARENA_MAX = '8',
      d => d.builds.pillow.runs[0].startup_s = 0,
      d => d.builds.pillow.runs[1].gc.longest_ms = 0,
      d => d.builds.pillow.runs[0].peak_rss_kib = 1,
      d => d.builds[small && variant === 'c2' ? 'calcite' : 'pillow'].sha256 = 'wrong',
      d => d.builds[small && variant === 'c2' ? 'calcite' : 'pillow'].runs[1].still_loaded++,
      d => d.builds[small && variant === 'c2' ? 'calcite' : 'pillow'].runs[0].phases_kib[1024].pss_samples.pop()
    ]) {
      const altered = structuredClone(study);
      change(altered);
      assert.throws(() => compilerSeries(altered, reference, standard, args, variant));
    }
  });

  test(key + ' tracking samples cover the same plugin workload in both orders', () => {
    const study = read(key), data = read(key + '_plugins');
    const plugins = read('small_plugins_48');
    assert.deepEqual(data.builds, {pillow:study.builds.pillow.sha256});
    assert.equal(data.lock, plugins.lock);
    assert.deepEqual(data.plugins, plugins.plugins);
    assert.equal(data.joinIntervalMs, 200);
    assert.equal(data.preventCramming, true);
    assert.deepEqual(data[variant], {mode, sha256:study.profile_sha256, arenas:study.environment.MALLOC_ARENA_MAX});
    if (mode === 'small') assert.deepEqual(data.profile, plugins.profile);
    assert.deepEqual(data.passed.map(r => r.server), ['control',variant,variant,'control']);
    for (const {server, memory, tickNanos, ...row} of data.passed) {
      assert.deepEqual({server:'pillow', ...row}, plugins.passed.find(x => x.server === 'pillow'));
      assert.ok(Number.isSafeInteger(tickNanos.p50) && Number.isSafeInteger(tickNanos.p95));
      assert.ok(tickNanos.p50 > 0 && tickNanos.p95 >= tickNanos.p50);
      assert.ok(memory.live_bytes > 0);
      assert.equal(memory.samples_kib.length, 9);
      assert.ok(memory.samples_kib.every(s => s.rss >= s.pss && s.pss > 0));
    }
    const docs = readFileSync('benchmarks/memory/README.md', 'utf8');
    for (const server of ['control', variant]) {
      const rows = data.passed.filter(r => r.server === server);
      const mean = fn => ((fn(rows[0]) + fn(rows[1])) / 2).toFixed(2);
      const pss = mean(r => r.memory.samples_kib.map(s => s.pss).sort((a,b) => a-b)[4] / 1024);
      const live = mean(r => r.memory.live_bytes / 1048576);
      const p50 = mean(r => r.tickNanos.p50 / 1e6);
      const p95 = mean(r => r.tickNanos.p95 / 1e6);
      assert.ok(docs.includes(`| ${pss} MiB | ${live} MiB | ${p50} ms | ${p95} ms |`), key + ' ' + server);
    }
  });
}

test('Memory chart checks the sample medians and unloading', () => {
  const data = read('memory');
  assert.equal(Object.keys(memorySeries(data)['1024']).length, 5);
  const docs = readFileSync('benchmarks/memory/README.md', 'utf8');
  for (const [key, name] of Object.entries({calcite:'Calcite', pillow:'PillowMC', spigot:'Spigot', vanilla:'Vanilla', paper:'Paper'})) {
    const build = data.builds[key];
    const values = ['idle','256','1024','released','peak_rss'].map(k =>
      build.median_mib[k].toLocaleString('en-US', {minimumFractionDigits:2, maximumFractionDigits:2}));
    assert.ok(docs.includes('| ' + [name, ...values].join(' | ') + ' |'), name + ' standard memory');
  }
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

test('Wave V i5-12600K and Raspberry Pi 4 benchmark results share verified build hashes and parity', () => {
  const expectedPillow = 'd622a78464c5f34c6271bdeaab8be992dfa0ce31b397ca1dd0b610220f0de683';
  const expectedStock = '131caf7e2d013c88a14508f856f73939bce2599effc72c8635e1c6d6b65305d0';
  const load = name => JSON.parse(readFileSync(`benchmarks/results/${name}`, 'utf8'));

  const cap40 = load('capacity_full_balanced_wave_v_i5_12600k.json');
  const cap32 = load('capacity_full_balanced_32p_wave_v_i5_12600k.json');
  const wires = load('wires_wave_v_i5_12600k.json');
  const events = load('events_wave_v_i5_12600k.json');
  const mobs = load('mob_contacts_wave_v_i5_12600k.json');
  const track48 = load('tracking_48_wave_v_i5_12600k.json');
  const pi4 = load('pi4_wave_v_arm64.json');
  const pi4Data = pi4Series(pi4);
  assert.ok(pi4Data.genCps.pillow > 17.0 && pi4Data.ram1g.peak.pillow < 520 && pi4Data.ram512.peak.pillow < 560);

  assert.equal(cap40.builds.pillow, expectedPillow);
  assert.equal(cap32.builds.pillow, expectedPillow);
  assert.equal(cap40.trials.length, 3);
  assert.equal(cap32.trials.length, 3);
  assert.ok(cap40.trials.every(t => t.metrics.tps > 18.0));
  assert.ok(cap32.trials.filter(t => t.metrics.tps >= 19.99).length >= 2);

  for (const d of [wires, events, mobs, track48]) {
    assert.equal(d.builds.pillow, expectedPillow);
    assert.equal(d.builds.stock, expectedStock);
  }
  assert.equal(events.checksum, 'c97dee11');
  assert.equal(events.samples.length, 8);
  assert.equal(wires.samples.length, 16);
  assert.equal(mobs.samples.length, 8);
  assert.equal(track48.samples.length, 8);
  assert.equal(pi4.builds.pillow_sha256, expectedPillow);
  assert.equal(pi4.builds.stock_sha256, expectedStock);
  assert.ok(pi4.generation_625_chunks.pillow_wave_v_vector.cps > 17.0);
  assert.ok(pi4.memory_1024_chunks_1g_g1gc.pillow_wave_v.peak_rss_mb < 520);
  assert.ok(pi4.memory_1024_chunks_512m_serialgc.pillow_wave_v.peak_rss_mb < 560);

  const html = readFileSync('site/index.html', 'utf8');
  const visibleHtml = html.replace(/<svg[\s\S]*?<\/svg>/g, '');
  assert.ok(html.includes('id="benchmarks"'));
  assert.ok(html.includes('Up to 48× faster'));
  assert.ok(html.includes('Up to 10× faster'));
  assert.ok(html.includes('Up to 16× faster</b><span>World generation'));
  assert.ok(html.includes('Up to 78% less RAM'));
  assert.ok(html.includes('value="pi4"'));
  const css = readFileSync('site/style.css', 'utf8');
  assert.ok(css.includes('appearance: none') && css.includes('appearance: base-select'), 'Custom select dropdown styles missing');
  assert.doesNotMatch(visibleHtml, /\b(Wave V|M21|Scalar|PSS|G1GC|SerialGC)\b/i);
  const siteJs = readFileSync('site/site.js', 'utf8');
  assert.doesNotMatch(siteJs, /\b(Peak RSS|NI=0|old collections|sync-chunk-writes|Cold JVM|6,291,456)\b/i, 'Homepage JS should stay player-friendly and jargon-free');
});

test('Built website, posters, wiki and README exclude Calcite and render cleanly', () => {
  execFileSync(process.execPath, ['scripts/build-pages.mjs'], { stdio: 'pipe' });
  const checkClean = path => {
    const text = readFileSync(path, 'utf8');
    assert.doesNotMatch(text, /calcite/i, path + ' must not mention Calcite');
  };
  checkClean('README.md');
  checkClean('_site/index.html');
  checkClean('_site/site.js');
  for (const file of readdirSync('_site')) {
    if (file.endsWith('.svg')) checkClean('_site/' + file);
  }
  assert.ok(existsSync('_site/pillowmc-pi4.svg'));
  assert.ok(existsSync('_site/pillowmc-pi4-memory.svg'));
  assert.ok(existsSync('_site/pillowmc-world-generation.svg'));
  assert.ok(existsSync('_site/pillowmc-hoppers.svg'));
  assert.ok(!existsSync('_site/pillowmc-world-generation.png'));
  assert.ok(!existsSync('_site/pillowmc-hoppers.png'));
  for (const file of readdirSync('_site/wiki')) {
    if (file.endsWith('.html')) {
      checkClean('_site/wiki/' + file);
      const html = readFileSync('_site/wiki/' + file, 'utf8');
      assert.match(html, /\.\.\/style\.css\?v=[0-9a-f]{12}/, file + ' cache-busted style.css');
      assert.match(html, /wiki\.css\?v=[0-9a-f]{12}/, file + ' cache-busted wiki.css');
      assert.ok(!html.includes('COMPILER_TABLES') && !html.includes('CONNECTED_MEASUREMENTS'), file + ' placeholders replaced');
    }
  }
});
