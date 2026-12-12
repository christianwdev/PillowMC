import assert from 'node:assert/strict';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { at, candidate, compile, dir, hash, prune, requireLine, scratch, setup, server, stock } from '../../scripts/tests/harness.mjs';
import { installPlugin } from '../../scripts/tests/integration.mjs';

const profile = process.argv.includes('--profile');
const builds = {stock:hash(stock), pillow:hash(candidate)};
assert.notEqual(builds.stock, builds.pillow);
setup();
console.log('Output', scratch);
await compile(false, [at('scripts/tools/VerifyActiveMobs.java')]);
const samples = [];
for (let round = 1; round <= (profile ? 1 : 4); round++) {
  for (const label of round % 2 ? ['stock','pillow'] : ['pillow','stock']) {
    const cwd = dir(join(scratch, label + '-' + round));
    await installPlugin(cwd, 'ActiveMobs');
    const flags = ['-Dprobe.mobs=640'];
    if (profile) flags.push('-XX:StartFlightRecording=filename=mobs.jfr,settings=profile,dumponexit=true');
    const output = await server(cwd, {jar:label === 'stock' ? stock : candidate, flags, flat:true, activeAnimals:true});
    const pattern = /MOBS_OK count=640 ticks=100 events=64000 bytes=(\d+) tick50=(\d+) tick95=(\d+)/;
    requireLine(output, pattern);
    const [,bytes,tick50,tick95] = output.match(pattern).map(Number);
    assert.ok(bytes > 0 && tick95 >= tick50 && tick50 > 0);
    samples.push({server:label, round, bytes, tick50, tick95});
    prune(cwd);
  }
}
if (!profile) writeFileSync(join(scratch, 'mobs.json'), JSON.stringify({
  builds, mobs:640, warmup:120, ticks:100, events:64000, samples
}, null, 2) + '\n');
