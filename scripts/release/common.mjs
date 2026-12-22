import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  appendFileSync,
  copyFileSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  statSync,
  writeFileSync
} from 'node:fs';
import { createInterface } from 'node:readline';
import { basename, dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { getVersionConfig } from '../versions.mjs';

// Stock logs this too, with the same terrain: a deep dark sculk patch can reach a chunk two away,
// depending on the order its neighbours were decorated in.
export const STOCK_SCULK_WARNING = /ERROR\]: Detected unsafe terrain read during worldgen: .*minecraft:sculk_patch_deep_dark\]$/;

export const root = fileURLToPath(new URL('../../', import.meta.url));
export const at = (...parts) => resolve(root, ...parts);
export const windows = process.platform === 'win32';

export function ensureDir(path) {
  mkdirSync(path, { recursive: true });
  return path;
}

export function sha256File(path) {
  return createHash('sha256').update(readFileSync(path)).digest('hex');
}

export function resolveJdk(javaVersion) {
  if (process.env.PILLOW_TEST_JDK) return resolve(process.env.PILLOW_TEST_JDK);
  for (const dirName of ['.tools/jdk' + javaVersion, '.tools/jdk25', '.tools/jdk21']) {
    const base = at(dirName);
    if (!existsSync(base)) continue;
    const entries = readdirSync(base, { withFileTypes: true }).filter(e => e.isDirectory());
    if (entries.length) return join(base, entries[0].name);
  }
  return process.env.JAVA_HOME || '';
}

export function jdkBin(jdkHome, tool) {
  return jdkHome ? join(jdkHome, 'bin', tool + (windows ? '.exe' : '')) : tool;
}

/**
 * Resolve candidate (PillowMC) and stock Spigot JAR paths for a target version.
 * Honors explicit CLI/env overrides first, then checks `.tools/buildtools-<ver>` and `buildtools/`.
 */
export function resolveVersionJars(versionId, overrides = {}) {
  const cfg = getVersionConfig(versionId);
  const desc = cfg.descriptor;

  const btCandidates = [];
  if (overrides.buildToolsDir) btCandidates.push(resolve(overrides.buildToolsDir));
  const versionSpecificBt = at('.tools', 'buildtools-' + cfg.id);
  if (existsSync(versionSpecificBt)) btCandidates.push(versionSpecificBt);
  if (cfg.id === '26.3' || !existsSync(versionSpecificBt)) btCandidates.push(at('buildtools'));

  const findFirst = paths => paths.find(p => p && existsSync(p)) || null;

  const candidate = overrides.pillowJar
    ? resolve(overrides.pillowJar)
    : process.env.PILLOW_JAR
      ? resolve(process.env.PILLOW_JAR)
      : findFirst(btCandidates.map(bt => join(bt, 'Spigot', 'Spigot-Server', 'target', desc.bootstrapJar)));

  const stockNames = [desc.stockJar, `spigot-${cfg.id}-stock.jar`, `spigot-${cfg.id}.jar`];
  const stock = overrides.stockJar
    ? resolve(overrides.stockJar)
    : process.env.SPIGOT_JAR
      ? resolve(process.env.SPIGOT_JAR)
      : findFirst(btCandidates.flatMap(bt => stockNames.map(n => join(bt, n))));

  const unitCandidate = overrides.pillowUnitJar
    ? resolve(overrides.pillowUnitJar)
    : process.env.PILLOW_UNIT_JAR
      ? resolve(process.env.PILLOW_UNIT_JAR)
      : null;

  const unitStock = overrides.stockUnitJar
    ? resolve(overrides.stockUnitJar)
    : process.env.SPIGOT_UNIT_JAR
      ? resolve(process.env.SPIGOT_UNIT_JAR)
      : null;

  return { cfg, candidate, stock, unitCandidate, unitStock };
}

/**
 * Snapshot a JAR immutably into `destDir` with before/after hash verification so concurrent
 * agents rebuilding `buildtools/` can never cause a torn copy or silent binary swap.
 */
