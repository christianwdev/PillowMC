import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { cpSync, existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { getVersionConfig, listVersions, loadRegistry } from '../versions.mjs';
import { scaffoldVersion } from '../scaffold-version.mjs';

test('versions.json registry and active version descriptors are valid and consistent', () => {
  const reg = loadRegistry();
  assert.equal(reg.schemaVersion, 1);
  assert.equal(reg.defaultVersion, '26.4.1');
  assert.deepEqual(listVersions(undefined, { activeOnly: true }), ['26.4.1', '26.4', '26.3', '26.2', '26.1.2', '1.21.11']);

  for (const ver of ['26.4.1', '26.4', '26.3', '26.2', '26.1.2', '1.21.11']) {
    const cfg = getVersionConfig(ver);
    assert.equal(cfg.descriptor.minecraft, ver);
    // A version name can move to a newer Minecraft release, as 26.4 did. A build number cannot.
    assert.match(cfg.descriptor.buildToolsRev, /^\d{4,}$/);
    assert.equal(cfg.descriptor.java, ver === '1.21.11' ? 21 : 25);
    assert.equal(cfg.descriptor.bootstrapJar, `spigot-${cfg.descriptor.spigotVersion}-bootstrap.jar`);
    assert.equal(cfg.descriptor.stockJar, `spigot-${ver}.jar`);
    assert.ok(existsSync(cfg.commonSrcDir));
    assert.ok(cfg.sharedSrcDirs.length >= 1 && cfg.sharedSrcDirs.every(s => existsSync(s.dir)));
    assert.ok(existsSync(cfg.versionSrcDir));
    assert.ok(existsSync(cfg.spigotPatchDir));
    assert.ok(existsSync(cfg.vanillaPatchDir));
    assert.ok(existsSync(cfg.apiPatchDir));
    assert.ok(existsSync(cfg.manifestPath));
    assert.ok(existsSync(cfg.coveragePath));
  }
  assert.throws(() => getVersionConfig('99.99'), /Unknown PillowMC version/);
});

test('common/src/main/java contains only version-independent classes with zero external NMS imports', () => {
  const cfg = getVersionConfig('26.4.1');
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
    assert.ok(!versionFiles.has(rel), `Unexpected duplicate between common/ and versions/26.4.1/src/: ${rel}`);
    const src = readFileSync(join(cfg.commonSrcDir, rel), 'utf8');
    for (const m of src.matchAll(/^import\s+(?:static\s+)?(net\.minecraft\.[A-Za-z0-9_.]+);/gm)) {
      assert.ok(commonFqcns.has(m[1]), `common/${rel} must not import version-coupled NMS class ${m[1]}`);
    }
  }

  assert.ok(cfg.sharedApiSrcDirs.length >= 1, 'Expected 26.4.1 to opt into sharedApiGroups');
  let apiFileCount = 0;
  for (const { dir } of cfg.sharedApiSrcDirs) {
    for (const rel of walk(dir)) {
      apiFileCount++;
      const src = readFileSync(join(dir, rel), 'utf8');
      const stripped = src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/[^\r\n]*/g, '');
      assert.ok(!/\b(net\.minecraft\.|org\.bukkit\.craftbukkit\.)/.test(stripped),
        `common-api/${rel} must not reference NMS or CraftBukkit classes`);
    }
  }
  assert.ok(apiFileCount >= 5, `Expected at least 5 shared API classes in common-api/, got ${apiFileCount}`);
});

test('scaffoldVersion creates isolated 26.5 and backport targets cleanly', () => {
  const tmp = mkdtempSync(join(tmpdir(), 'pillow-multi-ver-'));
  try {
    cpSync('versions.json', join(tmp, 'versions.json'));
    cpSync('versions/26.4.1/version.json', join(tmp, 'versions/26.4.1/version.json'));
    cpSync('versions/26.4.1/coverage.json', join(tmp, 'versions/26.4.1/coverage.json'));
    cpSync('versions/26.4.1/patches', join(tmp, 'versions/26.4.1/patches'), { recursive: true });
    cpSync('versions/26.4.1/src', join(tmp, 'versions/26.4.1/src'), { recursive: true });

    const forward = scaffoldVersion({ version: '26.5', from: '26.4.1', java: 25, protocolVersion: 780, root: tmp });
    assert.equal(forward.descriptor.minecraft, '26.5');
    assert.equal(forward.descriptor.status, 'wip');
    assert.equal(forward.descriptor.bootstrapJar, 'spigot-26.5-R0.1-SNAPSHOT-bootstrap.jar');
    assert.ok(existsSync(join(tmp, 'versions/26.5/patches/vanilla/manifest.txt')));
    assert.ok(existsSync(join(tmp, 'versions/26.5/src/main/java/net/minecraft/world/level/chunk/storage/FastChunkFormatBridge.java')));
    assert.deepEqual(forward.descriptor.sharedGroups, ['mojang']);

    const backport = scaffoldVersion({ version: '1.21.4', java: 21, protocolVersion: 769, root: tmp });
    assert.equal(backport.descriptor.java, 21);
    assert.equal(backport.descriptor.stockJar, 'spigot-1.21.4.jar');
    assert.equal(readFileSync(join(tmp, 'versions/1.21.4/patches/vanilla/manifest.txt'), 'utf8'), '');

    const updated = loadRegistry(tmp);
    assert.deepEqual(Object.keys(updated.versions).sort(), ['1.21.11', '1.21.4', '26.1.2', '26.2', '26.3', '26.4', '26.4.1', '26.5']);
    assert.deepEqual(listVersions(tmp, { activeOnly: true }), ['26.4.1', '26.4', '26.3', '26.2', '26.1.2', '1.21.11']);
    assert.throws(() => scaffoldVersion({ version: '26.5', root: tmp }), /already exists/);
    assert.throws(() => scaffoldVersion({ version: 'bad-ver', root: tmp }), /Invalid Minecraft version/);
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});

test('audit-report.mjs --all --check passes cleanly across all active versions', () => {
  const out = execFileSync(process.execPath, ['scripts/audit-report.mjs', '--all', '--check', '--json'], { encoding: 'utf8', maxBuffer: 16 * 1024 * 1024 });
  const parsed = JSON.parse(out);
  assert.deepEqual(parsed.versions.map(v => v.version), ['26.4.1', '26.4', '26.3', '26.2', '26.1.2', '1.21.11']);
  for (const v of parsed.versions) {
    assert.equal(v.summary.unmappedFiles, 0);
    if (v.version === '1.21.11') {
      assert.equal(v.summary.byKind.common, 5);
      assert.equal(v.summary.byKind.shared, 2);
      assert.equal(v.summary.byKind.version, 12);
      assert.ok(v.summary.byKind.commonApi >= 5);
    } else {
      assert.equal(v.summary.byKind.common, 10);
      assert.equal(v.summary.byKind.shared, 8);
      assert.ok(v.summary.byKind.version >= 1);
      assert.ok(v.summary.byKind.commonApi >= 5);
    }
    assert.equal(v.summary.errors.length, 0);
  }
});
