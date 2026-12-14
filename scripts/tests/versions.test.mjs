import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { cpSync, existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { getVersionConfig, listVersions, loadRegistry } from '../versions.mjs';
import { scaffoldVersion } from '../scaffold-version.mjs';

test('versions.json registry and 26.3 version descriptor are valid and consistent', () => {
  const reg = loadRegistry();
  assert.equal(reg.schemaVersion, 1);
  assert.equal(reg.defaultVersion, '26.3');
  assert.deepEqual(listVersions(undefined, { activeOnly: true }), ['26.3']);

  const cfg = getVersionConfig('26.3');
  assert.equal(cfg.descriptor.minecraft, '26.3');
  assert.equal(cfg.descriptor.buildToolsRev, '26.3');
  assert.equal(cfg.descriptor.java, 25);
  assert.equal(cfg.descriptor.bootstrapJar, 'spigot-26.3-R0.1-SNAPSHOT-bootstrap.jar');
  assert.equal(cfg.descriptor.stockJar, 'spigot-26.3.jar');
  assert.ok(existsSync(cfg.commonSrcDir));
  assert.ok(existsSync(cfg.versionSrcDir));
  assert.ok(existsSync(cfg.spigotPatchDir));
  assert.ok(existsSync(cfg.vanillaPatchDir));
  assert.ok(existsSync(cfg.apiPatchDir));
  assert.ok(existsSync(cfg.manifestPath));
  assert.ok(existsSync(cfg.coveragePath));
  assert.throws(() => getVersionConfig('99.99'), /Unknown PillowMC version/);
});

test('common/src/main/java contains only version-independent classes with zero external NMS imports', () => {
  const cfg = getVersionConfig('26.3');
  const walk = (dir, prefix = '') => {
    const out = [];
    for (const e of readdirSync(dir, { withFileTypes: true })) {
      const rel = prefix ? `${prefix}/${e.name}` : e.name;
      if (e.isDirectory()) out.push(...walk(join(dir, e.name), rel));
      else if (e.name.endsWith('.java')) out.push(rel);
    }
    return out;
  };
  const commonFiles = walk(cfg.commonSrcDir);
  const versionFiles = new Set(walk(cfg.versionSrcDir));
  assert.ok(commonFiles.length >= 8, 'Expected at least 8 shared classes in common/');
  const commonFqcns = new Set(commonFiles.map(rel => rel.replace(/\.java$/, '').replace(/\//g, '.')));

  for (const rel of commonFiles) {
    assert.ok(!versionFiles.has(rel), `Unexpected duplicate between common/ and versions/26.3/src/: ${rel}`);
    const src = readFileSync(join(cfg.commonSrcDir, rel), 'utf8');
    for (const m of src.matchAll(/^import\s+(?:static\s+)?(net\.minecraft\.[A-Za-z0-9_.]+);/gm)) {
      assert.ok(commonFqcns.has(m[1]), `common/${rel} must not import version-coupled NMS class ${m[1]}`);
    }
  }
});

test('scaffoldVersion creates isolated 26.4 and backport targets cleanly', () => {
  const tmp = mkdtempSync(join(tmpdir(), 'pillow-multi-ver-'));
  try {
    cpSync('versions.json', join(tmp, 'versions.json'));
    cpSync('versions/26.3/version.json', join(tmp, 'versions/26.3/version.json'));
    cpSync('versions/26.3/coverage.json', join(tmp, 'versions/26.3/coverage.json'));
    cpSync('versions/26.3/patches', join(tmp, 'versions/26.3/patches'), { recursive: true });
    cpSync('versions/26.3/src', join(tmp, 'versions/26.3/src'), { recursive: true });

    const forward = scaffoldVersion({ version: '26.4', from: '26.3', java: 25, protocolVersion: 778, root: tmp });
    assert.equal(forward.descriptor.minecraft, '26.4');
    assert.equal(forward.descriptor.status, 'wip');
    assert.equal(forward.descriptor.bootstrapJar, 'spigot-26.4-R0.1-SNAPSHOT-bootstrap.jar');
    assert.ok(existsSync(join(tmp, 'versions/26.4/patches/vanilla/manifest.txt')));
    assert.ok(existsSync(join(tmp, 'versions/26.4/src/main/java/org/spigotmc/PillowCommand.java')));

    const backport = scaffoldVersion({ version: '1.21.4', java: 21, protocolVersion: 769, root: tmp });
    assert.equal(backport.descriptor.java, 21);
    assert.equal(backport.descriptor.stockJar, 'spigot-1.21.4.jar');
    assert.equal(readFileSync(join(tmp, 'versions/1.21.4/patches/vanilla/manifest.txt'), 'utf8'), '');

    const updated = loadRegistry(tmp);
    assert.deepEqual(Object.keys(updated.versions).sort(), ['1.21.4', '26.3', '26.4']);
    assert.deepEqual(listVersions(tmp, { activeOnly: true }), ['26.3']);
    assert.throws(() => scaffoldVersion({ version: '26.4', root: tmp }), /already exists/);
    assert.throws(() => scaffoldVersion({ version: 'bad-ver', root: tmp }), /Invalid Minecraft version/);
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});

test('audit-report.mjs --all --check passes cleanly across all active versions', () => {
  const out = execFileSync(process.execPath, ['scripts/audit-report.mjs', '--all', '--check', '--json'], { encoding: 'utf8' });
  const parsed = JSON.parse(out);
  assert.equal(parsed.versions.length, 1);
  assert.equal(parsed.versions[0].version, '26.3');
  assert.equal(parsed.versions[0].summary.unmappedFiles, 0);
  assert.equal(parsed.versions[0].summary.byKind.common, 8);
  assert.equal(parsed.versions[0].summary.byKind.version, 6);
  assert.equal(parsed.versions[0].summary.errors.length, 0);
});