export function snapshotJar(srcPath, destDir, label) {
  assert.ok(srcPath && existsSync(srcPath), `Missing ${label} JAR: ${srcPath}`);
  const stat = statSync(srcPath);
  assert.ok(stat.isFile() && stat.size > 1024 * 1024, `${label} JAR looks invalid or truncated (${stat.size} bytes): ${srcPath}`);

  const hashBefore = sha256File(srcPath);
  ensureDir(destDir);
  const destPath = join(destDir, `${label}-${basename(srcPath)}`);
  copyFileSync(srcPath, destPath);
  const hashAfterSrc = sha256File(srcPath);
  const hashCopied = sha256File(destPath);

  assert.equal(hashBefore, hashAfterSrc, `Source ${label} JAR changed mid-copy (concurrent build detected): ${srcPath}`);
  assert.equal(hashBefore, hashCopied, `Copied ${label} JAR hash mismatch: ${destPath}`);

  return { source: srcPath, path: destPath, sha256: hashCopied, bytes: statSync(destPath).size };
}

/**
 * Bounded streaming process runner.
 *
 * - Streams all output to a log file on disk while keeping only a bounded tail in memory.
 * - Resolves relative OR absolute `log` paths cleanly (`resolve(cwd, log)`).
 * - Scans ERROR/FATAL severity across ALL thread names (main, Server thread, Netty, async I/O, workers).
 * - Enforces a strict expected-crash state machine:
 *   only succeeds on intentional crash if the child was still alive when `armAndCrash` ran,
 *   `child.kill('SIGKILL')` returned true, no fatal log occurred beforehand, and the process
 *   terminated non-zero / with SIGKILL.
 */
