// Run with a cache populated by compare.py. No third-party binaries in the repository.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { copyFileSync, existsSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { at, candidate, compile, dir, hash, prune, scratch, setup, stock } from '../../scripts/tests/harness.mjs';
import { tracking } from '../../scripts/tests/tracking.mjs';
import { memoryProbe } from './memory.mjs';

const cache = process.argv[2];
const small = process.argv.includes('--small-linux');
const elastic = process.argv.includes('--elastic-linux');
const tiered = process.argv.includes('--tiered-pair');
const compilerPair = tiered || process.argv.includes('--c2-pair');
assert.ok(!tiered || (small && !process.argv.includes('--c2-pair')), 'Use --tiered-pair with --small-linux');
const variant = tiered ? 'tiered' : 'c2';
assert.ok(!(small && elastic), 'Choose one Linux profile');
assert.ok(!process.env.PILLOW_TEST_PROFILE, 'Use the tracking runner profile options');
const profileName = elastic ? 'elastic-linux' : 'small-linux';
const profile = at('benchmarks/memory/' + profileName + '.args');
if (elastic) {
  assert.equal(process.env.MALLOC_ARENA_MAX, '4', 'Set MALLOC_ARENA_MAX=4');
  assert.ok(!process.env.GLIBC_TUNABLES?.includes('glibc.malloc.arena_max='));
}
const clients = process.argv.includes('--48') ? 48 : 12;
const memory = process.argv.includes('--memory');
if (compilerPair) {
  assert.ok(process.platform === 'linux' && !elastic && !memory && clients === 48,
    'Use --c2-pair --48 on Linux, optionally with --small-linux');
  assert.equal(process.env.MALLOC_ARENA_MAX, undefined);
  assert.ok(!process.env.GLIBC_TUNABLES?.includes('glibc.malloc.arena_max='));
}
if (memory) assert.ok(process.platform === 'linux' && elastic && clients === 48,
  'Use --memory with --elastic-linux --48 on Linux');
assert.ok(cache, 'Supply the path to the verified plugin cache');
const lock = at('benchmarks/plugins/plugins.lock.json');
const pins = JSON.parse(readFileSync(lock, 'utf8'));
const plugins = ['WorldEdit','WorldGuard','LuckPerms','GriefPrevention','CoreProtect','PlaceholderAPI','Multiverse-Core'];
assert.notEqual(hash(stock), hash(candidate));
setup();
console.log('Output', scratch);
await compile(false, [at('scripts/tools/VerifyTracking.java')]);
// A simultaneous 48-client burst overflows WorldGuard's join queue on stock.
const joinIntervalMs = clients === 48 ? 200 : 0;
const preventCramming = clients === 48;
const report = {joinIntervalMs, preventCramming, plugins, lock:hash(lock), builds:{stock:hash(stock), pillow:hash(candidate)}, passed:[]};
if (small || elastic) report.profile = {name:profileName, sha256:hash(profile)};
if (elastic) report.environment = {MALLOC_ARENA_MAX:process.env.MALLOC_ARENA_MAX};
const compilerProfile = at('benchmarks/memory/' + (small ? 'small' : 'standard') + '-' + variant + '-linux.args');
if (compilerPair) {
  report[variant] = {sha256:hash(compilerProfile), arenas:small ? '2' : '4', mode:small ? 'small' : 'standard'};
  delete report.builds.stock;
}
const servers = compilerPair ? {control:candidate, [variant]:candidate} : {stock, pillow:candidate};
const pair = Object.keys(servers);
const order = compilerPair ? [...pair, ...pair.toReversed()] :
  memory ? [...pair, ...pair.toReversed(), ...pair.toReversed(), ...pair] : pair;
for (const [index, label] of order.entries()) {
  const jar = servers[label];
  const cwd = dir(join(scratch, (memory || compilerPair ? index + '-' : '') + label + '-plugins'));
  const target = dir(join(cwd, 'plugins'));
  // Pre-seed verified runtime dependencies from <cache>/deps if present (avoids CoreProtect duckdb_jdbc download stalls).
  const depsManifest = join(cache, 'deps', 'manifest.json');
  if (existsSync(depsManifest)) {
    const manifest = JSON.parse(readFileSync(depsManifest, 'utf8'));
    for (const [rel, expected] of Object.entries(manifest)) {
      const src = join(cache, 'deps', rel);
      if (existsSync(src) && hash(src) === expected) {
        dir(dirname(join(cwd, rel)));
        copyFileSync(src, join(cwd, rel));
      }
    }
  }
  for (const name of plugins) {
    const key = name.toLowerCase();
    const file = key + '.jar';
    const dest = join(target, file);
    copyFileSync(join(cache, file), dest);
    assert.equal(createHash('sha512').update(readFileSync(dest)).digest('hex'), pins[key].sha512, key);
  }
  // GriefPrevention chooses Creative claims for flat creative worlds and
  // cancels CUSTOM armor stand spawns on stock. All clients share loopback.
  writeFileSync(join(dir(join(target, 'GriefPreventionData')), 'config.yml'),
    'GriefPrevention:\n  MaxPlayersPerIpAddress: ' + clients + '\n  Claims:\n    Mode:\n      world: Survival\n');
  const flags = ['-Duser.home=' + cwd, '-Dprobe.preventCramming=' + preventCramming, '-Dprobe.plugins=' + plugins.join(',')];
  if (compilerPair) {
    flags.push('-Dprobe.launch=' + label, '-Dprobe.cpus=' + (small ? 2 : 24));
    if (!small) flags.push('-XX:-UseCompactObjectHeaders', '-Xms512M', '-Xmx4G');
    if (small) flags.push('-Dprobe.small=true');
    if (label === variant) {
      flags.push('@' + compilerProfile);
      process.env.MALLOC_ARENA_MAX = report[variant].arenas;
    } else if (small) flags.push('@' + profile);
  } else if (small || elastic) flags.push('@' + profile, small ? '-Dprobe.small=true' : '-Dprobe.elastic=true');
  const probe = memory || compilerPair ? memoryProbe(cwd) : undefined;
  if (probe) flags.push('-Dprobe.memory=true');
  let result;
  try {
    result = await tracking(cwd, jar, clients, 1024, flags, joinIntervalMs, probe);
  } finally {
    if (compilerPair) delete process.env.MALLOC_ARENA_MAX;
  }
  assert.equal(result.players, clients);
  assert.equal(result.stands, 1024);
  assert.equal(result.runs, 100);
  assert.equal(result.hits, clients * 512 * result.runs);
  const row = {server:label, clients:result.players, stands:result.stands, queryHits:result.hits};
  if (probe) row.memory = probe.result();
  if (compilerPair) row.tickNanos = {p50:result.tick50, p95:result.tick95};
  report.passed.push(row);
  prune(cwd);
}
writeFileSync(join(scratch, 'plugins.json'), JSON.stringify(report, null, 2) + '\n');
