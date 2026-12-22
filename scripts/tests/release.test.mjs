import assert from 'node:assert/strict';
import { existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { deflateSync } from 'node:zlib';
import {
  analyzeMemoryTrend,
  evaluatePiReadiness,
  evaluatePromotionEligibility,
  jdkBin,
  resolveJdk,
  runProcess,
  sha256File,
  snapshotJar,
  validateReleaseChannelAndTag,
  verifyReleaseReport
} from '../release/common.mjs';
import { assertEngineIdentity, compileRegionScanner } from '../release/gates.mjs';

function buildMinimalTerrainNbt({ xPos = 0, zPos = 0, status = 'minecraft:full', emptySections = false, duplicateKey = false } = {}) {
  const parts = [];
  const putByte = b => parts.push(Buffer.from([b]));
  const putInt = n => { const b = Buffer.alloc(4); b.writeInt32BE(n, 0); parts.push(b); };
  const putStr = s => {
    const sb = Buffer.from(s, 'utf8');
    const lb = Buffer.alloc(2); lb.writeUInt16BE(sb.length, 0);
    parts.push(lb, sb);
  };
  putByte(10); putStr(''); // root compound
  putByte(3); putStr('xPos'); putInt(xPos);
  if (duplicateKey) { putByte(3); putStr('xPos'); putInt(xPos); }
  putByte(3); putStr('zPos'); putInt(zPos);
  putByte(8); putStr('Status'); putStr(status);
  // sections: TAG_List of TAG_Compound
  putByte(9); putStr('sections');
  if (emptySections) {
    putByte(10); putInt(0);
  } else {
    putByte(10); putInt(1);
    putByte(1); putStr('Y'); putByte(0);
    putByte(0); // end section compound
  }
  putByte(0); // end root compound
  return Buffer.concat(parts);
}

function writeMcaWithChunk(path, cx, cz, { payload, scheme = 2, offset = 2, count = 1, overlapSlot = false, truncateHeader = false } = {}) {
  if (truncateHeader) {
    writeFileSync(path, Buffer.alloc(4096));
    return;
  }
  const slot = (cx & 31) + ((cz & 31) << 5);
  const totalSectors = offset + count;
  const buf = Buffer.alloc(totalSectors * 4096);
  const loc = (offset << 8) | (count & 0xFF);
  buf.writeUInt32BE(loc >>> 0, slot * 4);
  if (overlapSlot) {
    const otherSlot = (slot + 1) & 1023;
    buf.writeUInt32BE(loc >>> 0, otherSlot * 4);
  }
  const pos = offset * 4096;
  buf.writeInt32BE(payload.length + 1, pos);
  buf.writeUInt8(scheme, pos + 4);
  payload.copy(buf, pos + 5);
  writeFileSync(path, buf);
}

test('assertEngineIdentity accepts 26.x and 1.21.11 Stock Spigot banners and fails closed on non-Spigot or PillowMC output', () => {
  assert.doesNotThrow(() => assertEngineIdentity(
    '[Server thread/INFO]: [PillowMC] Ready on Java 25.0.5.1 (amd64, 16 CPUs, 2048 MiB max heap)',
    'pillow'
  ));
  assert.throws(() => assertEngineIdentity(
    '[Server thread/INFO]: This server is running Spigot version 4601-Spigot-abc123 (MC: 26.3)',
    'pillow'
  ), /Expected PillowMC Ready banner/);

  // 26.1.2-26.4 Stock Spigot banner
  assert.doesNotThrow(() => assertEngineIdentity(
    '[Server thread/INFO]: This server is running Spigot version 4601-Spigot-abc123 (MC: 26.3) (Implementing API version 26.3-R0.1-SNAPSHOT)',
    'stock'
  ));
  // 1.21.11 Stock Spigot banner (CraftBukkit name with -Spigot- version)
  assert.doesNotThrow(() => assertEngineIdentity(
    '[Server thread/INFO]: This server is running CraftBukkit version 4598-Spigot-56165ca-d74c5d8 (MC: 1.21.11 Unobfuscated) (Implementing API version 1.21.11-R0.2-SNAPSHOT)',
    'stock'
  ));

  // Must reject PillowMC output during stock boot (both banner styles)
  assert.throws(() => assertEngineIdentity(
    'This server is running Spigot version 4601-Spigot-abc123\n[PillowMC] Ready on Java 25',
    'stock'
  ), /unexpectedly emitted \[PillowMC\]/);
  assert.throws(() => assertEngineIdentity(
    'This server is running CraftBukkit version 4598-Spigot-56165ca-d74c5d8\n[PillowMC] Ready on Java 21',
    'stock'
  ), /unexpectedly emitted \[PillowMC\]/);

  // Must reject non-Spigot / plain CraftBukkit / cross-line spoof / unknown engine
  assert.throws(() => assertEngineIdentity(
    'This server is running CraftBukkit version 4598-Bukkit-56165ca (MC: 1.21.11)',
    'stock'
  ), /Expected Stock Spigot version banner/);
  assert.throws(() => assertEngineIdentity(
    'This server is running Paper version 1.21.11-123',
    'stock'
  ), /Expected Stock Spigot version banner/);
  assert.throws(() => assertEngineIdentity(
    'This server is running CraftBukkit version 4598-Bukkit\nother-line-Spigot-fake',
    'stock'
  ), /Expected Stock Spigot version banner/);
  assert.throws(() => assertEngineIdentity('anything', 'unknown'), /Unknown expectedEngine/);
});

test('validateReleaseChannelAndTag enforces channel-specific tag formats and prerelease flags', () => {
  assert.deepEqual(
    validateReleaseChannelAndTag({ version: '26.3', tag: 'v26.3-b2', channel: 'beta' }),
    { version: '26.3', tag: 'v26.3-b2', channel: 'beta', isPrerelease: true }
  );
  assert.deepEqual(
    validateReleaseChannelAndTag({ version: '26.3', tag: 'v26.3-rc1', channel: 'rc' }),
    { version: '26.3', tag: 'v26.3-rc1', channel: 'rc', isPrerelease: true }
  );
  assert.deepEqual(
    validateReleaseChannelAndTag({ version: '26.3', tag: 'v26.3.0', channel: 'stable' }),
    { version: '26.3', tag: 'v26.3.0', channel: 'stable', isPrerelease: false }
  );
  assert.throws(() => validateReleaseChannelAndTag({ version: '26.3', tag: 'v26.3-b2', channel: 'stable' }));
  assert.throws(() => validateReleaseChannelAndTag({ version: '26.3', tag: 'v26.3-rc1', channel: 'stable' }));
  assert.throws(() => validateReleaseChannelAndTag({ version: '26.3', tag: 'v26.4-rc1', channel: 'rc' }));
  assert.throws(() => validateReleaseChannelAndTag({ version: '26.3', tag: 'v26.3.0', channel: 'beta' }));
  assert.throws(() => validateReleaseChannelAndTag({ version: '26.3', tag: 'v26.3-rc1', channel: 'nightly' }));
});

test('evaluatePromotionEligibility rejects skipped regressions, reduced groups, and fresh stable runs', () => {
  assert.equal(evaluatePromotionEligibility({ channel: 'beta', profile: 'quick' }).eligible, true);
  assert.equal(evaluatePromotionEligibility({
    channel: 'rc', profile: 'rc', soakSeconds: 60, platformName: 'win32', regressionGroups: ['unit', 'server', 'parity', 'flight']
  }).eligible, true);
  assert.equal(evaluatePromotionEligibility({
    channel: 'rc', profile: 'rc', soakSeconds: 60, platformName: 'linux', regressionGroups: ['unit', 'flight']
  }).eligible, true);
  // Reduced Linux or Windows regression groups MUST NOT be promotion-eligible (M12)
  assert.equal(evaluatePromotionEligibility({
    channel: 'rc', profile: 'rc', soakSeconds: 60, platformName: 'linux', skipRegression: true
  }).eligible, false);
  assert.equal(evaluatePromotionEligibility({
    channel: 'rc', profile: 'rc', soakSeconds: 60, platformName: 'linux', regressionGroups: ['unit']
  }).eligible, false);
  assert.equal(evaluatePromotionEligibility({
    channel: 'rc', profile: 'rc', soakSeconds: 60, platformName: 'win32', regressionGroups: ['unit', 'flight']
  }).eligible, false);
  assert.equal(evaluatePromotionEligibility({ channel: 'rc', profile: 'quick', soakSeconds: 60 }).eligible, false);
  assert.equal(evaluatePromotionEligibility({ channel: 'rc', profile: 'rc', skipAudit: true, soakSeconds: 60 }).eligible, false);
  assert.equal(evaluatePromotionEligibility({ channel: 'rc', profile: 'rc', soakSeconds: 15 }).eligible, false);
  assert.equal(evaluatePromotionEligibility({ channel: 'stable', profile: 'rc', soakSeconds: 60 }).eligible, false);
  assert.equal(evaluatePromotionEligibility({ channel: null, profile: 'rc', soakSeconds: 60 }).eligible, false);
  // Java 21 (e.g. 1.21.11) RC allows skipping the 26.x Mojang-mapped regression matrix while still requiring rc profile + soak >= 45s
  assert.equal(evaluatePromotionEligibility({
    channel: 'rc', profile: 'rc', soakSeconds: 60, platformName: 'linux', minJava: 21, skipRegression: true
  }).eligible, true);
  assert.equal(evaluatePromotionEligibility({
    channel: 'rc', profile: 'rc', soakSeconds: 15, platformName: 'linux', minJava: 21
  }).eligible, false);
  assert.equal(evaluatePromotionEligibility({
    channel: 'rc', profile: 'quick', soakSeconds: 60, platformName: 'linux', minJava: 21
  }).eligible, false);
});

test('snapshotJar creates an immutable verified copy whose digest survives source mutation', () => {
  const tmp = mkdtempSync(join(tmpdir(), 'pillow-snap-'));
  try {
    const src = join(tmp, 'fake-server.jar');
    writeFileSync(src, Buffer.alloc(2 * 1024 * 1024, 0x42));
    const snap = snapshotJar(src, join(tmp, 'snaps'), 'pillow');
    assert.equal(snap.bytes, 2 * 1024 * 1024);
    assert.match(snap.sha256, /^[0-9a-f]{64}$/);
    writeFileSync(src, Buffer.alloc(2 * 1024 * 1024, 0x99));
    assert.equal(sha256File(snap.path), snap.sha256);
    assert.notEqual(sha256File(src), snap.sha256);

    const tiny = join(tmp, 'tiny.jar');
    writeFileSync(tiny, 'not-a-jar');
    assert.throws(() => snapshotJar(tiny, join(tmp, 'snaps'), 'tiny'), /truncated/);
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});

test('verifyReleaseReport enforces full provenance including arch, javaMajor, clean git, audit state, and soak duration', () => {
  const sha = 'a'.repeat(64);
  const stockSha = 'c'.repeat(64);
  const commit = 'd'.repeat(40);
  const valid = {
    schemaVersion: 1,
    version: '26.3',
    profile: 'rc',
    channel: 'rc',
    tag: 'v26.3-rc1',
    overall: 'passed',
    promotionEligible: true,
    git: { commit, shortCommit: commit.slice(0, 7), dirty: false },
    host: { platform: 'win32', arch: 'x64', javaVersion: '25.0.5', javaMajor: 25 },
    artifacts: { candidate: { sha256: sha }, stock: { sha256: stockSha } },
    gates: [
      { name: 'staticAudit', status: 'passed', ms: 10, details: { auditSkipped: false } },
      { name: 'worldRoundTrip', status: 'passed', ms: 20 },
      { name: 'soak', status: 'passed', ms: 60000, details: { elapsedSeconds: 60.1 } },
      { name: 'piArm64Smoke', status: 'skipped', reason: 'skipped-busy', ms: 5 }
    ]
  };
  assert.equal(verifyReleaseReport(valid, {
    requiredGates: ['staticAudit', 'worldRoundTrip', 'soak'],
    expectedVersion: '26.3',
    expectedCandidateSha: sha,
    expectedStockSha: stockSha,
    expectedCommit: commit,
    expectedPlatform: 'win32',
    expectedArch: 'x64',
    expectedJavaMajor: 25,
    expectedChannel: 'rc',
    expectedTag: 'v26.3-rc1',
    expectedProfile: 'rc',
    requireCleanGit: true,
    requireAuditNotSkipped: true,
    requirePromotionEligible: true,
    minSoakSeconds: 60
  }).ok, true);

  assert.equal(verifyReleaseReport(valid, { expectedArch: 'arm64' }).ok, false);
  assert.equal(verifyReleaseReport(valid, { expectedJavaMajor: 26 }).ok, false);
  assert.equal(verifyReleaseReport({ ...valid, host: { ...valid.host, javaMajor: undefined } }, { expectedJavaMajor: 25 }).ok, false);
  assert.equal(verifyReleaseReport({ ...valid, host: { ...valid.host, javaMajor: Number.NaN } }, { expectedJavaMajor: 25 }).ok, false);
  assert.equal(verifyReleaseReport({ ...valid, host: { ...valid.host, javaMajor: '25' } }, { expectedJavaMajor: 25 }).ok, false);
  assert.equal(verifyReleaseReport({ ...valid, git: { ...valid.git, dirty: true } }, { requireCleanGit: true }).ok, false);
  assert.equal(verifyReleaseReport(valid, { minSoakSeconds: 86400 }).ok, false);
  // Strict minimum soak duration (no 95% tolerance): 82080s < 86400s MUST fail, 86400s MUST pass, non-finite MUST fail.
  const soak95pct = {
    ...valid,
    gates: valid.gates.map(g => g.name === 'soak' ? { ...g, details: { elapsedSeconds: 82080 } } : g)
  };
  assert.equal(verifyReleaseReport(soak95pct, { minSoakSeconds: 86400 }).ok, false);
  const soakNonNumeric = {
    ...valid,
    gates: valid.gates.map(g => g.name === 'soak' ? { ...g, details: { elapsedSeconds: '86400' } } : g)
  };
  assert.equal(verifyReleaseReport(soakNonNumeric, { minSoakSeconds: 86400 }).ok, false);
  const soakExact24h = {
    ...valid,
    gates: valid.gates.map(g => g.name === 'soak' ? { ...g, details: { elapsedSeconds: 86400 } } : g)
  };
  assert.equal(verifyReleaseReport(soakExact24h, { minSoakSeconds: 86400 }).ok, true);
  const skippedAudit = {
    ...valid,
    gates: [{ name: 'staticAudit', status: 'passed', ms: 5, details: { auditSkipped: true } }]
  };
  assert.equal(verifyReleaseReport(skippedAudit, { requireAuditNotSkipped: true }).ok, false);
  assert.equal(verifyReleaseReport({ ...valid, promotionEligible: false }, { requirePromotionEligible: true }).ok, false);
});

test('analyzeMemoryTrend fails closed on missing telemetry and detects runaway growth', () => {
  const missing = analyzeMemoryTrend([{ tSec: 0, usedMiB: 200 }, { tSec: 10, usedMiB: 210 }], { minSamples: 4 });
  assert.equal(missing.ok, false);
  assert.equal(missing.missingTelemetry, true);

  const steady = [
    { tSec: 0, usedMiB: 200 },
    { tSec: 10, usedMiB: 320 },
    { tSec: 20, usedMiB: 280 },
    { tSec: 30, usedMiB: 330 },
    { tSec: 40, usedMiB: 290 },
    { tSec: 50, usedMiB: 310 }
  ];
  assert.equal(analyzeMemoryTrend(steady, { minSamples: 4 }).ok, true);

  const leaking = [
    { tSec: 0, usedMiB: 200 },
    { tSec: 10, usedMiB: 260 },
    { tSec: 20, usedMiB: 310 },
    { tSec: 30, usedMiB: 365 },
    { tSec: 40, usedMiB: 420 },
    { tSec: 50, usedMiB: 475 }
  ];
  const res = analyzeMemoryTrend(leaking, { minSamples: 4 });
  assert.equal(res.ok, false);
  assert.equal(res.leaked, true);
});

test('evaluatePiReadiness enforces gentle load, memory, architecture, and lock etiquette', () => {
  assert.equal(evaluatePiReadiness({ load1m: 0.2, availMemMiB: 2200, lockAcquired: true, arch: 'aarch64' }).ready, true);
  assert.match(evaluatePiReadiness({ load1m: 1.8, availMemMiB: 2200, lockAcquired: true, arch: 'aarch64' }).reason, /skipped-busy/);
  assert.match(evaluatePiReadiness({ load1m: 0.1, availMemMiB: 800, lockAcquired: true, arch: 'aarch64' }).reason, /skipped-busy/);
  assert.match(evaluatePiReadiness({ load1m: 0.1, availMemMiB: 2200, lockAcquired: false, arch: 'aarch64' }).reason, /skipped-busy/);
  assert.match(evaluatePiReadiness({ load1m: 0.1, availMemMiB: 2200, lockAcquired: true, arch: 'x86_64' }).reason, /skipped-unsupported-arch/);
});

test('runProcess handles relative/absolute log paths, worker errors, and buffered fatal output during kill', async () => {
  const tmp = mkdtempSync(join(tmpdir(), 'pillow-proc-'));
  try {
    const absLog = join(tmp, 'nested', 'abs.log');
    const rAbs = await runProcess(tmp, process.execPath, ['-e', 'console.log("OK")'], { seconds: 10, log: absLog });
    assert.equal(rAbs.logPath, absLog);
    assert.ok(existsSync(absLog));
    const rRel = await runProcess(tmp, process.execPath, ['-e', 'console.log("OK")'], { seconds: 10, log: 'rel.log' });
    assert.ok(existsSync(rRel.logPath));

    await assert.rejects(() => runProcess(tmp, process.execPath, [
      '-e', 'console.log("[IO-Worker-1/ERROR]: Failed to save chunk");'
    ], { seconds: 10 }), /Fatal server log line/);
    const sculk = '[Worker-Main-4/ERROR]: Detected unsafe terrain read during worldgen: reading from chunk [7, 15] while generating chunk [9, 16] (distance: 2, write radius: 1), step: minecraft:features, currently generating: ResourceKey[minecraft:worldgen/placed_feature / minecraft:sculk_patch_deep_dark]';
    await runProcess(tmp, process.execPath, ['-e', 'console.log(' + JSON.stringify(sculk) + ')'], { seconds: 10 });

    const crashed = await runProcess(tmp, process.execPath, ['-e', 'console.log("MILESTONE"); setInterval(() => {}, 1000);'], {
      seconds: 10,
      allowExpectedCrash: true,
      line(text, { armAndCrash }) {
        if (text === 'MILESTONE') armAndCrash('test kill');
      }
    });
    assert.equal(crashed.crashedAsExpected, true);

    // Process-tree kill: when parent spawns a child JVM/process that inherits stdio, armAndCrash must
    // terminate BOTH parent and child so runProcess closes cleanly instead of hanging on open pipes.
    const crashedTree = await runProcess(tmp, process.execPath, [
      '-e',
      'const { spawn } = require("node:child_process"); const c = spawn(process.execPath, ["-e", "console.log(\'CHILD_READY\'); setInterval(() => {}, 1000);"], { stdio: "inherit" }); c.on("exit", () => process.exit(0));'
    ], {
      seconds: 10,
      allowExpectedCrash: true,
      line(text, { armAndCrash }) {
        if (text === 'CHILD_READY') armAndCrash('test tree kill');
      }
    });
    assert.equal(crashedTree.crashedAsExpected, true);

    // Buffered fatal output emitted alongside MILESTONE must still fail even after armAndCrash (H6)
    await assert.rejects(() => runProcess(tmp, process.execPath, [
      '-e', 'console.log("MILESTONE\\n[Server thread/FATAL]: Corrupted state"); setInterval(() => {}, 1000);'
    ], {
      seconds: 10,
      allowExpectedCrash: true,
      line(text, { armAndCrash }) {
        if (text === 'MILESTONE') armAndCrash('kill after milestone');
      }
    }), /Fatal server log line/);

    // Delayed unexpected exit before scheduled kill fails
    await assert.rejects(() => runProcess(tmp, process.execPath, [
      '-e', 'console.log("MILESTONE"); setTimeout(() => process.exit(3), 20);'
    ], {
      seconds: 10,
      allowExpectedCrash: true,
      line(text, { armAndCrash }) {
        if (text === 'MILESTONE') setTimeout(() => armAndCrash('late kill'), 200);
      }
    }), /exited with code 3|already exited/);
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});

test('RegionIntegrityScanner accepts valid fixtures and rejects synthetic .mca, NBT, and YAML corruption', async () => {
  const jdkHome = resolveJdk(25);
  const javaExe = jdkBin(jdkHome, 'java');
  const tmp = mkdtempSync(join(tmpdir(), 'pillow-scan-test-'));
  try {
    const cp = await compileRegionScanner(tmp, jdkHome);
    const validYaml = 'config-version: 2\nsettings:\n  diagnostics:\n    slow-tick-warning-ms: 150\n';
    const expectedYaml = join(tmp, 'expected.yml');
    writeFileSync(expectedYaml, validYaml, 'utf8');

    const runScanner = (worldDir, yamlPath, extraArgs = []) => runProcess(tmp, javaExe, [
      '-Xmx256M', '-cp', cp, 'RegionIntegrityScanner',
      '--world', worldDir, '--yaml', yamlPath, '--expected-yaml', expectedYaml,
      '--sentinel-key', 'settings.diagnostics.slow-tick-warning-ms', '--sentinel-values', '0,150',
      '--no-zero-mca', '--require-chunk', 'overworld:0,0', ...extraArgs
    ], { seconds: 30, log: `scan-${Date.now()}-${Math.random()}.log`, failOnErrorLine: false });

    // 1. Valid FULL terrain chunk + valid complete YAML passes
    const goodWorld = join(tmp, 'good-world');
    mkdirSync(join(goodWorld, 'region'), { recursive: true });
    const goodPayload = deflateSync(buildMinimalTerrainNbt({ xPos: 0, zPos: 0, status: 'minecraft:full' }));
    writeMcaWithChunk(join(goodWorld, 'region', 'r.0.0.mca'), 0, 0, { payload: goodPayload });
    const goodYaml = join(tmp, 'good.yml');
    writeFileSync(goodYaml, validYaml, 'utf8');
    const okRes = await runScanner(goodWorld, goodYaml);
    assert.match(okRes.tail, /REGION_INTEGRITY_OK mcaFiles=1 terrainChunks=1 entityChunks=0 poiChunks=0 yamlOk=true/);

    // 2. Truncated header (< 8192 bytes) fails
    const truncWorld = join(tmp, 'trunc-world');
    mkdirSync(join(truncWorld, 'region'), { recursive: true });
    writeMcaWithChunk(join(truncWorld, 'region', 'r.0.0.mca'), 0, 0, { payload: goodPayload, truncateHeader: true });
    await assert.rejects(() => runScanner(truncWorld, goodYaml));

    // 3. Sector overlap fails
    const overlapWorld = join(tmp, 'overlap-world');
    mkdirSync(join(overlapWorld, 'region'), { recursive: true });
    writeMcaWithChunk(join(overlapWorld, 'region', 'r.0.0.mca'), 0, 0, { payload: goodPayload, overlapSlot: true });
    await assert.rejects(() => runScanner(overlapWorld, goodYaml));

    // 4. Trailing ZLIB garbage fails (M4)
    const garbageWorld = join(tmp, 'garbage-world');
    mkdirSync(join(garbageWorld, 'region'), { recursive: true });
    writeMcaWithChunk(join(garbageWorld, 'region', 'r.0.0.mca'), 0, 0, {
      payload: Buffer.concat([goodPayload, Buffer.from([0xDE, 0xAD])])
    });
    await assert.rejects(() => runScanner(garbageWorld, goodYaml));

    // 5. Duplicate NBT key fails (M3)
    const dupKeyWorld = join(tmp, 'dupkey-world');
    mkdirSync(join(dupKeyWorld, 'region'), { recursive: true });
    writeMcaWithChunk(join(dupKeyWorld, 'region', 'r.0.0.mca'), 0, 0, {
      payload: deflateSync(buildMinimalTerrainNbt({ xPos: 0, zPos: 0, duplicateKey: true }))
    });
    await assert.rejects(() => runScanner(dupKeyWorld, goodYaml));

    // 6. Required baseline chunk with empty sections or non-FULL status fails (M3)
    const emptySecWorld = join(tmp, 'emptysec-world');
    mkdirSync(join(emptySecWorld, 'region'), { recursive: true });
    writeMcaWithChunk(join(emptySecWorld, 'region', 'r.0.0.mca'), 0, 0, {
      payload: deflateSync(buildMinimalTerrainNbt({ xPos: 0, zPos: 0, emptySections: true }))
    });
    await assert.rejects(() => runScanner(emptySecWorld, goodYaml));

    // 7. Truncated YAML prefix missing settings fails semantic equality (M5)
    const truncYaml = join(tmp, 'trunc.yml');
    writeFileSync(truncYaml, 'config-version: 2\n', 'utf8');
    await assert.rejects(() => runScanner(goodWorld, truncYaml));
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});
