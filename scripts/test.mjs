import assert from 'node:assert/strict';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { candidate, compile, dir, hash, native, nativeArgs, parity, prune, scratch, serverProfile, setup, stock } from './tests/harness.mjs';
import { audit } from './tests/coverage.mjs';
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

const selected = process.argv.slice(2);
const sources = audit(cases);
if (selected.length === 1 && selected[0] === '--audit') process.exit(0);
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

const withStock = plan.some(name => cases.get(name).group === 'parity');
if (await check('Compile', () => {
  report.sha256 = hash(candidate);
  if (withStock) report.stock = {path:stock, sha256:hash(stock)};
  return compile(withStock, sources);
})) {
  for (const name of plan) {
    const { group, action } = cases.get(name);
    if (group === 'native' && !native && !selected.length) {
      console.log('SKIPPED', name, '(set PILLOW_LIBDEFLATE)');
      results.push({name, status:'skipped'});
      continue;
    }
    await check(name, async cwd => {
      if (group === 'native') assert.ok(native, 'Set PILLOW_LIBDEFLATE to a libdeflate library');
      await action(cwd);
      prune(cwd);
    });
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
