#!/usr/bin/env node
/**
 * PillowMC Multi-Version Release Validation & RC Gate Orchestrator.
 *
 * Usage:
 *   node scripts/release-validate.mjs --version=26.3 --profile=quick
 *   node scripts/release-validate.mjs --version=26.3 --profile=rc --channel=rc --tag=v26.3-rc1 --jobs=4
 *   node scripts/release-validate.mjs --version=26.3 --profile=soak --soak-seconds=3600
 *   node scripts/release-validate.mjs --version=26.4 --profile=rc --pi-smoke
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { copyFileSync, existsSync, readFileSync, writeFileSync } from 'node:fs';
import { arch, platform } from 'node:os';
import { basename, join, resolve } from 'node:path';
import {
  at,
  createRunDir,
  ensureDir,
  evaluatePromotionEligibility,
  jdkBin,
  resolveJdk,
  resolveVersionJars,
  runProcess,
  snapshotJar,
  validateReleaseChannelAndTag,
  verifyReleaseReport
} from './release/common.mjs';
import {
  extractBootstrapLibraries,
  gateCrashRecovery,
  gateKillSwitches,
  gatePiArm64Smoke,
  gateProductionBootstrap,
  gateSoak,
  gateWorldRoundTrip
} from './release/gates.mjs';

function parseArgs(argv) {
  const opts = {
    version: process.env.PILLOW_MC_VERSION || null,
    profile: 'quick',
    channel: null,
    tag: null,
    jobs: Number(process.env.PILLOW_TEST_JOBS || 4),
    soakSeconds: null,
    pillowJar: null,
    stockJar: null,
    buildToolsDir: null,
    regressionGroups: null,
    piSmoke: false,
    skipRegression: false,
    skipAudit: false,
    output: null
  };
  for (const arg of argv) {
    if (arg.startsWith('--version=')) opts.version = arg.slice('--version='.length);
    else if (arg.startsWith('--profile=')) opts.profile = arg.slice('--profile='.length);
    else if (arg.startsWith('--channel=')) opts.channel = arg.slice('--channel='.length);
    else if (arg.startsWith('--tag=')) opts.tag = arg.slice('--tag='.length);
    else if (arg.startsWith('--jobs=')) opts.jobs = Number(arg.slice('--jobs='.length));
    else if (arg.startsWith('--soak-seconds=')) opts.soakSeconds = Number(arg.slice('--soak-seconds='.length));
    else if (arg.startsWith('--pillow-jar=')) opts.pillowJar = arg.slice('--pillow-jar='.length);
    else if (arg.startsWith('--stock-jar=')) opts.stockJar = arg.slice('--stock-jar='.length);
    else if (arg.startsWith('--buildtools-dir=')) opts.buildToolsDir = arg.slice('--buildtools-dir='.length);
    else if (arg.startsWith('--regression-groups=')) opts.regressionGroups = arg.slice('--regression-groups='.length).split(',').filter(Boolean);
    else if (arg === '--pi-smoke') opts.piSmoke = true;
    else if (arg === '--skip-regression') opts.skipRegression = true;
    else if (arg === '--skip-audit') opts.skipAudit = true;
    else if (arg.startsWith('--output=')) opts.output = resolve(arg.slice('--output='.length));
    else throw new Error(`Unknown option: ${arg}`);
  }
  assert.ok(['quick', 'rc', 'soak'].includes(opts.profile), `Invalid --profile '${opts.profile}' (expected quick|rc|soak)`);
  assert.ok(Number.isInteger(opts.jobs) && opts.jobs >= 1 && opts.jobs <= 16, `Invalid --jobs '${opts.jobs}'`);
  if (opts.soakSeconds === null) opts.soakSeconds = opts.profile === 'soak' ? 300 : 45;
  assert.ok(Number.isFinite(opts.soakSeconds) && opts.soakSeconds >= 15, `Invalid --soak-seconds '${opts.soakSeconds}'`);
  return opts;
}

function gitMeta() {
  try {
    const commit = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: at(), encoding: 'utf8' }).trim();
    const shortCommit = execFileSync('git', ['rev-parse', '--short', 'HEAD'], { cwd: at(), encoding: 'utf8' }).trim();
    const dirty = execFileSync('git', ['status', '--porcelain'], { cwd: at(), encoding: 'utf8' }).trim().length > 0;
    return { commit, shortCommit, dirty };
  } catch {
    return { commit: 'unknown', shortCommit: 'unknown', dirty: true };
  }
}

function summarizeDetails(d) {
  if (!d || typeof d !== 'object') return 'ok';
  return Object.entries(d)
    .filter(([, v]) => typeof v !== 'object')
    .slice(0, 6)
    .map(([k, v]) => `${k}=${v}`)
    .join(', ') || 'ok';
}

function renderMarkdown(report) {
  const lines = [
    `# PillowMC ${report.version} Release Validation Report`,
    '',
    `- **Profile**: \`${report.profile}\`${report.channel ? ` | **Channel**: \`${report.channel}\` | **Tag**: \`${report.tag}\`` : ''}`,
    `- **Overall**: **${report.overall.toUpperCase()}** | **Promotion Eligible**: \`${report.promotionEligible}\`${report.promotionIneligibilityReasons?.length ? ` (${report.promotionIneligibilityReasons.join('; ')})` : ''}`,
    `- **Commit**: \`${report.git.shortCommit}\` (${report.git.dirty ? 'dirty working tree' : 'clean working tree'})`,
    `- **Host**: ${report.host.platform}/${report.host.arch} | Java ${report.host.javaVersion}`,
    `- **Candidate JAR SHA-256**: \`${report.artifacts.candidate.sha256}\``,
    report.artifacts.stock ? `- **Stock JAR SHA-256**: \`${report.artifacts.stock.sha256}\`` : '- **Stock JAR**: not used',
    `- **Timestamp (UTC)**: ${report.finishedAt}`,
    '',
    '| Gate | Status | Duration | Details |',
    '|---|---|---|---|'
  ];
  for (const g of report.gates) {
    const sec = (g.ms / 1000).toFixed(1) + 's';
    const detail = g.status === 'failed'
      ? (g.error || 'failed').split('\n')[0].slice(0, 140)
      : g.status === 'skipped'
        ? (g.reason || 'skipped')
        : summarizeDetails(g.details);
    lines.push(`| ${g.name} | **${g.status.toUpperCase()}** | ${sec} | ${detail} |`);
  }
  lines.push('');
  return lines.join('\n');
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const resolved = resolveVersionJars(opts.version, opts);
  const cfg = resolved.cfg;
  const desc = cfg.descriptor;

  if (opts.channel || opts.tag) {
    assert.ok(opts.channel && opts.tag, 'Both --channel and --tag must be provided together');
    validateReleaseChannelAndTag({ version: cfg.id, tag: opts.tag, channel: opts.channel });
  }

  const runDir = createRunDir(`validate-${cfg.id}-${opts.profile}-`);
  const snapDir = ensureDir(join(runDir, 'snapshots'));
  const jdkHome = resolveJdk(desc.java);
  const javaVerRes = await runProcess(runDir, jdkBin(jdkHome, 'java'), ['-version'], {
    seconds: 20, log: 'java-version.log', failOnErrorLine: false
  });
  const javaVersion = javaVerRes.tail.match(/version "([^"]+)"/)?.[1];
  const javaMajorMatch = javaVersion?.match(/^(\d+)/);
  assert.ok(javaVersion && javaMajorMatch, `Could not parse Java version from '${jdkBin(jdkHome, 'java')} -version': ${javaVerRes.tail}`);
  const javaMajor = Number(javaMajorMatch[1]);
  assert.ok(Number.isInteger(javaMajor) && javaMajor >= desc.java,
    `Resolved JDK major ${javaMajor} (${javaVersion}) is below required Java ${desc.java} for Minecraft ${cfg.id}`);

  // Immutable snapshots with double-hash check (protects against parallel agents rebuilding buildtools/).
  const candidate = snapshotJar(resolved.candidate, snapDir, 'pillow');
  const stock = resolved.stock ? snapshotJar(resolved.stock, snapDir, 'stock') : null;
  if (stock) {
    assert.notEqual(candidate.sha256, stock.sha256, 'Candidate and Stock JARs have identical SHA-256');
  }
  const unitCandidate = resolved.unitCandidate ? snapshotJar(resolved.unitCandidate, snapDir, 'pillow-unit') : null;
  const unitStock = resolved.unitStock ? snapshotJar(resolved.unitStock, snapDir, 'stock-unit') : null;

  console.log(`\n=== PillowMC Release Validation [${cfg.id}] profile=${opts.profile} ===`);
  console.log(`Run directory : ${runDir}`);
  console.log(`Candidate JAR : ${candidate.source} (${candidate.sha256.slice(0, 16)}...)`);
  if (stock) console.log(`Stock JAR     : ${stock.source} (${stock.sha256.slice(0, 16)}...)`);

  const pillowLibCp = await extractBootstrapLibraries(runDir, jdkHome, candidate.path, join(runDir, 'libs-pillow'));
  const stockLibCp = stock
    ? await extractBootstrapLibraries(runDir, jdkHome, stock.path, join(runDir, 'libs-stock'))
    : pillowLibCp;

  const ctx = {
    version: cfg.id,
    protocol: desc.protocolVersion || 777,
    minJava: desc.java || 25,
    javaMajor,
    jdkHome,
    runDir,
    candidate,
    stock,
    unitCandidate,
    unitStock,
    pillowLibCp,
    stockLibCp
  };

  const gates = [];
  const requiredGates = [];

  async function runGate(name, fn, { required = true } = {}) {
    if (required) requiredGates.push(name);
    const t0 = Date.now();
    console.log(`\n[GATE] ${name}`);
    try {
      const details = await fn();
      if (details && details.status === 'skipped') {
        const entry = { name, status: 'skipped', reason: details.reason, ms: Date.now() - t0, details };
        gates.push(entry);
        console.log(`[SKIP] ${name} (${entry.ms}ms): ${details.reason}`);
        return;
      }
      const entry = { name, status: 'passed', ms: Date.now() - t0, details: details || {} };
      gates.push(entry);
      console.log(`[PASS] ${name} (${entry.ms}ms) ${summarizeDetails(entry.details)}`);
    } catch (err) {
      const entry = { name, status: 'failed', ms: Date.now() - t0, error: err.stack || String(err) };
      gates.push(entry);
      console.error(`[FAIL] ${name} (${entry.ms}ms)\n${err.message}`);
    }
  }

  // 1. Static audit & JS unit tests
  await runGate('staticAudit', async () => {
    if (!opts.skipAudit) {
      await runProcess(at(), process.execPath, ['scripts/test.mjs', `--version=${cfg.id}`, '--audit'], {
        seconds: 60, log: join(runDir, 'static-test-audit.log'), failOnErrorLine: false
      });
      await runProcess(at(), process.execPath, ['scripts/audit-report.mjs', `--version=${cfg.id}`, '--check'], {
        seconds: 60, log: join(runDir, 'static-audit-report.log'), failOnErrorLine: false
      });
    }
    await runProcess(at(), process.execPath, [
      '--test', 'scripts/tests/harness.test.mjs', 'scripts/tests/versions.test.mjs', 'scripts/tests/release.test.mjs'
    ], { seconds: 60, log: join(runDir, 'static-js-tests.log'), failOnErrorLine: false });
    return { auditSkipped: opts.skipAudit };
  });

  // 2. Production bootstrap (cold + warm without harness vector flags)
  await runGate('productionBootstrap', () => gateProductionBootstrap(ctx));

  // 3. Profile-specific safety gates
  if (opts.profile === 'quick' || opts.profile === 'rc') {
    await runGate('killSwitches', () => gateKillSwitches(ctx));
    await runGate('worldRoundTrip', () => gateWorldRoundTrip(ctx));
    await runGate('crashRecovery', () => gateCrashRecovery(ctx));
  }

  // 4. Full regression matrix via subprocess, validated against an independent expected plan + structured report.json!
  //    (Java 21 versions such as 1.21.11 use Spigot-remapped runtime JARs; their RC gate runs all cross-OS safety gates + soak.)
  const supportsRegressionSuite = (desc.java || 25) >= 25;
  const activeRegressionGroups = opts.regressionGroups || ['unit', 'server', 'parity', 'flight'];
  if (opts.profile === 'rc' && supportsRegressionSuite && !opts.skipRegression) {
    await runGate('regressionSuite', async () => {
      const groups = activeRegressionGroups;
      // Derive independent expected case list from `scripts/test.mjs --list`.
      const listRes = await runProcess(at(), process.execPath, [
        'scripts/test.mjs', `--version=${cfg.id}`, ...(opts.skipAudit ? ['--skip-audit'] : []), '--list'
      ], { seconds: 30, log: join(runDir, 'regression-list.log'), failOnErrorLine: false });
      const groupSet = new Set(groups);
      const skipSet = new Set(cfg.skipVerifiers || []);
      const expectedCases = [];
      for (const line of listRes.tail.trim().split(/\r?\n/)) {
        const m = line.match(/^(\S+)\s+(\S+)$/);
        if (m && groupSet.has(m[1]) && !skipSet.has(m[2])) expectedCases.push(m[2]);
      }
      assert.ok(expectedCases.length >= 4, `Unexpectedly small independent expected plan (${expectedCases.length})`);

      const testArgs = ['scripts/test.mjs', `--version=${cfg.id}`, `--jobs=${opts.jobs}`];
      if (opts.skipAudit) testArgs.push('--skip-audit');
      testArgs.push(...groups);
      const env = {
        PILLOW_JAR: candidate.path,
        ...(stock ? { SPIGOT_JAR: stock.path } : {}),
        ...(unitCandidate ? { PILLOW_UNIT_JAR: unitCandidate.path } : {}),
        ...(unitStock ? { SPIGOT_UNIT_JAR: unitStock.path } : {}),
        ...(jdkHome ? { PILLOW_TEST_JDK: jdkHome } : {})
      };
      const res = await runProcess(at(), process.execPath, testArgs, {
        seconds: 2400,
        log: join(runDir, 'regression-suite.log'),
        env,
        failOnErrorLine: false
      });
      const reportPathMatch = res.tail.match(/^Report (.+report\.json)$/m);
      assert.ok(reportPathMatch && existsSync(reportPathMatch[1].trim()),
        `Regression suite did not produce structured report.json:\n${res.tail.slice(-1000)}`);
      const subReport = JSON.parse(readFileSync(reportPathMatch[1].trim(), 'utf8'));
      assert.equal(subReport.sha256, candidate.sha256, 'Regression report candidate SHA mismatch');
      if (groupSet.has('parity')) {
        assert.ok(stock && subReport.stock?.sha256 === stock.sha256, 'Parity regression report missing or mismatched Stock SHA');
      }
      const byName = new Map(subReport.results.map(r => [r.name, r]));
      assert.equal(byName.get('Compile')?.status, 'passed', 'Regression Compile step did not pass');
      const failed = subReport.results.filter(r => r.status === 'failed');
      assert.equal(failed.length, 0, `Regression suite had ${failed.length} failures: ${failed.map(f => f.name).join(', ')}`);
      const missingOrNotPassed = expectedCases.filter(name => byName.get(name)?.status !== 'passed');
      assert.equal(missingOrNotPassed.length, 0,
        `Independent expected cases did not pass: ${missingOrNotPassed.join(', ')}`);
      const passed = subReport.results.filter(r => r.status === 'passed');
      const skipped = subReport.results.filter(r => r.status === 'skipped');
      return { groups: groups.join(','), passed: passed.length, failed: 0, skipped: skipped.length, expected: expectedCases.length };
    });
  }

  // 5. Paranoid-Netty live soak
  if (opts.profile === 'rc' || opts.profile === 'soak') {
    await runGate('soak', () => gateSoak(ctx, { durationSeconds: opts.soakSeconds }));
  }

  // 6. Supplemental gentle Pi ARM64 smoke
  if (opts.piSmoke) {
    await runGate('piArm64Smoke', () => gatePiArm64Smoke(ctx), { required: false });
  }

  const anyFailed = gates.some(g => g.status === 'failed');
  const elig = evaluatePromotionEligibility({
    channel: opts.channel,
    profile: opts.profile,
    skipAudit: opts.skipAudit,
    skipRegression: opts.skipRegression,
    regressionGroups: activeRegressionGroups,
    soakSeconds: opts.soakSeconds,
    platformName: platform(),
    minJava: desc.java || 25
  });
  const git = gitMeta();
  const promotionIneligibilityReasons = [...elig.reasons];
  if (git.dirty && opts.channel) promotionIneligibilityReasons.push('dirty git working tree');
  const promotionEligible = !anyFailed && promotionIneligibilityReasons.length === 0;

  const report = {
    schemaVersion: 1,
    version: cfg.id,
    profile: opts.profile,
    channel: opts.channel,
    tag: opts.tag,
    overall: anyFailed ? 'failed' : 'passed',
    promotionEligible,
    promotionIneligibilityReasons,
    finishedAt: new Date().toISOString(),
    git,
    host: { platform: platform(), arch: arch(), javaVersion, javaMajor },
    artifacts: {
      candidate: { sha256: candidate.sha256, bytes: candidate.bytes, source: candidate.source },
      stock: stock ? { sha256: stock.sha256, bytes: stock.bytes, source: stock.source } : null
    },
    gates
  };

  const validation = verifyReleaseReport(report, {
    requiredGates,
    expectedVersion: cfg.id,
    expectedCandidateSha: candidate.sha256,
    expectedStockSha: stock?.sha256 || null
  });
  if (!validation.ok) {
    report.overall = 'failed';
    report.promotionEligible = false;
    report.validationErrors = validation.errors;
  }

  const outDir = opts.output ? ensureDir(opts.output) : runDir;
  const jsonPath = join(outDir, 'release-validation-report.json');
  const mdPath = join(outDir, 'RELEASE_VALIDATION.md');
  writeFileSync(jsonPath, JSON.stringify(report, null, 2) + '\n', 'utf8');
  writeFileSync(mdPath, renderMarkdown(report), 'utf8');

  // Copy key per-gate diagnostic logs into output/logs when --output is specified (L2 CI diagnostics).
  if (opts.output) {
    const logsOut = ensureDir(join(outDir, 'logs'));
    for (const file of ['static-test-audit.log', 'static-audit-report.log', 'static-js-tests.log', 'regression-suite.log']) {
      const p = join(runDir, file);
      if (existsSync(p)) copyFileSync(p, join(logsOut, basename(p)));
    }
    for (const rel of [
      ['gate-production-bootstrap', 'boot-cold.log'],
      ['gate-production-bootstrap', 'boot-warm.log'],
      ['gate-kill-switches', 'conservative', 'conservative-boot1.log'],
      ['gate-kill-switches', 'conservative', 'conservative-boot2-override.log'],
      ['gate-kill-switches', 'low-heap-512m', 'low-heap-512m.log'],
      ['gate-world-roundtrip', 'compile-roundtrip.log'],
      ['gate-world-roundtrip', '1-stock-seed', '1-stock-seed.log'],
      ['gate-world-roundtrip', '2-pillow-mutate', '2-pillow-mutate.log'],
      ['gate-world-roundtrip', '3-stock-rollback', '3-stock-rollback.log'],
      ['gate-crash-recovery', 'compile-scanner.log'],
      ['gate-crash-recovery', 'pre-reboot-scan.log'],
      ['gate-crash-recovery', '1-pillow-crash', 'crash-run.log'],
      ['gate-crash-recovery', '2-pillow-reboot', '2-pillow-reboot.log'],
      ['gate-crash-recovery', '3-stock-reboot', '3-stock-reboot.log'],
      ['gate-soak', 'soak.log']
    ]) {
      const p = join(runDir, ...rel);
      if (existsSync(p)) copyFileSync(p, join(logsOut, rel.join('__')));
    }
  }

  console.log(`\n=== Validation ${report.overall.toUpperCase()} (promotionEligible=${report.promotionEligible}) ===`);
  console.log(`JSON report : ${jsonPath}`);
  console.log(`Markdown    : ${mdPath}`);
  if (!validation.ok) {
    console.error('Validation errors:\n  - ' + validation.errors.join('\n  - '));
    process.exitCode = 1;
  }
}

main().catch(err => {
  console.error(err.stack || String(err));
  process.exitCode = 1;
});