export function runProcess(cwd, cmd, args, options = {}) {
  const {
    seconds = 180,
    log = 'output.log',
    env = {},
    line,
    close,
    tailBytes = 64 * 1024,
    failOnErrorLine = true,
    allowExpectedCrash = false,
    extraFatalPatterns = []
  } = options;

  ensureDir(cwd);
  const logPath = resolve(cwd, log);
  ensureDir(dirname(logPath));
  appendFileSync(logPath, JSON.stringify([cmd, ...args]) + '\n');

  return new Promise((resolvePromise, rejectPromise) => {
    const child = spawn(cmd, args, {
      cwd,
      windowsHide: true,
      detached: !windows,
      env: { ...process.env, ...env }
    });
    let failure = null;
    let tail = '';
    let crashArmed = false;
    let crashKillDelivered = false;
    let closed = false;
    let lineCount = 0;

    const appendTail = chunk => {
      tail += chunk;
      if (tail.length > tailBytes) tail = tail.slice(-tailBytes);
    };

    const killProcessTree = () => {
      if (!child.pid) return false;
      if (windows) {
        try {
          const res = spawnSync('taskkill.exe', ['/T', '/F', '/PID', String(child.pid)], {
            windowsHide: true,
            stdio: 'ignore',
            timeout: 15000
          });
          if (res.status === 0) return true;
        } catch {}
        try { return child.kill('SIGKILL'); } catch { return false; }
      }
      // On POSIX, child runs in its own process group (detached: true), so -pid atomically
      // terminates both the PillowMC launcher wrapper and any re-launched child JVM.
      try {
        process.kill(-child.pid, 'SIGKILL');
        return true;
      } catch (err) {
        if (err && err.code === 'ESRCH') return false;
        try { return child.kill('SIGKILL'); } catch { return false; }
      }
    };

    const fail = err => {
      if (failure) return;
      failure = err instanceof Error ? err : new Error(String(err));
      killProcessTree();
    };

    const armAndCrash = reason => {
      assert.ok(allowExpectedCrash, 'armAndCrash called without allowExpectedCrash=true');
      if (crashArmed || failure) return false;
      if (closed || child.exitCode !== null || child.signalCode !== null) {
        fail(new Error(`Process already exited before intentional crash (${reason})`));
        return false;
      }
      appendFileSync(logPath, `[RELEASE_GATE] Intentional SIGKILL requested: ${reason}\n`);
      const killed = killProcessTree();
      if (!killed) {
        fail(new Error(`killProcessTree('SIGKILL') returned false (${reason})`));
        return false;
      }
      crashArmed = true;
      crashKillDelivered = true;
      return true;
    };

    const send = text => {
      if (!closed && !child.killed && child.stdin && !child.stdin.destroyed) {
        child.stdin.write(text + '\n');
      }
    };

    const timer = setTimeout(() => {
      fail(new Error(`Timed out after ${seconds}s (${basename(cmd)})`));
    }, seconds * 1000);

    // Match ERROR/FATAL across ALL threads (Server thread, Worker-Main, IO-Worker, Netty, etc.).
    const fatalErrorRegex = /\[[^\]]+\/(?:ERROR|FATAL)\]:|Exception in thread|AssertionError:|OutOfMemoryError|LEAK:\s*ByteBuf/;
    const benignRegex = /Invalid registry value type detected for PerfOS|A terminally deprecated method|A restricted method|Unable to find spawn biome|Failed to load eula\.txt/i;

    const handleLine = text => {
      const stockWarning = STOCK_SCULK_WARNING.test(text);
      lineCount++;
      appendFileSync(logPath, text + '\n');
      appendTail(text + '\n');
      if (failOnErrorLine && !stockWarning && !benignRegex.test(text)) {
        const hitExtra = extraFatalPatterns.some(rx => rx.test(text));
        if (hitExtra || fatalErrorRegex.test(text) || /generated an exception|Could not load 'plugins|Error occurred while enabling/.test(text)) {
          fail(new Error(`Fatal server log line: ${text}`));
        }
      }
      if (!failure && !crashKillDelivered && line) {
        try {
          line(text, { send, fail, armAndCrash, pid: child.pid });
        } catch (e) {
          fail(e);
        }
      }
    };

    for (const stream of [child.stdout, child.stderr]) {
      createInterface({ input: stream }).on('line', handleLine);
    }

    child.on('error', err => fail(err));
    child.on('close', (code, signal) => {
      closed = true;
      clearTimeout(timer);
      try { close?.(); } catch {}
      if (failure) {
        rejectPromise(new Error(`${failure.message}\nLog: ${logPath}\n${tail.slice(-1500)}`));
        return;
      }
      if (crashArmed) {
        if (!crashKillDelivered) {
          rejectPromise(new Error(`Intentional crash was armed without confirmed kill delivery\nLog: ${logPath}`));
          return;
        }
        if (code === 0 && !signal) {
          rejectPromise(new Error(`Expected intentional crash kill, but process exited cleanly with 0\nLog: ${logPath}`));
          return;
        }
        if (!windows && signal !== 'SIGKILL') {
          rejectPromise(new Error(`Expected SIGKILL on POSIX, got signal=${signal} code=${code}\nLog: ${logPath}`));
          return;
        }
        resolvePromise({ code, signal, crashedAsExpected: true, logPath, tail, lineCount });
        return;
      }
      if (code !== 0) {
        rejectPromise(new Error(`Process exited with code ${code} (signal=${signal || 'none'})\nLog: ${logPath}\n${tail.slice(-1500)}`));
        return;
      }
      resolvePromise({ code, signal, crashedAsExpected: false, logPath, tail, lineCount });
    });
  });
}

export function writeServerFiles(cwd, { properties = {}, flat = false, allowNether = false, pillowYml = null } = {}) {
  ensureDir(cwd);
  writeFileSync(join(cwd, 'eula.txt'), 'eula=true\n');
  const config = {
    'server-ip': '127.0.0.1',
    'server-port': 0,
    'online-mode': false,
    'white-list': false,
    'enforce-secure-profile': false,
    'network-compression-threshold': -1,
    'view-distance': 6,
    'simulation-distance': 6,
    'level-seed': '114862964781274189',
    'sync-chunk-writes': false,
    'allow-nether': allowNether,
    'difficulty': 'peaceful',
    'allow-flight': true,
    ...(flat ? {
      'level-type': 'minecraft:flat',
      'generate-structures': false,
      'generator-settings': JSON.stringify({
        biome: 'minecraft:plains',
        layers: [
          { block: 'minecraft:bedrock', height: 1 },
          { block: 'minecraft:dirt', height: 2 },
          { block: 'minecraft:grass_block', height: 1 }
        ]
      })
    } : {}),
    ...properties
  };
  writeFileSync(join(cwd, 'server.properties'), Object.entries(config).map(([k, v]) => `${k}=${v}\n`).join(''));
  writeFileSync(join(cwd, 'bukkit.yml'), 'settings:\n  allow-end: false\n  connection-throttle: -1\n');
  writeFileSync(join(cwd, 'spigot.yml'), 'settings:\n  restart-on-crash: false\n');
  if (pillowYml !== null) {
    writeFileSync(join(cwd, 'pillow.yml'), pillowYml, 'utf8');
  }
}

