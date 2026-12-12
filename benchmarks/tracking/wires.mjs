import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {at, candidate, compile, dir, hash, prune, requireLine, scratch, setup, server, stock} from '../../scripts/tests/harness.mjs';
import {installPlugin} from '../../scripts/tests/integration.mjs';

const profile = process.argv.includes('--profile');
const builds = {stock:hash(stock), pillow:hash(candidate)};
assert.notEqual(builds.stock, builds.pillow);
setup();
console.log('Output', scratch);
await compile(false, [at('scripts/tools/VerifyGameplay.java')]);
const samples = [];
for (let round = 1; round <= (profile ? 1 : 4); round++) {
  for (const listen of round % 2 ? [false,true] : [true,false]) {
    const traces = [];
    for (const label of round % 2 ? ['stock','pillow'] : ['pillow','stock']) {
      const cwd = dir(join(scratch, [label,listen,round].join('-')));
      await installPlugin(cwd, 'Gameplay');
      const flags = ['-Dprobe.pulses=2048','-Dprobe.listen=' + listen];
      if (profile) flags.push('-XX:StartFlightRecording=filename=wires.jfr,settings=profile,dumponexit=true');
      const output = await server(cwd, {jar:label === 'stock' ? stock : candidate, flags, flat:true, activeAnimals:true});
      const pattern = /PULSES listen=(true|false) count=2048 ns=(\d+) bytes=(\d+) physics=(\d+) redstone=(\d+)/;
      requireLine(output, pattern);
      const [,state,ns,bytes,physics,redstone] = output.match(pattern);
      assert.equal(state, String(listen));
      const trace = output.match(/GAMEPLAY_OK trace=([a-f0-9]+)/)[1];
      traces.push([trace, physics, redstone]);
      samples.push({round, server:label, listen, ns:+ns, bytes:+bytes, physics:+physics, redstone:+redstone, trace});
      prune(cwd);
    }
    assert.deepEqual(traces[0], traces[1]);
  }
}
if (!profile) writeFileSync(join(scratch, 'wires.json'), JSON.stringify({
  builds, warmup:512, pulses:2048, wires:12, samples
}, null, 2) + '\n');
