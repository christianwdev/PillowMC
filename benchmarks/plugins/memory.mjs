import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { bin } from '../../scripts/tests/harness.mjs';

export function readRollup(text) {
  const rows = [...text.matchAll(/^(Rss|Pss):\s+(\d+) kB$/gm)];
  assert.equal(rows.length, 2);
  const {Rss:rss, Pss:pss} = Object.fromEntries(rows.map(([,label,n]) => [label, Number(n)]));
  assert.ok(rss >= pss && pss > 0);
  return {rss, pss};
}

export function heapBytes(text) {
  let count = 0, bytes = 0;
  for (const [,n,b] of text.matchAll(/^ *\d+:\s+(\d+)\s+(\d+)\s+\S+/gm)) {
    count += Number(n);
    bytes += Number(b);
  }
  const total = [...text.matchAll(/^Total\s+(\d+)\s+(\d+) *$/gm)];
  assert.equal(total.length, 1);
  assert.equal(count, Number(total[0][1]));
  assert.equal(bytes, Number(total[0][2]));
  assert.ok(bytes > 0);
  return bytes;
}

// The histogram forces collection. Only attach after the last process reading
// and the final player, plugin, visibility and query assertions have succeeded.
export function memoryProbe(cwd) {
  const samples_kib = [];
  let live_bytes;
  return {
    sample(pid, tick) {
      assert.equal(tick, 210 + 5 * samples_kib.length);
      samples_kib.push(readRollup(readFileSync('/proc/' + pid + '/smaps_rollup', 'utf8')));
    },
    finish(pid) {
      assert.equal(samples_kib.length, 9);
      assert.equal(live_bytes, undefined);
      const text = execFileSync(bin('jcmd'), [String(pid), 'GC.class_histogram'],
        {encoding:'utf8', timeout:30000, maxBuffer:64 * 1024 * 1024});
      writeFileSync(join(cwd, 'connected-histo'), text);
      live_bytes = heapBytes(text);
    },
    result() {
      assert.ok(live_bytes > 0);
      return {samples_kib, live_bytes};
    }
  };
}