/**
 * Validate release tag and channel policy cleanly.
 */
export function validateReleaseChannelAndTag({ version, tag, channel }) {
  const allowedChannels = new Set(['beta', 'rc', 'stable']);
  if (!allowedChannels.has(channel)) {
    throw new Error(`Invalid release channel '${channel}'. Expected one of: beta, rc, stable`);
  }
  const escapedVer = version.replaceAll('.', '\\.');
  const patterns = {
    beta: new RegExp(`^v${escapedVer}-(b\\d+|beta\\d*|alpha\\d*|dev\\d*)$`),
    rc: new RegExp(`^v${escapedVer}-rc\\d+$`),
    stable: new RegExp(`^v${escapedVer}(\\.\\d+)?$`)
  };
  if (!patterns[channel].test(tag)) {
    throw new Error(`Tag '${tag}' does not match channel '${channel}' for Minecraft ${version} (expected ${patterns[channel]})`);
  }
  return {
    version,
    tag,
    channel,
    isPrerelease: channel !== 'stable'
  };
}

/**
 * Determine whether a validation run qualifies for promotion in a given release channel.
 * Reduced/diagnostic runs (`--skip-audit`, `--skip-regression`, `quick` on rc/stable) are never promotion-eligible.
 */
export function evaluatePromotionEligibility({
  channel,
  profile,
  skipAudit = false,
  skipRegression = false,
  regressionGroups = null,
  soakSeconds = 0,
  platformName = process.platform,
  minJava = 25
}) {
  if (!channel) return { eligible: false, reasons: ['diagnostic run (no --channel specified)'] };
  const reasons = [];
  if (skipAudit) reasons.push('static audit was skipped (--skip-audit)');
  if (channel === 'beta') {
    if (!['quick', 'rc'].includes(profile)) reasons.push(`beta requires quick or rc profile (got ${profile})`);
  } else if (channel === 'rc') {
    if (profile !== 'rc') reasons.push(`rc requires profile=rc (got ${profile})`);
    const requiresRegression = minJava >= 25;
    if (requiresRegression && skipRegression) reasons.push('rc cannot skip regressionSuite (--skip-regression)');
    if (requiresRegression && Array.isArray(regressionGroups)) {
      const gSet = new Set(regressionGroups);
      const reqGroups = platformName === 'win32' ? ['unit', 'server', 'parity', 'flight'] : ['unit', 'flight'];
      const missing = reqGroups.filter(g => !gSet.has(g));
      if (missing.length > 0) {
        reasons.push(`rc on ${platformName} missing required regression groups: ${missing.join(', ')}`);
      }
    }
    if (soakSeconds < 45) reasons.push(`rc requires soakSeconds >= 45 (got ${soakSeconds})`);
  } else if (channel === 'stable') {
    reasons.push('stable releases must be promoted from an already-approved RC via promote-stable.yml (never freshly built)');
  } else {
    reasons.push(`unknown channel '${channel}'`);
  }
  return { eligible: reasons.length === 0, reasons };
}

/**
 * Detect runaway linear memory growth over post-warmup samples (MiB vs seconds).
 * Fails closed when fewer than `minSamples` are collected so missing telemetry cannot masquerade as healthy.
 */
