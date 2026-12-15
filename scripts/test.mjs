import assert from 'node:assert/strict';
import { writeFileSync } from 'node:fs';
import { basename, join } from 'node:path';
import { at, candidate, compile, dir, files, hash, native, nativeArgs, parity, prune, scratch, serverProfile, setup, stock } from './tests/harness.mjs';
import { audit } from './tests/coverage.mjs';
import { getVersionConfig } from './versions.mjs';
import { units } from './tests/unit.mjs';
import { integration } from './tests/integration.mjs';
import { flight } from './tests/flight.mjs';
import { tracking } from './tests/tracking.mjs';

const cases = new Map();
function add(group, name, action) {
  assert.ok(!cases.has(name), 'Duplicate test ' + name);
  cases.set(name, {group, action});
}
units(add);
integration(add);
add('flight', 'Tracking', cwd => tracking(cwd, candidate));
add('parity', 'StockTracking', cwd => tracking(cwd, stock));
add('flight', 'NormalFlight', cwd => flight(cwd, 10, 0.75, 8, 1));
add('flight', 'SlowClient', cwd => flight(cwd, 8, 4, 2));
add('flight', 'FastFlight', cwd => flight(cwd, 32, 14, 24));
add('flight', 'CompressedFlight', cwd => flight(cwd, 10, 14, 12, 20, 256));
add('native', 'NativeFlight', cwd => flight(cwd, 10, 14, 12, 20, 256, [...nativeArgs, '-Dpillowmc.nativePackets=true']));
for (const suite of ['terrain','lighting','plugins']) add('parity', suite, cwd => parity(cwd, suite));

const rawArgs = process.argv.slice(2);
let jobs = Number(process.env.PILLOW_TEST_JOBS || 1);
let targetVersion = process.env.PILLOW_MC_VERSION || null;
let skipAudit = false;
const selected = [];
for (const arg of rawArgs) {
  if (arg.startsWith('--jobs=')) {
    jobs = Number(arg.slice('--jobs='.length));
  } else if (arg.startsWith('--version=')) {
    targetVersion = arg.slice('--version='.length);
  } else if (arg === '--skip-audit') {
    skipAudit = true;
  } else {
    selected.push(arg);
  }
}
assert.ok(Number.isInteger(jobs) && jobs >= 1, 'Invalid --jobs value: ' + jobs);
const sources = skipAudit
  ? files(at('scripts/tools')).filter(f => /^Verify.+\.java$/.test(basename(f)))
  : audit(cases, targetVersion);
if (selected.length === 1 && selected[0] === '--audit') process.exit(0);
const versionCfg = getVersionConfig(targetVersion);
const skippedVerifiers = new Set(versionCfg.skipVerifiers);
const compileSources = sources.filter(f => !skippedVerifiers.has(basename(f, '.java').slice(6)));
const names = [...cases.keys()];
const groups = [...new Set([...cases.values()].map(item => item.group))];
const include = group => !selected.length || selected.includes(group);
if (selected.includes('--list')) {
  for (const [name, {group}] of cases) console.log(group, name);
  process.exit(0);
}
for (const key of selected) assert.ok(groups.includes(key) || cases.has(key), 'Unknown test group or case ' + key);
const plan = names.filter(name => include(cases.get(name).group) || selected.includes(name));
const results = [];
setup();
console.log('Test directory', scratch);
const report = {candidate, plan, results};
if (serverProfile) report.serverProfile = {name:process.env.PILLOW_TEST_PROFILE, sha256:hash(serverProfile)};
async function check(name, action) {
  const start = Date.now();
  const result = {name, status:'passed'};
  console.log('\nRUN ' + name);
  try {
    await action(dir(join(scratch, name)));
  } catch (error) {
    result.status = 'failed';
    result.error = error.stack;
    process.exitCode = 1;
    console.error(error.stack);
  }
  result.ms = Date.now() - start;
  results.push(result);
  console.log(result.status.toUpperCase(), name, result.ms + 'ms');
  writeFileSync(join(scratch, 'report.json'), JSON.stringify(report, null, 2));
  return result.status === 'passed';
}

async function runPool(items, concurrency, fn) {
  if (concurrency <= 1 || items.length <= 1) {
    for (const item of items) await fn(item);
    return;
  }
  let next = 0;
  const workers = Array.from({length: Math.min(concurrency, items.length)}, async () => {
    while (next < items.length) {
      const idx = next++;
      await fn(items[idx]);
    }
  });
  await Promise.all(workers);
}

const withStock = plan.some(name => cases.get(name).group === 'parity' && !skippedVerifiers.has(name));
if (await check('Compile', () => {
  report.sha256 = hash(candidate);
  if (withStock) report.stock = {path:stock, sha256:hash(stock)};
  return compile(withStock, compileSources);
})) {
  const runCase = async name => {
    const { group, action } = cases.get(name);
    if (skippedVerifiers.has(name)) {
      console.log('SKIPPED', name, `(not applicable on ${versionCfg.id})`);
      results.push({name, status:'skipped'});
      return;
    }
    if (group === 'native' && !native && !selected.length) {
      console.log('SKIPPED', name, '(set PILLOW_LIBDEFLATE)');
      results.push({name, status:'skipped'});
      return;
    }
    await check(name, async cwd => {
      if (group === 'native') assert.ok(native, 'Set PILLOW_LIBDEFLATE to a libdeflate library');
      await action(cwd);
      prune(cwd);
    });
  };
  if (jobs > 1) {
    // Run pure unit tests at full concurrency, server/parity tests at <=2, and keep timing-sensitive flight/tracking sequential.
    const fast = [];
    const medium = [];
    const serial = [];
    for (const name of plan) {
      const { group } = cases.get(name);
      if (group === 'unit' || (group === 'native' && name !== 'NativeFlight')) fast.push(name);
      else if (group === 'flight' || name === 'NativeFlight' || name === 'StockTracking') serial.push(name);
      else medium.push(name);
    }
    await runPool(fast, jobs, runCase);
    await runPool(medium, Math.min(jobs, 2), runCase);
    for (const name of serial) await runCase(name);
  } else {
    for (const name of plan) await runCase(name);
  }
  prune(join(scratch, 'pillow'));
  prune(join(scratch, 'stock'));
}
writeFileSync(join(scratch, 'report.json'), JSON.stringify(report, null, 2));
for (const status of ['passed','failed','skipped']) {
  const matches = results.filter(r => r.status === status);
  console.log(status, matches.length, matches.map(r => r.name).join(' '));
}
console.log('Report', join(scratch, 'report.json'));
