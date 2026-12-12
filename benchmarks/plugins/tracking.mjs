// Run with a cache populated by compare.py. No third-party binaries in the repository.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { copyFileSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { at, candidate, compile, dir, hash, prune, scratch, setup, stock } from '../../scripts/tests/harness.mjs';
import { tracking } from '../../scripts/tests/tracking.mjs';

const cache = process.argv[2];
const small = process.argv.includes('--small-linux');
const profile = at('benchmarks/memory/small-linux.args');
const clients = process.argv.includes('--48') ? 48 : 12;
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
if (small) report.profile = {name:'small-linux', sha256:hash(profile)};
for (const [label, jar] of Object.entries({stock, pillow:candidate})) {
  const cwd = dir(join(scratch, label + '-plugins'));
  const target = dir(join(cwd, 'plugins'));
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
  if (small) flags.push('@' + profile, '-Dprobe.small=true');
  const result = await tracking(cwd, jar, clients, 1024, flags, joinIntervalMs);
  assert.equal(result.players, clients);
  assert.equal(result.stands, 1024);
  assert.equal(result.runs, 100);
  assert.equal(result.hits, clients * 512 * result.runs);
  report.passed.push({server:label, clients:result.players, stands:result.stands, queryHits:result.hits});
  prune(cwd);
}
writeFileSync(join(scratch, 'plugins.json'), JSON.stringify(report, null, 2) + '\n');
