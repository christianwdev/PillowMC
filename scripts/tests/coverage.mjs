import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import { basename, relative, sep } from 'node:path';
import { at, files, read } from './harness.mjs';
import { getVersionConfig } from '../versions.mjs';

function unique(values, label) {
  const seen = new Set();
  for (const value of values) {
    assert.ok(!seen.has(value), 'Duplicate ' + label + ' ' + value);
    seen.add(value);
  }
  return [...seen].sort();
}

export function validate(areas, sources, tests, tools, skipped = []) {
  const registered = new Set(tests);
  const skipSet = new Set(skipped);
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
  for (const name of registered) {
    if (!skipSet.has(name)) assert.ok(used.has(name), 'No source area assigned to test ' + name);
  }
  assert.deepEqual(unique(mapped, 'mapping'), unique(sources, 'source'),
    'Update versions/<ver>/coverage.json for added, removed or renamed sources');
}

export function audit(cases, versionId = null) {
  const cfg = getVersionConfig(versionId);
  const sources = [];
  const patchDirs = {
    vanilla: cfg.vanillaPatchDir,
    spigot: cfg.spigotPatchDir,
    api: cfg.apiPatchDir
  };
  for (const [kind, dir] of Object.entries(patchDirs)) {
    const patches = existsSync(dir) ? files(dir).filter(f => f.endsWith('.patch')) : [];
    const paths = patches.map(file => {
      const headers = [...read(file).matchAll(/^\+\+\+ b\/(?:src\/main\/java\/)?([^\r\n]+)$/gm)];
      assert.equal(headers.length, 1, 'Expected one destination in ' + file);
      return kind === 'api' ? 'api/' + headers[0][1] : headers[0][1];
    });
    if (kind === 'vanilla') {
      const manifest = existsSync(cfg.manifestPath)
        ? read(cfg.manifestPath).trim().split(/\r?\n/).filter(Boolean)
        : [];
      assert.deepEqual(unique(manifest, 'manifest entry'), paths.sort(), 'Vanilla manifest differs from patches');
    }
    sources.push(...paths);
  }

  // Merge common/ + sharedGroups + versions/<ver>/src/ (version-specific classes may override shared dirs if declared)
  const originals = new Set();
  for (const dir of [cfg.commonSrcDir, ...cfg.sharedSrcDirs.map(s => s.dir), cfg.versionSrcDir]) {
    if (!existsSync(dir)) continue;
    for (const f of files(dir).filter(x => x.endsWith('.java'))) {
      originals.add(relative(dir, f).split(sep).join('/'));
    }
  }
  sources.push(...originals);

  // Merge opt-in shared API sources (common-api/src/main/java -> api/<rel>)
  const apiOriginals = new Set();
  for (const { dir } of cfg.sharedApiSrcDirs) {
    if (!existsSync(dir)) continue;
    for (const f of files(dir).filter(x => x.endsWith('.java'))) {
      apiOriginals.add('api/' + relative(dir, f).split(sep).join('/'));
    }
  }
  sources.push(...apiOriginals);

  const tools = files(at('scripts/tools')).filter(f => /^Verify.+\.java$/.test(basename(f)));
  const areas = JSON.parse(read(cfg.coveragePath));
  validate(areas, sources, cases.keys(), tools.map(f => basename(f, '.java').slice(6)), cfg.skipVerifiers);
  for (const [area, { sources: areaSources, checks }] of Object.entries(areas)) {
    console.log('  ' + area + ' (' + areaSources.length + ') → ' + checks.join(', '));
  }
  console.log(`Audited [${cfg.id}]`, sources.length, 'server files,', tools.length, 'Java verifiers and', cases.size, 'test cases');
  return tools;
}
