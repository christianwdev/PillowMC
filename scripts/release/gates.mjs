import assert from 'node:assert/strict';
import { copyFileSync, cpSync, existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { delimiter, join } from 'node:path';
import { connectClient, decode, loopbackPort, playPackets, varint } from '../tests/client.mjs';
import {
  analyzeMemoryTrend,
  at,
  ensureDir,
  evaluatePiReadiness,
  jdkBin,
  runProcess,
  writeServerFiles
} from './common.mjs';

const STRIP_ANSI = s => s.replace(/\x1b\[[0-9;]*[a-zA-Z]/g, '').replace(/§[0-9a-fk-or]/gi, '');

function exactVersionRegex(version) {
  return new RegExp(`Starting minecraft server version ${version.replaceAll('.', '\\.')}(?:\\s|$)`);
}

const STOCK_SPIGOT_BANNER_RX = /This server is running (?:Spigot version\b|CraftBukkit version [^\r\n]*-Spigot-)/;

export function assertEngineIdentity(text, expectedEngine) {
  if (expectedEngine === 'pillow') {
    assert.ok(text.includes('[PillowMC] Ready on Java'), 'Expected PillowMC Ready banner');
  } else if (expectedEngine === 'stock') {
    assert.ok(STOCK_SPIGOT_BANNER_RX.test(text), 'Expected Stock Spigot version banner');
    assert.ok(!text.includes('[PillowMC]'), 'Stock Spigot boot unexpectedly emitted [PillowMC] output');
  } else {
    throw new Error(`Unknown expectedEngine: ${expectedEngine}`);
  }
}

/**
 * Extract bundled META-INF/libraries from a Spigot bootstrap JAR once into `destDir`.
 * Returns the classpath string covering all extracted library JARs (including Spigot-API, SnakeYAML, LZ4).
 */
export async function extractBootstrapLibraries(cwd, jdkHome, bootstrapJar, destDir) {
  ensureDir(destDir);
  if (!existsSync(join(destDir, 'META-INF', 'libraries'))) {
    await runProcess(destDir, jdkBin(jdkHome, 'jar'), ['xf', bootstrapJar, 'META-INF/libraries'], {
      seconds: 60,
      log: 'extract-libs.log',
      failOnErrorLine: false
    });
  }
  const jars = [];
  const walk = dir => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const full = join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (entry.name.endsWith('.jar')) jars.push(full);
    }
  };
  walk(join(destDir, 'META-INF', 'libraries'));
  assert.ok(jars.length > 0, `No library JARs extracted from ${bootstrapJar}`);
  return jars.join(delimiter);
}

/**
 * Compile `WorldRoundTripPlugin.java` once against Stock Spigot's API JAR so the identical plugin
 * binary runs across Stock -> PillowMC -> Stock rollback.
 */
async function buildRoundTripPluginJar(cwd, jdkHome, stockLibCp, mcVersion) {
  const classesDir = ensureDir(join(cwd, 'rt-plugin-classes'));
  const src = at('scripts/release/java/WorldRoundTripPlugin.java');
  await runProcess(cwd, jdkBin(jdkHome, 'javac'), [
    '-proc:none', '-encoding', 'UTF-8', '-cp', stockLibCp, '-d', classesDir, src
  ], { seconds: 60, log: 'compile-roundtrip.log', failOnErrorLine: false });

  const apiVer = mcVersion.startsWith('1.21') ? '1.21' : '26.1';
  writeFileSync(join(classesDir, 'plugin.yml'),
    `name: WorldRoundTrip\nversion: 1.0\napi-version: '${apiVer}'\nmain: dev.pillowmc.release.WorldRoundTripPlugin\n`);
  const pluginJar = join(cwd, 'WorldRoundTrip.jar');
  await runProcess(cwd, jdkBin(jdkHome, 'jar'), ['cf', pluginJar, '-C', classesDir, '.'], {
    seconds: 30,
    log: 'jar-roundtrip.log',
    failOnErrorLine: false
  });
  return pluginJar;
}

/**
 * Compile `RegionIntegrityScanner.java` (zero NMS, uses SnakeYAML + LZ4 from extracted libs when available).
 */
export async function compileRegionScanner(cwd, jdkHome, libCp = '') {
  const classesDir = ensureDir(join(cwd, 'scanner-classes'));
  const src = at('scripts/release/java/RegionIntegrityScanner.java');
  const args = ['-proc:none', '-encoding', 'UTF-8'];
  if (libCp) args.push('-cp', libCp);
  args.push('-d', classesDir, src);
  await runProcess(cwd, jdkBin(jdkHome, 'javac'), args, { seconds: 60, log: 'compile-scanner.log', failOnErrorLine: false });
  return libCp ? `${classesDir}${delimiter}${libCp}` : classesDir;
}

function serverHeapArgs(javaMajor, heapMiB = 2048) {
  const args = [`-Xms${Math.min(512, heapMiB)}M`, `-Xmx${heapMiB}M`];
  if (javaMajor >= 25) args.push('-XX:+UseCompactObjectHeaders');
  return args;
}

/**
 * Gate 1: Ordinary production bootstrap (cold + warm boot WITHOUT harness `--add-modules=jdk.incubator.vector`).
 * Exercises PillowMC's real default launch experience, exact MC version banner, `/pillow doctor`, and clean stop.
 */