export function analyzeMemoryTrend(samples, { minSamples = 4, maxSlopeMiBPerMin = 15, maxNetGrowthMiB = 96, maxPeakMiB = Infinity } = {}) {
  if (!Array.isArray(samples) || samples.length < minSamples) {
    return {
      ok: false,
      leaked: false,
      missingTelemetry: true,
      slopeMiBPerMin: null,
      deltaMiB: null,
      peakMiB: null,
      sampleCount: samples ? samples.length : 0
    };
  }
  const post = samples.slice(1);
  const n = post.length;
  const t0 = post[0].tSec;
  let sumX = 0, sumY = 0, sumXX = 0, sumXY = 0;
  let peakMiB = 0;
  for (const s of post) {
    const x = (s.tSec - t0) / 60;
    const y = s.usedMiB;
    if (y > peakMiB) peakMiB = y;
    sumX += x;
    sumY += y;
    sumXX += x * x;
    sumXY += x * y;
  }
  const denom = n * sumXX - sumX * sumX;
  const slopeMiBPerMin = denom > 1e-9 ? (n * sumXY - sumX * sumY) / denom : 0;
  const deltaMiB = post[n - 1].usedMiB - post[0].usedMiB;
  const leaked = (slopeMiBPerMin > maxSlopeMiBPerMin && deltaMiB > maxNetGrowthMiB) || peakMiB > maxPeakMiB;
  return {
    ok: !leaked,
    leaked,
    missingTelemetry: false,
    slopeMiBPerMin: Number(slopeMiBPerMin.toFixed(2)),
    deltaMiB: Number(deltaMiB.toFixed(2)),
    peakMiB: Number(peakMiB.toFixed(2)),
    sampleCount: post.length
  };
}

/**
 * Fail-closed validation of a finished release report before allowing RC/Stable promotion.
 */
