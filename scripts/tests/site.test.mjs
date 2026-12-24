import { test } from 'node:test';
import { execFileSync } from 'node:child_process';
import assert from 'node:assert/strict';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import * as downloads from '../../site/src/releases.mjs';
import {launchCommand, estimate} from '../../site/src/tools.mjs';
import {versionRates} from '../site-results.mjs';
import { aotSeries, budgetSeries, compilerSeries, compressionSeries, connectedMemory, eventSeries, generationPair, memorySeries, mobSeries, packetSeries, pi4Series, trackingSeries, wireSeries } from '../site-results.mjs';

const catalog = JSON.parse(readFileSync('site/downloads.json', 'utf8'));

test('Download catalog identifies a verified source fallback, workflow and both helpers', () => {
  assert.equal(catalog.repo, 'christianwdev/PillowMC');
  const base = 'https://github.com/' + catalog.repo;
  assert.equal(catalog.releases, base + '/releases');
  assert.equal(catalog.workflow, base + '/blob/main/.github/workflows/release.yml');
  assert.deepEqual(catalog.helpers, {unix:base + '/blob/main/scripts/pillow-aot.sh',
    windows:base + '/blob/main/scripts/pillow-aot.ps1'});
  assert.deepEqual(catalog.versions.map(v => v.minecraft), ['26.4.1', '26.4', '26.3', '26.2', '26.1.2', '1.21.11']);
  assert.equal(catalog.versions[0].latest.commit, 'd76e1ed');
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
    const {buildToolsRev} = JSON.parse(loadText('versions/' + minecraft + '/version.json'));
    assert.ok(latest.instructions.includes('--rev ' + buildToolsRev + ','));
  }
});

