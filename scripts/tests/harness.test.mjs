import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { execFileSync } from 'node:child_process';
import { at, dir, files, requireLine, run } from './harness.mjs';
import { validate } from './coverage.mjs';
import { getVersionConfig, listVersions } from '../versions.mjs';
import { view, inView, flightClock } from './flight.mjs';
import { heapBytes, readRollup } from '../../benchmarks/plugins/memory.mjs';

const work = mkdtempSync(join(dir(at('.tools/tests')), 'runner-'));
const child = (source, options) => run(work, process.execPath, ['-e', source], options);

test('Spawn and route teleports need a full tick before acknowledgement and reject corrections', () => {
  const clock = flightClock();
  const pulse = Buffer.from([0x3f,0,0,0,7,0]);
  let acks = 0;
  for (const expected of [1, 2]) {
    clock.position(() => acks++);
    assert.equal(clock.pulse(Buffer.alloc(6)), false);
    assert.equal(clock.pulse(pulse), false);
    assert.equal(clock.pulse(Buffer.from([0x3f,0,0,0,0,0])), false);
    assert.equal(acks, expected - 1);
    assert.throws(() => clock.position(() => {}), /correction/);
    assert.equal(clock.pulse(pulse), false);
    assert.equal(acks, expected);
    assert.equal(clock.pulse(pulse), true);
    assert.equal(acks, expected);
  }
});

test('Line observers receive the PID of the actual child', async () => {
  let observed;
  await child('console.log(process.pid)', {line(text, send, fail, pid) {
    assert.equal(Number(text), pid);
    observed = pid;
  }});
  assert.ok(observed > 0);
});

test('Connected client memory rejects incomplete or inconsistent snapshots', () => {
  const rollup = 'Rss:   200 kB\nPss:   180 kB\nPss_Anon:    120 kB\n';
  assert.deepEqual(readRollup(rollup), {rss:200, pss:180});
  for (const bad of [rollup + rollup, rollup.slice(0,14), rollup.replace('180','250')]) {
    assert.throws(() => readRollup(bad));
  }
  const histo = '  1:  12  260  [B (java.base)\n  2:  30  200  Test\nTotal 42 460\n';
  assert.equal(heapBytes(histo), 460);
  for (const bad of [histo + histo, histo.split('Total')[0], histo.replace('260','250'), histo.replace('42','30')]) {
    assert.throws(() => heapBytes(bad));
  }
});

test('Git parses every checked-out patch including empty context lines', () => {
  for (const ver of listVersions(undefined, { activeOnly: true })) {
    const cfg = getVersionConfig(ver);
    for (const dir of [cfg.spigotPatchDir, cfg.vanillaPatchDir, cfg.apiPatchDir]) {
      const patches = files(dir).filter(f => f.endsWith('.patch'));
      assert.ok(patches.length > 0, `Expected patches in ${dir}`);
      const result = execFileSync('git', ['apply', '--numstat', '--', ...patches], {
        cwd: at(), encoding: 'utf8', windowsHide: true
      });
      assert.equal(result.trim().split(/\r?\n/).length, patches.length);
    }
  }
});

test('parity reports require unique chunk coordinates and complete hashes', async () => {
  const windows = process.platform === 'win32';
  const output = await run(work, windows ? 'powershell.exe' : 'pwsh', [
    '-NoProfile', ...(windows ? ['-ExecutionPolicy','Bypass'] : []),
    '-File', at('scripts/tests/check-reports.ps1'), '-Directory', work
  ]);
  requireLine(output, /Verified complete input and rejected six corrupt reports/);
});

test('missing or duplicate success markers fail even with exit code zero', () => {
  assert.throws(() => requireLine('Done',/^OK$/), /found 0/);
  assert.throws(() => requireLine('OK\nOK', /^OK$/), /found 2/);
});

test('a severe error on stderr after success invalidates the result and is kept in the log', async () => {
  await assert.rejects(child("console.log('OK');console.error('[Server thread/ERROR]: broken')"), /broken/);
  assert.match(readFileSync(join(work,'output.log'),'utf8'), /broken/);
});

test('only the sculk warning that stock also logs is accepted', async () => {
  const warning = '[Worker-Main-4/ERROR]: Detected unsafe terrain read during worldgen: reading from chunk [7, 15] while generating chunk [9, 16] (distance: 2, write radius: 1), step: minecraft:features, currently generating: ResourceKey[minecraft:worldgen/placed_feature / minecraft:sculk_patch_deep_dark]';
  await child('console.log(' + JSON.stringify(warning) + ')');
  await assert.rejects(child('console.log(' + JSON.stringify(warning.replace('sculk_patch_deep_dark', 'ore_coal')) + ')'), /ore_coal/);
});

test('a Bukkit task exception cannot disappear behind a normal shutdown', async () => {
  await assert.rejects(child("console.log('Task #43 generated an exception')"), /generated an exception/);
});

test('an exhausted heap during shutdown invalidates an otherwise successful flight', async () => {
  const message = 'Exception: java.lang.OutOfMemoryError thrown from the UncaughtExceptionHandler in thread "IO-Worker-6"';
  await assert.rejects(child(`console.log('Saving worlds');console.error(${JSON.stringify(message)})`), /OutOfMemoryError/);
  await assert.rejects(child("console.log('java.lang.OutOfMemoryError: Java heap space')"), /Java heap space/);
});

test('failed server cannot hang the runner by ignoring termination', {timeout:15000}, async () => {
  const source = "process.on('SIGTERM',()=>{});setTimeout(()=>process.exit(1),10000);console.log('AssertionError: stuck')";
  const started = Date.now();
  await assert.rejects(child(source), /AssertionError: stuck/);
  assert.ok(Date.now() - started < 9000);
});

test('a timeout and a nonzero process exit both fail', async () => {
  await assert.rejects(child('setInterval(() => {}, 500)', {seconds:0.25}), /Timed out/);
  await assert.rejects(child('process.exit(4)'), /Exit 4/);
});

test('audit rejects unmapped files, stale mappings, duplicate coverage and orphaned checks', () => {
  const map = {area:{checks:['Test'], sources:['A.java']}};
  const check = (sources, names=['Test'], tools=['Test']) => validate(map, sources, names, tools);
  check(['A.java']);
  assert.throws(() => check(['A.java', 'B.java']), /coverage.json/);
  assert.throws(() => check([]), /coverage.json/);
  assert.throws(() => check(['A.java','A.java']), /Duplicate/);
  assert.throws(() => check(['A.java'], ['Other']), /unknown test/);
  assert.throws(() => check(['A.java'], ['Test','Unmapped']), /No source area/);
  assert.throws(() => check(['A.java'], ['Test'], ['Lost']), /Unregistered/);
  assert.throws(() => validate({...map, second:map.area}, ['A.java'], ['Test'], []), /Duplicate/);
});

test('view oracle includes the neighbor ring and excludes the circular boundary', () => {
  assert.equal(view(-1,-1,32).size, 3725);
  assert.equal(view(0,0,8).size, 329);
  assert.equal(inView(-9,0,8), true);
  assert.equal(inView(-10,0,8), false);
  assert.equal(inView(5,6,5), false);
  const centered = view(-1, -1, 8);
  assert.ok(centered.has('-10,-1'));
  assert.ok(!centered.has('-11,-1'));
  assert.ok(!centered.has('8,8'));
});
