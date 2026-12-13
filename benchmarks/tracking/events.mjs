import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {at, candidate, compile, dir, hash, prune, requireLine, scratch, setup, server, stock} from '../../scripts/tests/harness.mjs';
import {installPlugin} from '../../scripts/tests/integration.mjs';

const profile = process.argv.includes('--profile');
const builds = {stock: hash(stock), pillow: hash(candidate)};
assert.notEqual(builds.stock, builds.pillow);
setup();
console.log('Output', scratch);
await compile(false, [at('scripts/tools/VerifyEventDispatch.java')]);

const singleCalls = 2_000_000;
const multiCalls = 500_000;
const samples = [];
let expectedChecksum = null;

for (let round = 1; round <= (profile ? 1 : 4); round++) {
  for (const label of round % 2 ? ['stock', 'pillow'] : ['pillow', 'stock']) {
    const cwd = dir(join(scratch, label + '-' + round));
    await installPlugin(cwd, 'EventDispatch');
    const flags = ['-Dprobe.singleCalls=' + singleCalls, '-Dprobe.multiCalls=' + multiCalls];
    if (profile) flags.push('-XX:StartFlightRecording=filename=events.jfr,settings=profile,dumponexit=true');
    const output = await server(cwd, {jar: label === 'stock' ? stock : candidate, flags, flat: true});
    const pattern = /EVENTS_OK singleCalls=(\d+) singleNs=(\d+) singleBytes=(\d+) multiCalls=(\d+) multiNs=(\d+) multiBytes=(\d+) checksum=([0-9a-f]+)/;
    requireLine(output, pattern);
    const [, sc, singleNs, singleBytes, mc, multiNs, multiBytes, checksum] = output.match(pattern);
    assert.equal(+sc, singleCalls);
    assert.equal(+mc, multiCalls);
    if (expectedChecksum === null) expectedChecksum = checksum;
    else assert.equal(checksum, expectedChecksum, 'Event dispatch checksum diverged between builds');
    samples.push({
      round,
      server: label,
      singleNs: +singleNs,
      singleBytes: +singleBytes,
      multiNs: +multiNs,
      multiBytes: +multiBytes,
      checksum
    });
    prune(cwd);
  }
}

if (!profile) {
  writeFileSync(join(scratch, 'events.json'), JSON.stringify({
    builds,
    singleCalls,
    multiCalls,
    checksum: expectedChecksum,
    samples
  }, null, 2) + '\n');
}