test('Release list accepts matching server assets only and preserves published checksums', () => {
  const version = catalog.versions.find(v => v.minecraft === '26.3'), tag = 'v26.3-b1', sha = 'f'.repeat(64);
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

test('Baked-in published snapshot resolves latest tags and verified JAR downloads for all 6 versions', () => {
  assert.ok(Array.isArray(catalog.published) && catalog.published.length >= 6);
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
  const v263 = downloads.publishedBuilds(catalog.published, catalog.repo, catalog.versions.find(v => v.minecraft === '26.3'));
  assert.ok(v263.length >= 6, 'Expected full 26.3 release history');
  assert.equal(v263[0].tag, 'v26.3.2');
  assert.equal(v263[1].tag, 'v26.3-rc3');
  assert.equal(v263[2].tag, 'v26.3-rc2');
  assert.equal(v263[3].tag, 'v26.3.1');
  assert.equal(v263[4].tag, 'v26.3.0');
  assert.equal(v263[5].tag, 'v26.3-rc1');
  assert.equal(v263[6].tag, 'v26.3-b5');
  assert.equal(v263[7].tag, 'v26.3-b4');
  assert.equal(v263[8].tag, 'v26.3-b2');
  assert.equal(downloads.releaseChannel(v263[0]), 'Stable');
  assert.equal(downloads.releaseChannel(v263[1]), 'RC');
  assert.equal(downloads.releaseChannel(v263[6]), 'Beta');
});

test('Launch builder matches all 100 combinations and uses the downloaded filename', () => {
  for (const version of catalog.versions) {
    const [build] = downloads.publishedBuilds(catalog.published, catalog.repo, version);
    for (const platform of ['unix','windows']) for (const heap of ['512M','1G','2G','4G','8G'])
      for (const profile of ['auto','standard']) {
        const cmd = launchCommand({platform,heap,profile,jar:build.jar});
        const flag = profile === 'auto' ? '' : ' -Dpillowmc.autoAot=false';
        const path = (platform === 'windows' ? '.\\' : '') + build.download.split('/').at(-1);
        assert.equal(cmd, 'java -Xmx' + heap + flag + ' -jar ' + path + ' --nogui');
        assert.doesNotMatch(cmd, /-Xms|-XX:|--accept-eula/);
      }
  }
});

test('Release snapshots merge by tag, preserving other versions, ignoring untrusted assets and notes', () => {
  const {releaseCatalog} = downloads;
  const local = releaseCatalog(catalog);
  const release = structuredClone(catalog.published[0]);
  const original = release.tag_name;
  const next = original + '-rc2';
  release.tag_name = next;
  release.assets = release.assets.map(a => ({...a, name:a.name.replaceAll(original,next),
    browser_download_url:a.browser_download_url.replaceAll(original,next)}));
  release.published_at = '2030-01-01T00:00:00Z';
  release.prerelease = true;
  release.body = '<script>untrusted()</script>';
  const fresh = releaseCatalog(catalog,[release,release,null,...catalog.published]);
  assert.equal(fresh.versions[0].builds[0].tag,next);
  assert.equal(downloads.recommendedBuild(fresh.versions[0].builds).tag,original);
  assert.equal(downloads.recommendedBuild([fresh.versions[0].builds[0]]).tag,next);
  assert.equal(downloads.recommendedBuild([]),undefined);
  assert.equal(fresh.versions[0].builds.length,local.versions[0].builds.length+1);
  assert.deepEqual(fresh.versions.slice(1),local.versions.slice(1));
  assert.doesNotMatch(JSON.stringify(fresh),/untrusted/);
  assert.deepEqual(releaseCatalog(catalog,{}),local);
  assert.deepEqual(releaseCatalog(catalog,[{...release,draft:true}]),local);
});

test('Estimator counts inclusive edges, rejects invalid radii and uses measured rates', () => {
  for (const [radius,chunks] of [[0,1],[1,4],[15,4],[16,9],[5000,391876],[100000,156275001]]) {
    const result = estimate(radius,100);
    assert.equal(result.chunks,chunks);
    assert.equal(result.command,'/pillow pregen 0 0 ' + radius + ' world');
  }
  for (const radius of [-1,0.1,NaN,100001]) assert.equal(estimate(radius,100),null);
  assert.equal(estimate(5000,2597.18).time,'2m 31s');
});

test('Five-version adapter orders measurements, strips unrelated fields and leaves gaps explicit', () => {
  const versions = catalog.versions.map(v=>v.minecraft);
  const rows = versions.map((version,i) => ({version,pregen:{cps:i+1},notes:'omit'}));
  assert.deepEqual(versionRates({versions:[...rows].reverse()},versions), versions.map((minecraft,i)=>({minecraft,cps:i+1})));
  assert.ok(versionRates(null,versions).every(row=>row.cps===null));
  assert.throws(()=>versionRates({versions:{'26.3':{cps:-1}}},versions));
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

});

const routes = ['/', '/wiki', ...['configuration','commands','tuning','storage','benchmarks','developers'].map(p => '/wiki/' + p)];
const targets = [['dist', '/'], ['_site', '/PillowMC/']];
const loadText = file => readFileSync(file, 'utf8');
const page = (dir, route = '/') => loadText(dir + (route === '/' ? '' : route) + '/index.html');

test('Both static targets build directly from the repository root', () => {
  for (const args of [['--target=cloudflare'], []]) {
    execFileSync(process.execPath, ['scripts/build-pages.mjs', ...args], {stdio:'pipe'});
  }
  for (const [dir,base] of targets) {
    for (const file of ['_headers','_redirects','robots.txt','sitemap.xml','pillow.svg','terrain.svg',
      'horizon.svg','starlight.svg'])
      assert.ok(existsSync(dir + '/' + file), file);
    assert.equal(readdirSync(dir + '/fonts').filter(f => f.endsWith('.woff2')).length, 5);
    assert.equal(readdirSync(dir + '/fonts').filter(f => f.endsWith('-LICENSE.txt')).length, 3);
    const css = readdirSync(dir+'/assets').find(name => name.endsWith('.css'));
    const styles = loadText(dir+'/assets/'+css);
    assert.doesNotMatch(styles, /font-display:\s*swap/);
    assert.match(styles, /font-synthesis:\s*none/);
    for (const font of ['outfit-400','outfit-600','fredoka-700','jetbrains-mono-600']) {
      const url = base + 'fonts/' + font + '.woff2';
      assert.ok(styles.includes(url), url);
      assert.ok(page(dir).includes(`rel="preload" href="${url}" as="font" type="font/woff2" crossorigin`), url);
    }
    const headers = loadText(dir+'/_headers');
    assert.match(headers,/connect-src 'self' https:\/\/api.github.com/);
    assert.match(headers,/\/assets\/\*[\s\S]*immutable/);
    const redirects = loadText(dir+'/_redirects');
    for (const route of routes.slice(1))
      assert.ok(redirects.includes((route === '/wiki' ? '/wiki/index' : route)+'.html '+route+' 301'));
    assert.doesNotMatch(redirects,/^\/\* /m);
  }
});

test('Each route has distinct prerendered content, production canonical, social metadata and valid local links', () => {
  for (const [dir,base] of targets) {
    const titles = new Set(), descriptions = new Set();
    const sitemap = loadText(dir + '/sitemap.xml');
    for (const route of routes) {
      const html = page(dir,route);
      const url = 'https://pillowmc.net'+route;
      assert.ok(sitemap.includes('<loc>'+url+'</loc>'));
      assert.match(html,/<h1>.+?<\/h1>/);
      assert.equal(html.match(/<title>/g)?.length,1);
      const title = html.match(/<title>(.+?)<\/title>/)[1];
      const description = html.match(/name="description" content="([^"]+)"/)[1];
      titles.add(title);
      descriptions.add(description);
      assert.ok(html.includes('rel="canonical" href="'+url+'"'));
      assert.ok(html.includes('property="og:url" content="'+url+'"'));
      for (const key of ['og','twitter']) {
        assert.ok(html.includes(key+':title" content="'+title+'"'));
        assert.ok(html.includes(key+':description" content="'+description+'"'));
      }
      assert.ok(html.includes('src="'+base+'assets/'));
      assert.doesNotMatch(html,/COMPILER_TABLES|CONNECTED_MEASUREMENTS|data-label="undefined"|<!--app-->/);
      for (const [,href] of html.matchAll(/(?:href|src)="(\/[^"]*|#[^"]*)"/g)) {
        const [path,id] = href.split('#');
        if (path) assert.ok(path.startsWith(base),href);
        const dest = path ? '/'+path.slice(base.length) : route;
        if (!routes.includes(dest)) assert.ok(existsSync(dir+dest),href);
        else if (id) assert.ok(page(dir,dest).includes('id="'+id+'"'),route+' → '+href);
      }
    }
    assert.equal(titles.size,8);
    assert.equal(descriptions.size,8);
  }
});

test('Homepage sections, release order, one benchmark explorer and default estimate stay player-friendly', () => {
  const data = JSON.parse(loadText('site/src/data/benchmarks.json'));
  assert.deepEqual(data.versions.map(v=>v.minecraft),catalog.versions.map(v=>v.minecraft));
  assert.equal(data.reference, '26.4.1');
  assert.equal(data.ryzen.generation.pillow, read('all5').versions['26.4.1'].cps);
  assert.equal(data.ryzen.generation.stock, read('showcase_2641').stock_generation.cps);
  assert.equal(data.pi4.generation.pillow,pi4Series(JSON.parse(loadText('benchmarks/results/pi4_wave_v_arm64.json'))).genCps.pillow);
  for (const [dir] of targets) {
    const html = page(dir);
    assert.deepEqual([...html.matchAll(/<section[^>]+id="([^"]+)"/g)].map(m=>m[1]),['why','downloads','benchmarks','estimate','wiki-hub']);
    assert.match(html,/Download 26\.4\.1/);
    assert.match(html,/pillowmc-26\.4\.1-v26\.4\.1\.1\.jar/);
    assert.equal(html.match(/role="tablist"/g)?.length,1);
    assert.equal(html.match(/role="tab"/g)?.length,5);
    assert.match(html,/\/pillow pregen 0 0 5000 world/);
    assert.match(html,/391,876/);
    const visible = html.replace(/<[^>]+>/g,'');
    assert.doesNotMatch(visible,/\b(Round M|Wave|scalar|vector|FFM|C2|tiered|deflate|libdeflate|PSS|RSS|G1GC|SerialGC|M21)\b/i);
    assert.ok(visible.includes('26.4.126.426.326.226.1.21.21.11'));
  }
});

test('Each supported version has the right Java requirement and setup commands copy individually', () => {
  for (const [dir] of targets) {
    const wiki = page(dir, '/wiki');
    const requirements = wiki.match(/<table class="requirements">([\s\S]*?)<\/table>/)[1];
    const pairs = [...requirements.matchAll(/<td data-label="Minecraft">([^<]+)<\/td><td data-label="Java">([^<]+)<\/td>/g)]
      .flatMap(([, versions, java]) => versions.split(', ').map(version => [version, java]));
    assert.deepEqual(pairs.sort(), catalog.versions.map(v => [v.minecraft, v.java]).sort());
    const commands = [...wiki.matchAll(/<pre><code>(java [^<]+)<\/code><\/pre>/g)].map(match => match[1]);
    assert.equal(commands.length, 3);
    for (const command of commands) assert.match(command, /^java [^\n]+ -jar [^ ]+\.jar --nogui$/);
    assert.match(page(dir), /id="wiki-hub"[^]*?type="search"/);
  }
});

test('Benchmark console uses the matching generation and startup run for each release', () => {
  const {versions} = JSON.parse(loadText('site/src/data/benchmarks.json'));
  const report = read('all5').versions;
  for (const {minecraft,cps,run} of versions) {
    const {r2048,boot_seconds} = report[minecraft];
    assert.equal(cps, r2048.cps);
    assert.deepEqual(run, {chunks:r2048.chunks, seconds:r2048.seconds, boot:boot_seconds});
  }
  for (const [dir] of targets) {
    const html = page(dir);
    assert.match(html, /java -Xmx4G -jar pillowmc-26\.4\.1\.jar --nogui/);
    assert.match(html, /aria-label="Benchmark console"/);
    assert.match(html, /Worldgen &amp; Boot.*Memory &amp; Startup.*Raspberry Pi 4/);
    const plot = html.match(/class="speed".*?<\/div>/)[0];
    assert.deepEqual([...plot.matchAll(/title="([\d,.]+) chunks per second".*?>([\d.]+)<\/button>/g)]
      .map(([,rate,version]) => [version,rate]), versions.map(({minecraft,cps}) =>
        [minecraft,cps.toLocaleString('en-US',{minimumFractionDigits:1})]));
    assert.match(html, /5,436\.1.*66,049 chunks.*12\.15.*0\.476/);
  }
});

test('Wiki retains all settings, commands, permissions, methodology, computed tables and updated build examples', () => {
  const config=page('dist','/wiki/configuration');
  assert.equal(config.match(/data-label="Key \(settings\.\*\)"/g)?.length,19);
  const commands=page('dist','/wiki/commands');
  for (const name of ['status','worlds','plugins','doctor','memory','config','dump','reload','aot','compact','pregen'])
    assert.ok(commands.includes('/pillow '+name),name);
  for (const name of ['admin','status','config','dump','reload','compact','pregen'])
    assert.ok(commands.includes('pillowmc.'+name),name);
  assert.ok(page('dist','/wiki/developers').includes('--rev 4680 --compile SPIGOT'));
  assert.ok(page('dist','/wiki/storage').includes('region-file-compression=lz4'));
  assert.ok(page('dist','/wiki/tuning').includes('24 logical CPUs'));
  assert.match(page('dist','/wiki/benchmarks'),/742\.13.*?MiB/);
  for (const route of routes.slice(1)) {
    const html=page('dist',route);
    assert.ok(html.includes('aria-current="page"'));
    assert.ok(html.includes('type="search"'));
    for (const dest of routes.slice(1)) assert.ok(html.includes('href="'+dest+'"'));
    assert.doesNotMatch(html,/<td>/);
  }
});

test('SVG posters are standalone, labeled and backed by benchmark data on both targets', () => {
  for (const [dir] of targets) {
    for (const id of ['world-generation','hoppers','pi4','pi4-memory','pi4-startup','storage','memory','aot','compression','tracking','small','events','live','elastic','packets','wires','mobs']) {
      const svg=loadText(dir+'/pillowmc-'+id+'.svg');
      assert.match(svg,/<title id="title">PillowMC/);
      assert.match(svg,/<desc id="desc">/);
      assert.doesNotMatch(svg,/NaN|undefined|<script|href=|<image/);
    }
    assert.match(loadText(dir+'/pillowmc-world-generation.svg'),/2,597\.18/);
  }
});

test('No prohibited name appears in source, normalized data, releases, bundles or posters', () => {
  function scan(path) {
    const entries = readdirSync(path,{withFileTypes:true});
    for (const entry of entries) {
      const file=path+'/'+entry.name;
      assert.doesNotMatch(file,/calcite/i);
      if (entry.isDirectory()) scan(file);
      else if (entry.isFile()) assert.ok(!/calcite/i.test(loadText(file)),file);
    }
  }
  for (const dir of ['site','dist','_site']) scan(dir);
});