export function verifyReleaseReport(report, expectations = {}) {
  const {
    requiredGates = [],
    expectedVersion = null,
    expectedCandidateSha = null,
    expectedStockSha = null,
    expectedCommit = null,
    expectedPlatform = null,
    expectedArch = null,
    expectedJavaMajor = null,
    expectedChannel = null,
    expectedTag = null,
    expectedProfile = null,
    requireCleanGit = false,
    requireAuditNotSkipped = false,
    requirePromotionEligible = false,
    minSoakSeconds = null
  } = expectations;

  const errors = [];
  if (!report || typeof report !== 'object') return { ok: false, errors: ['Report is missing or not an object'] };
  if (report.schemaVersion !== 1) errors.push(`Unsupported report schemaVersion: ${report.schemaVersion}`);
  if (expectedVersion && report.version !== expectedVersion) {
    errors.push(`Report version mismatch: expected ${expectedVersion}, got ${report.version}`);
  }
  if (expectedChannel && report.channel !== expectedChannel) {
    errors.push(`Report channel mismatch: expected ${expectedChannel}, got ${report.channel}`);
  }
  if (expectedTag && report.tag !== expectedTag) {
    errors.push(`Report tag mismatch: expected ${expectedTag}, got ${report.tag}`);
  }
  if (expectedProfile && report.profile !== expectedProfile) {
    errors.push(`Report profile mismatch: expected ${expectedProfile}, got ${report.profile}`);
  }
  if (expectedCommit && report.git?.commit !== expectedCommit) {
    errors.push(`Report commit mismatch: expected ${expectedCommit}, got ${report.git?.commit}`);
  }
  if (requireCleanGit && report.git?.dirty !== false) {
    errors.push(`Report git working tree was dirty (dirty=${report.git?.dirty})`);
  }
  if (expectedPlatform && report.host?.platform !== expectedPlatform) {
    errors.push(`Report platform mismatch: expected ${expectedPlatform}, got ${report.host?.platform}`);
  }
  if (expectedArch && report.host?.arch !== expectedArch) {
    errors.push(`Report arch mismatch: expected ${expectedArch}, got ${report.host?.arch}`);
  }
  if (expectedJavaMajor !== null) {
    const actualJavaMajor = report.host?.javaMajor;
    if (typeof actualJavaMajor !== 'number' || !Number.isFinite(actualJavaMajor) || actualJavaMajor < Number(expectedJavaMajor)) {
      errors.push(`Report Java major ${actualJavaMajor} missing, non-numeric, or below expected ${expectedJavaMajor}`);
    }
  }
  if (!report.artifacts?.candidate?.sha256 || !/^[0-9a-f]{64}$/.test(report.artifacts.candidate.sha256)) {
    errors.push('Missing or invalid candidate SHA-256');
  }
  if (expectedCandidateSha && report.artifacts?.candidate?.sha256 !== expectedCandidateSha) {
    errors.push(`Candidate SHA-256 mismatch: expected ${expectedCandidateSha}, got ${report.artifacts?.candidate?.sha256}`);
  }
  if (expectedStockSha && report.artifacts?.stock?.sha256 !== expectedStockSha) {
    errors.push(`Stock SHA-256 mismatch: expected ${expectedStockSha}, got ${report.artifacts?.stock?.sha256}`);
  }
  if (requirePromotionEligible && report.promotionEligible !== true) {
    errors.push(`Report is not promotion-eligible (${(report.promotionIneligibilityReasons || []).join('; ') || 'diagnostic-only'})`);
  }
  if (!Array.isArray(report.gates) || report.gates.length === 0) {
    errors.push('Report contains no executed gates');
  } else {
    const seen = new Map();
    for (const g of report.gates) {
      if (seen.has(g.name)) errors.push(`Duplicate gate entry: ${g.name}`);
      seen.set(g.name, g);
      if (g.status === 'failed') errors.push(`Gate failed: ${g.name} (${g.error || 'unknown'})`);
      if (g.status === 'skipped' && !g.reason) errors.push(`Skipped gate missing reason: ${g.name}`);
    }
    for (const req of requiredGates) {
      const g = seen.get(req);
      if (!g) errors.push(`Missing required gate: ${req}`);
      else if (g.status !== 'passed') errors.push(`Required gate did not pass: ${req} (status=${g.status})`);
    }
    if (requireAuditNotSkipped) {
      const sa = seen.get('staticAudit');
      if (!sa || sa.status !== 'passed' || sa.details?.auditSkipped !== false) {
        errors.push('staticAudit must pass with auditSkipped=false');
      }
    }
    if (minSoakSeconds !== null) {
      const sk = seen.get('soak');
      const dur = sk?.details?.elapsedSeconds;
      if (!sk || sk.status !== 'passed' || typeof dur !== 'number' || !Number.isFinite(dur) || dur < minSoakSeconds) {
        errors.push(`soak gate did not meet strict minimum duration ${minSoakSeconds}s (got ${dur}s)`);
      }
    }
  }
  if (report.overall !== 'passed') {
    errors.push(`Report overall status is '${report.overall}' instead of 'passed'`);
  }
  return { ok: errors.length === 0, errors };
}

/**
 * Evaluate Raspberry Pi remote telemetry against gentle-etiquette thresholds so we never
 * contend with another agent running low-tier device optimization work.
 */
export function evaluatePiReadiness({ load1m, availMemMiB, lockAcquired, arch = 'aarch64' }, { maxLoad1m = 1.25, minAvailMemMiB = 1200 } = {}) {
  if (!lockAcquired) return { ready: false, reason: 'skipped-busy: remote validation lock held by another run' };
  if (arch !== 'aarch64' && arch !== 'arm64') {
    return { ready: false, reason: `skipped-unsupported-arch: expected aarch64, got ${arch}` };
  }
  if (!Number.isFinite(load1m) || load1m > maxLoad1m) {
    return { ready: false, reason: `skipped-busy: Pi 1m load ${load1m} exceeds gentle limit ${maxLoad1m}` };
  }
  if (!Number.isFinite(availMemMiB) || availMemMiB < minAvailMemMiB) {
    return { ready: false, reason: `skipped-busy: Pi available RAM ${availMemMiB} MiB below ${minAvailMemMiB} MiB` };
  }
  return { ready: true, reason: 'ok' };
}

export function createRunDir(prefix = 'rc-validate-') {
  return mkdtempSync(join(ensureDir(at('.tools', 'release-runs')), prefix));
}
