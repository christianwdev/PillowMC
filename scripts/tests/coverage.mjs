import assert from 'node:assert/strict';
import { basename, relative, sep } from 'node:path';
import { at, files, read } from './harness.mjs';

function unique(values, label) {
  const seen = new Set();
  for (const value of values) {
    assert.ok(!seen.has(value), 'Duplicate ' + label + ' ' + value);
    seen.add(value);
  }
  return [...seen].sort();
}

export function validate(areas, sources, tests, tools) {
  const registered = new Set(tests);
  const used = new Set();
  const mapped = [];
  for (const [area, group] of Object.entries(areas)) {
    assert.ok(group.checks.length && group.sources.length, 'Empty test area ' + area);
    for (const name of group.checks) {
      assert.ok(registered.has(name), area + ' refers to unknown test ' + name);
      used.add(name);
    }
    mapped.push(...group.sources);
  }
  for (const name of tools) assert.ok(registered.has(name), 'Unregistered Java verifier ' + name);
  for (const name of registered) assert.ok(used.has(name), 'No source area assigned to test ' + name);
  assert.deepEqual(unique(mapped, 'mapping'), unique(sources, 'source'),
    'Update scripts/tests/coverage.json for added, removed or renamed sources');
}

export function audit(cases) {
  const sources = [];
  for (const kind of ['vanilla','spigot','api']) {
    const patches = files(at('patches', kind)).filter(f => f.endsWith('.patch'));
    const paths = patches.map(file => {
      const headers = [...read(file).matchAll(/^\+\+\+ b\/(?:src\/main\/java\/)?([^\r\n]+)$/gm)];
      assert.equal(headers.length, 1, 'Expected one destination in ' + file);
      return kind === 'api' ? 'api/' + headers[0][1] : headers[0][1];
    });
    if (kind === 'vanilla') {
      const manifest = read(at('patches/vanilla/manifest.txt')).trim().split(/\r?\n/);
      assert.deepEqual(unique(manifest, 'manifest entry'), paths.sort(), 'Vanilla manifest differs from patches');
    }
    sources.push(...paths);
  }
  const root = at('src/main/java');
  sources.push(...files(root).filter(f => f.endsWith('.java')).map(f => relative(root,f).split(sep).join('/')));
  const tools = files(at('scripts/tools')).filter(f => /^Verify.+\.java$/.test(basename(f)));
  const areas = JSON.parse(read(at('scripts/tests/coverage.json')));
  validate(areas, sources, cases.keys(), tools.map(f => basename(f,'.java').slice(6)));
  for (const [area,{sources,checks}] of Object.entries(areas)) {
    console.log('  ' + area + ' (' + sources.length + ') → ' + checks.join(', '));
  }
  console.log('Audited', sources.length, 'server files,', tools.length, 'Java verifiers and', cases.size, 'test cases');
  return tools;
}