export async function gateProductionBootstrap(ctx) {
  const cwd = ensureDir(join(ctx.runDir, 'gate-production-bootstrap'));
  writeServerFiles(cwd, { flat: true, allowNether: false });
  const javaExe = jdkBin(ctx.jdkHome, 'java');
  const bootArgs = [...serverHeapArgs(ctx.javaMajor, 1536), '-jar', ctx.candidate.path, '--nogui'];
  const verRx = exactVersionRegex(ctx.version);

  const details = {};
  for (const phase of ['cold', 'warm']) {
    let sawVersion = false;
    let sawReady = false;
    let sawDoctorSummary = false;
    let sawConfigOk = false;
    let stopping = false;
    const t0 = Date.now();
    const res = await runProcess(cwd, javaExe, bootArgs, {
      seconds: 150,
      log: `boot-${phase}.log`,
      line(raw, { send }) {
        const text = STRIP_ANSI(raw);
        if (verRx.test(text)) sawVersion = true;
        if (text.includes('[PillowMC] Ready on Java')) sawReady = true;
        if (text.includes('pillow.yml has no validation warnings')) sawConfigOk = true;
        if (!stopping && /Done \(/.test(text)) {
          send('pillow doctor');
        }
        if (text.includes('Summary:') && text.includes('warning(s)')) {
          sawDoctorSummary = true;
          if (!stopping) {
            stopping = true;
            send('stop');
          }
        }
      }
    });
    assert.ok(sawVersion, `Boot (${phase}) did not report exact Minecraft version ${ctx.version}`);
    assert.ok(sawReady, `Boot (${phase}) did not emit [PillowMC] Ready banner`);
    assert.ok(sawDoctorSummary && sawConfigOk, `Boot (${phase}) did not complete clean /pillow doctor`);
    details[phase] = { ms: Date.now() - t0, log: res.logPath };
  }
  return details;
}

/**
 * Gate 2: Three-phase World Round-Trip & Rollback Parity (Stock -> PillowMC -> Stock).
 * Uses identical Bukkit-API plugin binary across all 3 boots with Overworld + Nether enabled,
 * verifies exact MC version and expected engine identity on every boot.
 */
export async function gateWorldRoundTrip(ctx) {
  assert.ok(ctx.stock, 'WorldRoundTrip requires Stock Spigot JAR');
  const cwd = ensureDir(join(ctx.runDir, 'gate-world-roundtrip'));
  const pluginJar = await buildRoundTripPluginJar(cwd, ctx.jdkHome, ctx.stockLibCp, ctx.version);
  const javaExe = jdkBin(ctx.jdkHome, 'java');
  const heap = serverHeapArgs(ctx.javaMajor, 2048);
  const verRx = exactVersionRegex(ctx.version);

  const runBoot = async (label, jarPath, expectedEngine, mode, expectedDigest, worldCopyFrom) => {
    const work = ensureDir(join(cwd, label));
    // Disable structure generation to avoid upstream Stock Spigot 1.21.11's AsyncStructureSpawnEvent
    // shutdown race on Worker-Main threads while preserving full natural Overworld + Nether terrain.
    writeServerFiles(work, { flat: false, allowNether: true, properties: { 'generate-structures': false } });
    if (worldCopyFrom) {
      for (const wdir of ['world', 'world_nether']) {
        const src = join(worldCopyFrom, wdir);
        if (existsSync(src)) cpSync(src, join(work, wdir), { recursive: true });
      }
    }
    copyFileSync(pluginJar, join(ensureDir(join(work, 'plugins')), 'WorldRoundTrip.jar'));
    const flags = [...heap, `-Dpillow.roundtrip.mode=${mode}`];
    if (expectedDigest) flags.push(`-Dpillow.roundtrip.expectedDigest=${expectedDigest}`);
    flags.push('-jar', jarPath, '--nogui');

    let markerLine = null;
    let sawVersion = false;
    const res = await runProcess(work, javaExe, flags, {
      seconds: 240,
      log: `${label}.log`,
      line(raw) {
        const text = STRIP_ANSI(raw);
        if (verRx.test(text)) sawVersion = true;
        if (/ROUNDTRIP_(?:SEED|MUTATE|VERIFY)_OK /.test(text)) markerLine = text;
      }
    });
    const fullLog = STRIP_ANSI(readFileSync(res.logPath, 'utf8'));
    assert.ok(sawVersion, `${label} did not report exact Minecraft version ${ctx.version}`);
    assertEngineIdentity(fullLog, expectedEngine);
    assert.ok(markerLine, `Missing ROUNDTRIP_*_OK marker in ${label} (${res.logPath})`);
    return { work, markerLine, log: res.logPath };
  };

  // Phase 1: Stock Spigot seeds Overworld (neg + pos) + Nether fixtures
  const p1 = await runBoot('1-stock-seed', ctx.stock.path, 'stock', 'seed', '', null);
  const seedMatch = p1.markerLine.match(/ROUNDTRIP_SEED_OK digest=([0-9a-f]{64})/);
  assert.ok(seedMatch, `Could not parse seed digest from: ${p1.markerLine}`);
  const seedDigest = seedMatch[1];

  // Phase 2: PillowMC loads Stock world, verifies exact seed digest + independent postconditions, mutates & saves
  const p2 = await runBoot('2-pillow-mutate', ctx.candidate.path, 'pillow', 'mutate', seedDigest, p1.work);
  const mutMatch = p2.markerLine.match(/ROUNDTRIP_MUTATE_OK before=([0-9a-f]{64}) after=([0-9a-f]{64})/);
  assert.ok(mutMatch, `Could not parse mutate digests from: ${p2.markerLine}`);
  assert.equal(mutMatch[1], seedDigest, 'PillowMC pre-mutation digest mismatch');
  assert.notEqual(mutMatch[2], seedDigest, 'PillowMC post-mutation digest did not change');
  const mutatedDigest = mutMatch[2];

  // Phase 3: Stock Spigot loads PillowMC-saved world and verifies exact mutated digest + postconditions
  const p3 = await runBoot('3-stock-rollback', ctx.stock.path, 'stock', 'verify', mutatedDigest, p2.work);
  const verMatch = p3.markerLine.match(/ROUNDTRIP_VERIFY_OK digest=([0-9a-f]{64})/);
  assert.ok(verMatch && verMatch[1] === mutatedDigest, `Rollback digest mismatch: ${p3.markerLine}`);

  return {
    seedDigest,
    mutatedDigest,
    rollbackDigest: verMatch[1]
  };
}

/**
 * Gate 3: Crash-Recovery & Pre-Reboot Disk Integrity Gate.
 *
 * 1. Commits all 25 baseline Overworld chunks (-2..2 x -2..2) and Nether spawn chunk (0,0) via `save-all flush`.
 * 2. Captures the exact pre-crash `pillow.yml` AND expected post-update `pillow.yml` so YAML durability
 *    requires semantic equality to a complete valid document (never a truncated prefix!).
 * 3. Starts a large async pregen AND concurrent live `/pillow config set` writes; arms SIGKILL ONLY after
 *    independently observing active pregen (`inFlight=[1-9]`) and rejects completed/cancelled pregen!
 * 4. BEFORE EITHER REBOOT, runs `RegionIntegrityScanner` requiring ALL 25 Overworld chunks + `nether:0,0`
 *    plus complete semantic YAML equality.
 * 5. Independently reboots the crashed world on PillowMC and Stock Spigot, requiring acknowledged `save-all flush`
 *    + exact engine identity + zero errors on both.
 */
export async function gateCrashRecovery(ctx) {
  assert.ok(ctx.stock, 'CrashRecovery requires Stock Spigot JAR');
  const cwd = ensureDir(join(ctx.runDir, 'gate-crash-recovery'));
  const scannerCp = await compileRegionScanner(cwd, ctx.jdkHome, ctx.pillowLibCp);
  const javaExe = jdkBin(ctx.jdkHome, 'java');
  const heap = serverHeapArgs(ctx.javaMajor, 2048);
  const verRx = exactVersionRegex(ctx.version);

  const crashWork = ensureDir(join(cwd, '1-pillow-crash'));
  writeServerFiles(crashWork, { flat: false, allowNether: true });

  const oldYamlPath = join(cwd, 'expected-pillow-old.yml');
  const newYamlPath = join(cwd, 'expected-pillow-new.yml');

  let stage = 'boot';
  let killPoll = null;
  let killTimer = null;
  let sawInFlight = false;
  let sawCrashVersion = false;
  let pregenPrematureEnd = false;

  const crashRes = await runProcess(crashWork, javaExe, [...heap, '-jar', ctx.candidate.path, '--nogui'], {
    seconds: 210,
    log: 'crash-run.log',
    allowExpectedCrash: true,
    close: () => {
      if (killPoll) { clearInterval(killPoll); killPoll = null; }
      if (killTimer) { clearTimeout(killTimer); killTimer = null; }
    },
    line(raw, { send, armAndCrash, fail }) {
      const text = STRIP_ANSI(raw);
      if (verRx.test(text)) sawCrashVersion = true;
      if (stage === 'boot' && /Done \(/.test(text)) {
        stage = 'baseline-pregen';
        // Flush a 5x5 Overworld baseline (-2..2 x -2..2 = 25 chunks) and 3x3 Nether baseline (-1..1 x -1..1 = 9 chunks).
        send('pillow pregen 0 0 32 world');
      } else if (stage === 'baseline-pregen' && text.includes('Pregen world done:')) {
        stage = 'baseline-nether';
        send('pillow pregen 0 0 16 world_nether');
      } else if (stage === 'baseline-nether' && text.includes('Pregen world_nether done:')) {
        stage = 'baseline-save';
        send('save-all flush');
      } else if (stage === 'baseline-save' && /Saved the game/.test(text)) {
        // Snapshot the complete committed pillow.yml and construct the exact expected post-update document.
        const rawOldYaml = readFileSync(join(crashWork, 'pillow.yml'), 'utf8');
        writeFileSync(oldYamlPath, rawOldYaml, 'utf8');
        const rawNewYaml = rawOldYaml.replace(/slow-tick-warning-ms:\s*0\b/, 'slow-tick-warning-ms: 150');
        assert.notEqual(rawNewYaml, rawOldYaml, 'Expected slow-tick-warning-ms: 0 in baseline pillow.yml');
        writeFileSync(newYamlPath, rawNewYaml, 'utf8');

        stage = 'inflight';
        // Large radius (1024 blocks = 129x129 chunks) guarantees sustained active in-flight generation!
        send('pillow pregen -256 256 1024 world');
        send('pillow config set slow-tick-warning-ms 150');
        killPoll = setInterval(() => send('pillow pregen status'), 150);
      } else if (stage === 'inflight' || stage === 'killing') {
        // Keep watching for premature completion/cancellation even during the kill delay (H5).
        if (/Pregen world done:|Cancelled pregen job/.test(text)) {
          pregenPrematureEnd = true;
          if (killTimer) { clearTimeout(killTimer); killTimer = null; }
          fail(new Error(`Pregen ended before intentional crash could fire: ${text}`));
          return;
        }
        if (stage === 'inflight' && /inFlight=[1-9]/.test(text)) {
          sawInFlight = true;
          stage = 'killing';
          clearInterval(killPoll);
          killPoll = null;
          // Trigger one more concurrent config write right before SIGKILL.
          send('pillow config set slow-tick-warning-ms 150');
          killTimer = setTimeout(() => {
            killTimer = null;
            armAndCrash('active in-flight pregen + concurrent config write');
          }, 120);
        }
      }
    }
  });
  const crashFullLog = STRIP_ANSI(readFileSync(crashRes.logPath, 'utf8'));
  assert.ok(sawCrashVersion, `crash-run did not report exact Minecraft version ${ctx.version}`);
  assertEngineIdentity(crashFullLog, 'pillow');
  assert.ok(sawInFlight && !pregenPrematureEnd, `Did not observe active in-flight pregen before crash (stage=${stage})`);
  assert.ok(crashRes.crashedAsExpected, 'Expected intentional SIGKILL during active in-flight pregen');

  // Phase 2: PRE-REBOOT raw disk integrity scan requiring ALL 25 Overworld + ALL 9 Nether baseline chunks (34 total) + --no-zero-mca + exact YAML!
  const requireArgs = ['--no-zero-mca', '--require-dimension', 'overworld', '--require-dimension', 'nether'];
  for (let cx = -2; cx <= 2; cx++) {
    for (let cz = -2; cz <= 2; cz++) {
      requireArgs.push('--require-chunk', `overworld:${cx},${cz}`);
    }
  }
  for (let cx = -1; cx <= 1; cx++) {
    for (let cz = -1; cz <= 1; cz++) {
      requireArgs.push('--require-chunk', `nether:${cx},${cz}`);
    }
  }

  const scanRes = await runProcess(cwd, javaExe, [
    '-Xmx768M', '-cp', scannerCp, 'RegionIntegrityScanner',
    '--world', join(crashWork, 'world'),
    '--yaml', join(crashWork, 'pillow.yml'),
    '--expected-yaml', oldYamlPath,
    '--expected-yaml', newYamlPath,
    '--sentinel-key', 'settings.diagnostics.slow-tick-warning-ms',
    '--sentinel-values', '0,150',
    '--min-chunks', '34',
    ...requireArgs
  ], { seconds: 120, log: 'pre-reboot-scan.log', failOnErrorLine: false });
  const scanMatch = scanRes.tail.match(/REGION_INTEGRITY_OK mcaFiles=(\d+) terrainChunks=(\d+) entityChunks=(\d+) poiChunks=(\d+) yamlOk=true/);
  assert.ok(scanMatch, `Pre-reboot disk integrity scan failed:\n${scanRes.tail}`);

  // Phase 3 & 4: Independent clean reboots on PillowMC and Stock Spigot with verified save-all flush acks!
  const verifyReboot = async (dirName, jarPath, expectedEngine) => {
    const rebootDir = ensureDir(join(cwd, dirName));
    cpSync(crashWork, rebootDir, { recursive: true });
    let phase = 'boot';
    let sawVersion = false;
    let sawSaved = false;
    const res = await runProcess(rebootDir, javaExe, [...heap, '-jar', jarPath, '--nogui'], {
      seconds: 150,
      log: `${dirName}.log`,
      line(raw, { send }) {
        const text = STRIP_ANSI(raw);
        if (verRx.test(text)) sawVersion = true;
        if (phase === 'boot' && /Done \(/.test(text)) {
          phase = 'saving';
          send('save-all flush');
        } else if (phase === 'saving' && /Saved the game/.test(text)) {
          sawSaved = true;
          phase = 'stop';
          send('stop');
        }
      }
    });
    const fullLog = STRIP_ANSI(readFileSync(res.logPath, 'utf8'));
    assert.ok(sawVersion, `${dirName} did not report exact Minecraft version ${ctx.version}`);
    assertEngineIdentity(fullLog, expectedEngine);
    assert.ok(sawSaved, `${dirName} did not acknowledge post-crash save-all flush`);
  };

  await verifyReboot('2-pillow-reboot', ctx.candidate.path, 'pillow');
  await verifyReboot('3-stock-reboot', ctx.stock.path, 'stock');

  return {
    mcaFiles: Number(scanMatch[1]),
    terrainChunks: Number(scanMatch[2]),
    entityChunks: Number(scanMatch[3]),
    poiChunks: Number(scanMatch[4]),
    requiredBaselineChunks: 34,
    yamlSemanticDurable: true,
    pillowRebootOk: true,
    stockRebootOk: true
  };
}

/**
 * Gate 4: Subsystem Kill-Switches, JVM Overrides, Restart-Latched Keys & Low-Heap Resilience.
 *
 * 1. Boot 1 (pure conservative `pillow.yml`, NO JVM overrides): asserts ALL 9 conservative keys via ordered
 *    `/pillow config get` responses, verifies `FastDeflater` is genuinely disabled in `/pillow status`,
 *    updates restart-latched `serial-features` to `false`, and asserts a SECOND distinct observation confirms
 *    the live runtime value stayed latched at `true`.
 * 2. Boot 2 (reboot same conservative dir WITH `-Dpillowmc.fastDeflate=true`): asserts persisted
 *    `serial-features` is now `false` after restart AND JVM override `-Dpillowmc.fastDeflate=true` takes precedence.
 * 3. Boot 3 (low-heap `-Xms256M -Xmx512M`): verifies active low-heap pools, pregen, save-all flush ack, and stop.
 */
export async function gateKillSwitches(ctx) {
  const cwd = ensureDir(join(ctx.runDir, 'gate-kill-switches'));
  const javaExe = jdkBin(ctx.jdkHome, 'java');

  const consDir = ensureDir(join(cwd, 'conservative'));
  const conservativeYml = [
    'config-version: 2',
    'settings:',
    '  compression:',
    '    fast-deflate: false',
    '    adaptive-chunk-deflate: false',
    '    native-packets: false',
    '  worldgen:',
    '    serial-features: true',
    '    parallel-lighting: false',
    '  networking:',
    '    tick-packet-batching: false',
    '  storage:',
    '    auto-truncate-regions: false',
    '    auto-compact-slack-percent: 0',
    '  pregen:',
    '    max-in-flight-tiles: 1',
    ''
  ].join('\n');
  writeServerFiles(consDir, { flat: true, allowNether: false, pillowYml: conservativeYml });

  const allConservativeKeys = [
    ['settings.compression.fast-deflate', 'false'],
    ['settings.compression.adaptive-chunk-deflate', 'false'],
    ['settings.compression.native-packets', 'false'],
    ['settings.worldgen.serial-features', 'true'],
    ['settings.worldgen.parallel-lighting', 'false'],
    ['settings.networking.tick-packet-batching', 'false'],
    ['settings.storage.auto-truncate-regions', 'false'],
    ['settings.storage.auto-compact-slack-percent', '0'],
    ['settings.pregen.max-in-flight-tiles', '1']
  ];

  // Boot 1: pure conservative (no JVM override) + live restart-latched mutation test
  const verRx = exactVersionRegex(ctx.version);
  const boot1Obs = [];
  let currentKey = null;
  let sawRestartRequired = false;
  let sawStatusConservative = false;
  let sawConfigOk = false;
  let boot1Stage = 'boot';

  const b1Res = await runProcess(consDir, javaExe, [...serverHeapArgs(ctx.javaMajor, 1536), '-jar', ctx.candidate.path, '--nogui'], {
    seconds: 150,
    log: 'conservative-boot1.log',
    line(raw, { send }) {
      const text = STRIP_ANSI(raw);
      if (boot1Stage === 'boot' && /Done \(/.test(text)) {
        boot1Stage = 'query1';
        for (const [key] of allConservativeKeys) send(`pillow config get ${key}`);
        send('pillow status');
        send('pillow doctor');
      }
      const keyMatch = text.match(/\[PillowMC\] (settings\.[a-z0-9.-]+)/);
      if (keyMatch) currentKey = keyMatch[1];
      const valMatch = text.match(/Effective value:\s*([^\s(]+)(.*)/);
      if (valMatch && currentKey) {
        boot1Obs.push({ key: currentKey, value: valMatch[1], overridden: valMatch[2].includes('overridden by -D') });
        currentKey = null;
        if (boot1Stage === 'query1' && boot1Obs.length === allConservativeKeys.length) {
          boot1Stage = 'mutate-latched';
          send('pillow config set serial-features false');
        } else if (boot1Stage === 'query2' && boot1Obs.length === allConservativeKeys.length + 1) {
          boot1Stage = 'stop';
          send('stop');
        }
      }
      if (text.includes('fastDeflate=false') && text.includes('parallelLight=false') && text.includes('serialFeat=true') && text.includes('tickBatch=false')) {
        sawStatusConservative = true;
      }
      if (text.includes('pillow.yml has no validation warnings')) sawConfigOk = true;
      if (boot1Stage === 'mutate-latched' && text.includes('requires a server restart')) {
        sawRestartRequired = true;
        boot1Stage = 'query2';
        send('pillow config get settings.worldgen.serial-features');
      }
    }
  });

  assert.equal(boot1Obs.length, allConservativeKeys.length + 1,
    `Expected ${allConservativeKeys.length + 1} ordered config observations, got ${boot1Obs.length}`);
  for (let i = 0; i < allConservativeKeys.length; i++) {
    const [key, expectedVal] = allConservativeKeys[i];
    assert.equal(boot1Obs[i].key, key);
    assert.equal(boot1Obs[i].value, expectedVal, `Conservative key ${key} expected ${expectedVal}, got ${boot1Obs[i].value}`);
    assert.equal(boot1Obs[i].overridden, false, `Conservative boot1 should not be JVM-overridden for ${key}`);
  }
  // Distinct post-mutation observation must STILL show latched value 'true'!
  const postMutObs = boot1Obs[allConservativeKeys.length];
  assert.equal(postMutObs.key, 'settings.worldgen.serial-features');
  assert.equal(postMutObs.value, 'true', 'Restart-only serial-features mutated live before restart!');
  assert.ok(sawRestartRequired, 'Updating serial-features did not emit restart-required notice');
  assert.ok(sawStatusConservative, '/pillow status did not confirm conservative runtime subsystem states');
  assert.ok(sawConfigOk, 'Conservative pillow.yml triggered unexpected validation warnings');
  const b1Log = STRIP_ANSI(readFileSync(b1Res.logPath, 'utf8'));
  assert.ok(verRx.test(b1Log), `killSwitches boot1 exact version mismatch (${ctx.version})`);
  assertEngineIdentity(b1Log, 'pillow');

  // Boot 2: reboot same directory WITH `-Dpillowmc.fastDeflate=true` -> verify persisted serial-features=false AND JVM override!
  const boot2Obs = [];
  let key2 = null;
  let boot2Stage = 'boot';
  const b2Res = await runProcess(consDir, javaExe, [
    ...serverHeapArgs(ctx.javaMajor, 1536),
    '-Dpillowmc.fastDeflate=true',
    '-jar', ctx.candidate.path, '--nogui'
  ], {
    seconds: 150,
    log: 'conservative-boot2-override.log',
    line(raw, { send }) {
      const text = STRIP_ANSI(raw);
      if (boot2Stage === 'boot' && /Done \(/.test(text)) {
        boot2Stage = 'query';
        send('pillow config get settings.worldgen.serial-features');
        send('pillow config get settings.compression.fast-deflate');
      }
      const km = text.match(/\[PillowMC\] (settings\.[a-z0-9.-]+)/);
      if (km) key2 = km[1];
      const vm = text.match(/Effective value:\s*([^\s(]+)(.*)/);
      if (vm && key2) {
        boot2Obs.push({ key: key2, value: vm[1], overridden: vm[2].includes('overridden by -D') });
        key2 = null;
        if (boot2Obs.length === 2) {
          boot2Stage = 'stop';
          send('stop');
        }
      }
    }
  });
  assert.equal(boot2Obs.length, 2, 'Expected 2 config observations on Boot 2');
  assert.deepEqual(boot2Obs[0], { key: 'settings.worldgen.serial-features', value: 'false', overridden: false },
    'Persisted restart-only serial-features=false did not take effect after reboot');
  assert.deepEqual(boot2Obs[1], { key: 'settings.compression.fast-deflate', value: 'true', overridden: true },
    'JVM property -Dpillowmc.fastDeflate=true did not override pillow.yml');
  const b2Log = STRIP_ANSI(readFileSync(b2Res.logPath, 'utf8'));
  assert.ok(verRx.test(b2Log), `killSwitches boot2 exact version mismatch (${ctx.version})`);
  assertEngineIdentity(b2Log, 'pillow');

  // Boot 3: Low-heap resilience (-Xms256M -Xmx512M)
  const lowHeapDir = ensureDir(join(cwd, 'low-heap-512m'));
  writeServerFiles(lowHeapDir, { flat: false, allowNether: false, properties: { 'view-distance': 4, 'simulation-distance': 4 } });
  let lowHeapPoolsActive = false;
  let lowHeapSaved = false;
  let lowHeapStage = 'boot';
  const b3Res = await runProcess(lowHeapDir, javaExe, [
    '-Xms256M', '-Xmx512M',
    ...(ctx.javaMajor >= 25 ? ['-XX:+UseCompactObjectHeaders'] : []),
    '-jar', ctx.candidate.path, '--nogui'
  ], {
    seconds: 180,
    log: 'low-heap-512m.log',
    line(raw, { send }) {
      const text = STRIP_ANSI(raw);
      if (lowHeapStage === 'boot' && /Done \(/.test(text)) {
        lowHeapStage = 'pregen';
        send('pillow memory');
        send('pillow pregen 0 0 32');
      } else if (text.includes('Low-heap pools: active')) {
        lowHeapPoolsActive = true;
      } else if (lowHeapStage === 'pregen' && text.includes('Pregen world done:')) {
        lowHeapStage = 'save';
        send('save-all flush');
      } else if (lowHeapStage === 'save' && /Saved the game/.test(text)) {
        lowHeapSaved = true;
        lowHeapStage = 'stop';
        send('stop');
      }
    }
  });
  assert.ok(lowHeapPoolsActive, 'Low-heap (-Xmx512M) did not report active low-heap pools');
  assert.ok(lowHeapSaved, 'Low-heap (-Xmx512M) did not complete pregen + save-all flush');
  const b3Log = STRIP_ANSI(readFileSync(b3Res.logPath, 'utf8'));
  assert.ok(verRx.test(b3Log), `killSwitches boot3 exact version mismatch (${ctx.version})`);
  assertEngineIdentity(b3Log, 'pillow');

  return {
    verifiedKeys: allConservativeKeys.length,
    restartLatchedPersisted: true,
    jvmOverrideVerified: true,
    lowHeap512mPassed: true
  };
}

/**
 * Gate 5: Bounded Live Soak & Paranoid Netty Leak Detection.
 *
 * Requires:
 * - Full requested duration elapsed & intentional shutdown (no premature exit).
 * - >= 2 COMPLETED play sessions (handshake + login + config + chunks + movement).
 * - >= 4 heap telemetry samples and >= 3 direct-buffer telemetry samples (fails on missing telemetry).
 * - Zero Netty `LEAK:` lines, zero errors, and healthy post-warmup heap + direct-buffer trends.
 */
export async function gateSoak(ctx, { durationSeconds = 45 } = {}) {
  const cwd = ensureDir(join(ctx.runDir, 'gate-soak'));
  const port = await loopbackPort();
  const pkt = playPackets(ctx.protocol);
  writeServerFiles(cwd, {
    flat: true,
    allowNether: false,
    properties: {
      'server-port': port,
      'network-compression-threshold': 256,
      'view-distance': 6,
      'simulation-distance': 6
    }
  });

  const javaExe = jdkBin(ctx.jdkHome, 'java');
  const heap = serverHeapArgs(ctx.javaMajor, 2048);

  let done = false;
  let completedFullDuration = false;
  let startedAt = 0;
  let endedAt = 0;
  let activeSocket = null;
  let completedSessions = 0;
  let totalChunks = 0;
  let totalBatches = 0;
  let totalSaves = 0;
  const heapSamples = [];
  const directSamples = [];
  const timers = [];

  const cleanupTimers = () => {
    for (const t of timers) { clearInterval(t); clearTimeout(t); }
    timers.length = 0;
    try { activeSocket?.destroy(); } catch {}
    activeSocket = null;
  };

  function spawnClientCycle(idx, fail) {
    if (done) return;
    let clientChunks = 0;
    let tpAccepted = false;
    let moveTimer = null;
    let moveStep = 0;
    let sessionCounted = false;
    let posX = 0, posY = 64, posZ = 0;
    let closedByUs = false;
    const stopMove = () => {
      if (moveTimer) { clearInterval(moveTimer); moveTimer = null; }
    };
    const c = connectClient({
      port,
      name: `Soak${idx}`,
      index: idx,
      radius: 6,
      threshold: 256,
      protocol: ctx.protocol,
      fail: err => { stopMove(); if (!closedByUs && !done) fail(err); },
      done: () => done || closedByUs,
      play(id, p) {
        if (id === pkt.cbPlayerPos) {
          const [tp, off] = decode(p);
          if (p.length >= off + 24) {
            posX = p.readDoubleBE(off);
            posY = p.readDoubleBE(off + 8);
            posZ = p.readDoubleBE(off + 16);
          }
          // Wait 300ms (~6 server ticks) so Spigot establishes movement baseline before accepting teleport (H9).
          const tpPayload = p.subarray(off, off + 24);
          timers.push(setTimeout(() => {
            if (done || closedByUs) return;
            if (ctx.protocol >= 777) c.send(pkt.sbAcceptTp, varint(tp), tpPayload, Buffer.alloc(8));
            else c.send(pkt.sbAcceptTp, varint(tp));
            c.send(pkt.sbPlayerLoaded);
            tpAccepted = true;
          }, 300));
        } else if (id === pkt.cbChunk) {
          clientChunks++;
          totalChunks++;
        } else if (id === pkt.cbBatchDone) {
          totalBatches++;
          const quota = Buffer.alloc(4);
          quota.writeFloatBE(24);
          c.send(pkt.sbBatchAck, quota);
          if (tpAccepted && !moveTimer && moveStep === 0 && clientChunks >= 49) {
            // Pace movement smoothly at 0.25 blocks per 100ms tick with sbTickEnd boundaries (H9).
            moveTimer = setInterval(() => {
              if (done || closedByUs) { stopMove(); return; }
              moveStep++;
              const mv = Buffer.alloc(25);
              mv.writeDoubleBE(posX + moveStep * 0.25, 0);
              mv.writeDoubleBE(posY, 8);
              mv.writeDoubleBE(posZ, 16);
              mv.writeUInt8(1, 24);
              c.send(pkt.sbMovePos, mv);
              c.send(pkt.sbTickEnd);
              if (moveStep >= 8) {
                stopMove();
                // Count session as completed only after surviving 500ms post-movement without kick.
                timers.push(setTimeout(() => {
                  if (!done && !closedByUs && !sessionCounted) {
                    sessionCounted = true;
                    completedSessions++;
                  }
                }, 500));
              }
            }, 100);
            timers.push(moveTimer);
          }
        } else if (id === pkt.cbKeepAlive) {
          c.send(pkt.sbKeepAlive, p);
        } else if (id === pkt.cbDisconnect) {
          stopMove();
          if (!done && !closedByUs) fail(new Error('Soak client disconnected: ' + p.toString().slice(0, 150)));
        }
      }
    });
    activeSocket = c.socket;
    const cycleMs = Math.max(8000, Math.min(15000, Math.floor((durationSeconds * 1000) / 3)));
    const t = setTimeout(() => {
      if (done) return;
      stopMove();
      closedByUs = true;
      try { c.socket.end(); } catch {}
      timers.push(setTimeout(() => spawnClientCycle(idx + 1, fail), 800));
    }, cycleMs);
    timers.push(t);
  }

  let started = false;
  const verRx = exactVersionRegex(ctx.version);
  const soakRes = await runProcess(cwd, javaExe, [
    ...heap,
    '-Dio.netty.leakDetection.level=paranoid',
    '-jar', ctx.candidate.path, '--nogui'
  ], {
    seconds: durationSeconds + 150,
    log: 'soak.log',
    extraFatalPatterns: [/LEAK:/i, /ResourceLeakDetector/i],
    close: cleanupTimers,
    line(raw, { send, fail }) {
      const text = STRIP_ANSI(raw);
      if (!started && /Done \(/.test(text)) {
        started = true;
        startedAt = Date.now();
        // Immediate baseline memory probe so even short RC soaks collect >= 5 samples.
        send('pillow memory');
        spawnClientCycle(1, fail);
        const probeMs = Math.max(4000, Math.min(15000, Math.floor((durationSeconds * 1000) / 5)));
        timers.push(setInterval(() => {
          if (done) return;
          send('pillow memory');
          send('save-all');
        }, probeMs));
        timers.push(setTimeout(() => {
          done = true;
          completedFullDuration = true;
          endedAt = Date.now();
          cleanupTimers();
          send('pillow memory');
          send('save-all flush');
          send('stop');
        }, durationSeconds * 1000));
      }
      const heapMatch = text.match(/Heap:\s*(\d+)\s*\/\s*(\d+)\s*MiB committed/);
      if (heapMatch && startedAt > 0) {
        heapSamples.push({ tSec: (Date.now() - startedAt) / 1000, usedMiB: Number(heapMatch[1]), committedMiB: Number(heapMatch[2]) });
      }
      const directMatch = text.match(/Buffer pool direct:.*used=([0-9.]+)\s*MiB/);
      if (directMatch && startedAt > 0) {
        directSamples.push({ tSec: (Date.now() - startedAt) / 1000, usedMiB: Number(directMatch[1]) });
      }
      if (/Saved the game/.test(text)) totalSaves++;
    }
  });

  const elapsedSeconds = startedAt > 0 && endedAt > 0 ? (endedAt - startedAt) / 1000 : 0;
  const soakFullLog = STRIP_ANSI(readFileSync(soakRes.logPath, 'utf8'));
  assert.ok(verRx.test(soakFullLog), `soak did not report exact Minecraft version ${ctx.version}`);
  assertEngineIdentity(soakFullLog, 'pillow');
  assert.ok(completedFullDuration && elapsedSeconds >= durationSeconds * 0.95,
    `Soak exited prematurely (${elapsedSeconds.toFixed(1)}s < ${durationSeconds}s)`);
  assert.ok(completedSessions >= 2, `Soak expected >= 2 completed play sessions, got ${completedSessions}`);
  assert.ok(totalChunks >= 100, `Soak expected >= 100 chunks delivered, got ${totalChunks}`);
  assert.ok(totalBatches >= 2, `Soak expected >= 2 chunk batches, got ${totalBatches}`);
  assert.ok(totalSaves >= 2, `Soak expected >= 2 completed saves, got ${totalSaves}`);

  const heapTrend = analyzeMemoryTrend(heapSamples, { minSamples: 4, maxSlopeMiBPerMin: 20, maxNetGrowthMiB: 128 });
  assert.ok(!heapTrend.missingTelemetry, `Soak collected insufficient heap telemetry (${heapSamples.length} samples)`);
  assert.ok(heapTrend.ok, `Soak heap trend indicates potential leak: ${JSON.stringify(heapTrend)}`);

  const directTrend = analyzeMemoryTrend(directSamples, { minSamples: 3, maxSlopeMiBPerMin: 10, maxNetGrowthMiB: 64, maxPeakMiB: 256 });
  assert.ok(!directTrend.missingTelemetry, `Soak collected insufficient direct-buffer telemetry (${directSamples.length} samples)`);
  assert.ok(directTrend.ok, `Soak direct-buffer trend indicates leak/excessive growth: ${JSON.stringify(directTrend)}`);

  return {
    durationSeconds,
    elapsedSeconds: Number(elapsedSeconds.toFixed(1)),
    completedSessions,
    totalChunks,
    totalBatches,
    totalSaves,
    heapTrend,
    directTrend,
    nettyLeaks: 0
  };
}

/**
 * Gate 6 (Supplemental, Gentle): Raspberry Pi ARM64 smoke verification.
 *
 * Strictly respects other agents working on low-tier device tuning:
 * - Pre-flight probe skips immediately before upload if Pi is busy.
 * - Remote execution script holds a single `flock` across telemetry re-check (load <= 1.25, avail RAM >= 1200 MiB,
 *   arch == aarch64) AND server execution, uses `mktemp -d` with cleanup `trap`, bounded `timeout`,
 *   conditional compact headers (Java 25+ only), checked exit code, and full-log error scanning!
 */
export async function gatePiArm64Smoke(ctx, { host = 'pi' } = {}) {
  const cwd = ensureDir(join(ctx.runDir, 'gate-pi-smoke'));
  const probeCmd = [
    'exec 9>/tmp/pillowmc-rc-smoke.lock',
    'if ! flock -n 9; then echo "LOCK=0"; exit 0; fi',
    'echo "LOCK=1"',
    'awk \'{print "LOAD=" $1}\' /proc/loadavg',
    'free -m | awk \'/^Mem:/ {print "AVAIL=" $7}\'',
    'uname -m | awk \'{print "ARCH=" $1}\''
  ].join('; ');

  let probeOut;
  try {
    probeOut = await runProcess(cwd, 'ssh', ['-o', 'BatchMode=yes', '-o', 'ConnectTimeout=5', host, probeCmd], {
      seconds: 15,
      log: 'pi-probe.log',
      failOnErrorLine: false
    });
  } catch (e) {
    return { status: 'skipped', reason: `skipped-unreachable: SSH probe to '${host}' failed (${e.message.split('\n')[0]})` };
  }

  const lockAcquired = /LOCK=1/.test(probeOut.tail);
  const load1m = Number(probeOut.tail.match(/LOAD=([0-9.]+)/)?.[1]);
  const availMemMiB = Number(probeOut.tail.match(/AVAIL=(\d+)/)?.[1]);
  const arch = probeOut.tail.match(/ARCH=(\S+)/)?.[1] || 'unknown';

  const readiness = evaluatePiReadiness({ load1m, availMemMiB, lockAcquired, arch });
  if (!readiness.ready) {
    return { status: 'skipped', reason: readiness.reason, load1m, availMemMiB, arch };
  }

  // Create secure remote temp directory via mktemp -d, upload JAR, then recheck load/RAM/arch UNDER the execution lock!
  const mkRes = await runProcess(cwd, 'ssh', ['-o', 'BatchMode=yes', host, 'mktemp -d /tmp/pillowmc-rc-smoke.XXXXXX'], {
    seconds: 15, log: 'pi-mktemp.log', failOnErrorLine: false
  });
  const remoteDir = mkRes.tail.trim().split(/\r?\n/).pop();
  assert.ok(remoteDir && remoteDir.startsWith('/tmp/pillowmc-rc-smoke.'), `Unexpected remote mktemp dir: ${remoteDir}`);

  const minJava = ctx.minJava || 25;
  const script = [
    'set -euo pipefail',
    `WORKDIR=${JSON.stringify(remoteDir)}`,
    `MIN_JAVA=${minJava}`,
    'SRV_PID=""',
    'cleanup() { if [ -n "$SRV_PID" ] && kill -0 "$SRV_PID" 2>/dev/null; then kill -9 "$SRV_PID" 2>/dev/null || true; fi; rm -rf "$WORKDIR"; }',
    'trap cleanup EXIT',
    'exec 9>/tmp/pillowmc-rc-smoke.lock',
    'flock -n 9 || { echo "PI_SKIP=lock-held"; exit 0; }',
    'LOAD=$(awk \'{print $1}\' /proc/loadavg)',
    'AVAIL=$(free -m | awk \'/^Mem:/ {print $7}\')',
    'ARCH=$(uname -m)',
    'if [ "$ARCH" != "aarch64" ]; then echo "PI_SKIP=arch-$ARCH"; exit 0; fi',
    'if awk -v l="$LOAD" \'BEGIN { exit !(l > 1.25) }\'; then echo "PI_SKIP=load-$LOAD"; exit 0; fi',
    'if [ "$AVAIL" -lt 1200 ]; then echo "PI_SKIP=mem-$AVAIL"; exit 0; fi',
    'JAVA_BIN=""',
    'REMOTE_JAVA_MAJOR=0',
    'for cand in /opt/jdk*/bin/java /opt/jdk*/*/bin/java /home/*/jdk*/bin/java /usr/lib/jvm/*25*/bin/java /usr/lib/jvm/*/bin/java $(command -v java 2>/dev/null || true); do',
    '  if [ -x "$cand" ]; then',
    '    MJ=$("$cand" -version 2>&1 | sed -nE \'s/.*version "([0-9]+).*/\\1/p\' | head -n1)',
    '    if [ -n "$MJ" ] && [ "$MJ" -ge "$MIN_JAVA" ]; then JAVA_BIN="$cand"; REMOTE_JAVA_MAJOR="$MJ"; break; fi',
    '  fi',
    'done',
    'if [ -z "$JAVA_BIN" ]; then echo "PI_ERR=no-compatible-java"; exit 1; fi',
    'COMPACT_FLAG=""',
    'if [ "$REMOTE_JAVA_MAJOR" -ge 25 ]; then COMPACT_FLAG="-XX:+UseCompactObjectHeaders"; fi',
    'echo "PI_JAVA=$JAVA_BIN (major=$REMOTE_JAVA_MAJOR)"',
    'cd "$WORKDIR"',
    'echo "eula=true" > eula.txt',
    'cat <<\'EOF\' > server.properties',
    'server-ip=127.0.0.1',
    'server-port=0',
    'online-mode=false',
    'level-type=minecraft\\:flat',
    'generate-structures=false',
    'generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}]}',
    'allow-nether=false',
    'view-distance=4',
    'simulation-distance=4',
    'EOF',
    'printf "settings:\\n  allow-end: false\\n" > bukkit.yml',
    'mkfifo cmd_in',
    'timeout -k 10s 150s "$JAVA_BIN" -Xms256M -Xmx1024M $COMPACT_FLAG -jar pillowmc.jar --nogui < cmd_in > server.log 2>&1 &',
    'SRV_PID=$!',
    'exec 3>cmd_in',
    'DONE=0',
    'for i in $(seq 1 120); do',
    '  if grep -q "Done (" server.log 2>/dev/null; then',
    '    DONE=1',
    '    echo "pillow doctor" >&3',
    '    sleep 2',
    '    echo "stop" >&3',
    '    break',
    '  fi',
    '  kill -0 "$SRV_PID" 2>/dev/null || break',
    '  sleep 1',
    'done',
    'exec 3>&-',
    'set +e',
    'wait "$SRV_PID"',
    'SRV_EXIT=$?',
    'set -e',
    'ERR_COUNT=$(grep -Ec "\\[[^]]+/(ERROR|FATAL)\\]:|Exception in thread|AssertionError:|OutOfMemoryError" server.log || true)',
    'echo "PI_DONE=$DONE"',
    'echo "PI_EXIT=$SRV_EXIT"',
    'echo "PI_ERRORS=$ERR_COUNT"',
    'echo "PI_LOAD_LOCKED=$LOAD"',
    'echo "PI_AVAIL_LOCKED=$AVAIL"',
    'grep -E "\\[PillowMC\\] Ready on Java|Summary: .*warning\\(s\\)|Starting minecraft server version" server.log || true',
    'if [ "$ERR_COUNT" -gt 0 ]; then grep -E "\\[[^]]+/(ERROR|FATAL)\\]:|Exception in thread" server.log | head -n 20; fi'
  ].join('\n');
  const b64 = Buffer.from(script, 'utf8').toString('base64');

  try {
    await runProcess(cwd, 'scp', ['-o', 'BatchMode=yes', ctx.candidate.path, `${host}:${remoteDir}/pillowmc.jar`], {
      seconds: 120, log: 'pi-upload.log', failOnErrorLine: false
    });
    const res = await runProcess(cwd, 'ssh', ['-o', 'BatchMode=yes', host, `echo ${b64} | base64 -d | bash`], {
      seconds: 180, log: 'pi-exec.log', failOnErrorLine: false
    });
    const skipMatch = res.tail.match(/PI_SKIP=(\S+)/);
    if (skipMatch) {
      return { status: 'skipped', reason: `skipped-busy: ${skipMatch[1]}`, load1m, availMemMiB, arch };
    }
    const clean = STRIP_ANSI(res.tail);
    assert.ok(clean.includes('PI_DONE=1'), `Pi ARM64 server did not reach Done:\n${clean}`);
    assert.ok(clean.includes('PI_EXIT=0'), `Pi ARM64 server exited non-zero:\n${clean}`);
    assert.ok(clean.includes('PI_ERRORS=0'), `Pi ARM64 server logged errors:\n${clean}`);
    assert.ok(exactVersionRegex(ctx.version).test(clean), `Pi ARM64 exact version mismatch:\n${clean}`);
    assert.ok(clean.includes('[PillowMC] Ready on Java'), `Pi ARM64 missing Ready banner:\n${clean}`);
    assert.ok(/Summary:\s*\d+\s*warning\(s\)/.test(clean), `Pi ARM64 missing /pillow doctor summary:\n${clean}`);
    return { status: 'passed', load1m, availMemMiB, arch };
  } catch (err) {
    // Ensure remoteDir is cleaned up even if scp failed before bash trap ran.
    try {
      await runProcess(cwd, 'ssh', ['-o', 'BatchMode=yes', host, `rm -rf ${JSON.stringify(remoteDir)}`], {
        seconds: 15, log: 'pi-cleanup.log', failOnErrorLine: false
      });
    } catch {}
    throw err;
  }
}
