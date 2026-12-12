import assert from 'node:assert/strict';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { at, candidate, compile, dir, hash, prune, scratch, setup, stock } from '../../scripts/tests/harness.mjs';
import { tracking } from '../../scripts/tests/tracking.mjs';

const profile = process.argv.includes('--profile');
const players = process.argv.includes('--48') ? 48 : 12;
setup();
console.log('Output', scratch);
await compile(false, [at('scripts/tools/VerifyTracking.java')]);
const jars = {stock, pillow:candidate};
const builds = {stock:hash(stock), pillow:hash(candidate)};
assert.notEqual(builds.stock, builds.pillow);
const samples = [];
const flags = profile ? ['-XX:StartFlightRecording=filename=tracking.jfr,settings=profile,dumponexit=true'] : [];
for (let i = 0; i < (profile ? 1 : 4); i++) {
  const order = i % 2 ? ['pillow','stock'] : ['stock','pillow'];
  for (const server of order) {
    const cwd = dir(join(scratch, server + '-' + i));
    console.log('Starting', server, i);
    const result = await tracking(cwd, jars[server], players, 1024, flags);
    assert.equal(result.players, players);
    assert.equal(result.hits, 100 * players * 512);
    assert.equal(result.runs, 100);
    for (const value of Object.values(result)) assert.ok(Number.isSafeInteger(value) && value >= 0);
    samples.push({server, round:i + 1, ...result});
    prune(cwd);
  }
}
if (!profile) writeFileSync(join(scratch, 'tracking.json'), JSON.stringify({builds, samples}, null, 2) + '\n');
