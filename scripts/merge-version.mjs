#!/usr/bin/env node
/**
 * PillowMC 3-way version porting helper.
 *
 * Performs a 3-way git merge-file port of an existing PillowMC version's patched
 * sources (API, Spigot-Server, Vanilla, common, sharedGroups, version-specific)
 * onto a freshly built stock BuildTools checkout tagged `stock-base`.
 *
 * Usage:
 *   node scripts/merge-version.mjs --from=26.2 --from-bt=.tools/buildtools-26.2 --to-bt=.tools/buildtools-26.1.2 [--dry-run]
 */
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import { execFileSync } from 'node:child_process';
import { getVersionConfig } from './versions.mjs';

function parseArgs(argv) {
  const out = { dryRun: false };
  for (const a of argv) {
    if (a === '--dry-run') out.dryRun = true;
    else if (a.startsWith('--from=')) out.from = a.slice('--from='.length);
    else if (a.startsWith('--from-bt=')) out.fromBt = path.resolve(a.slice('--from-bt='.length));
    else if (a.startsWith('--to-bt=')) out.toBt = path.resolve(a.slice('--to-bt='.length));
  }
  if (!out.from || !out.fromBt || !out.toBt) {
    console.error('Usage: node scripts/merge-version.mjs --from=<ver> --from-bt=<dir> --to-bt=<dir> [--dry-run]');
    process.exit(1);
  }
  return out;
}

const args = parseArgs(process.argv.slice(2));
const cfg = getVersionConfig(args.from);
const srcDecompile = fs.readdirSync(path.join(args.fromBt, 'work')).find(d => d.startsWith('decompile-'));
const dstDecompile = fs.readdirSync(path.join(args.toBt, 'work')).find(d => d.startsWith('decompile-'));
if (!srcDecompile || !dstDecompile) {
  throw new Error(`Missing work/decompile-* in source (${srcDecompile}) or target (${dstDecompile})`);
}

if (!args.dryRun) {
  for (const repo of ['Spigot/Spigot-API', 'Spigot/Spigot-Server']) {
    const repoDir = path.join(args.toBt, repo);
    execFileSync('git', ['-C', repoDir, 'reset', '--hard', 'stock-base'], { stdio: 'pipe' });
    execFileSync('git', ['-C', repoDir, 'clean', '-fd'], { stdio: 'pipe' });
  }
}

const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pillow-merge-'));
const gitShow = (repo, revPath) =>
  execFileSync('git', ['-C', repo, 'show', revPath], { maxBuffer: 25 * 1024 * 1024 })
    .toString('utf8').replace(/\r\n/g, '\n');

const listPatches = dir => (fs.existsSync(dir) ? fs.readdirSync(dir).filter(f => f.endsWith('.patch')).sort() : []);
const patchTarget = p => fs.readFileSync(p, 'utf8').match(/^\+\+\+ b\/(.+)$/m)?.[1]?.trim() || null;

function mergeOne(baseText, yoursText, theirsText, dstPath, labelYours, labelBase, labelTheirs) {
  if (baseText === theirsText) {
    if (!args.dryRun) {
      fs.mkdirSync(path.dirname(dstPath), { recursive: true });
      fs.writeFileSync(dstPath, yoursText);
    }
    return { status: 'identical', markers: 0 };
  }
  const fBase = path.join(tmpDir, 'base.java');
  const fYours = path.join(tmpDir, 'yours.java');
  const fTheirs = path.join(tmpDir, 'theirs.java');
  fs.writeFileSync(fBase, baseText);
  fs.writeFileSync(fYours, yoursText);
  fs.writeFileSync(fTheirs, theirsText);
  try {
    const merged = execFileSync(
      'git',
      ['merge-file', '-p', '-L', labelYours, '-L', labelBase, '-L', labelTheirs, fYours, fBase, fTheirs],
      { maxBuffer: 25 * 1024 * 1024 }
    );
    if (!args.dryRun) {
      fs.mkdirSync(path.dirname(dstPath), { recursive: true });
      fs.writeFileSync(dstPath, merged);
    }
    return { status: 'auto', markers: 0 };
  } catch (err) {
    const merged = err.stdout.toString('utf8');
    const markers = (merged.match(/^<<<<<<< /gm) || []).length;
    if (!args.dryRun) {
      fs.mkdirSync(path.dirname(dstPath), { recursive: true });
      fs.writeFileSync(dstPath, merged);
    }
    return { status: 'conflict', markers };
  }
}

function copyDir(src, dst) {
  if (!fs.existsSync(src)) return 0;
  let count = 0;
  for (const ent of fs.readdirSync(src, { withFileTypes: true })) {
    const s = path.join(src, ent.name);
    const d = path.join(dst, ent.name);
    if (ent.isDirectory()) count += copyDir(s, d);
    else if (ent.name.endsWith('.java')) {
      if (!args.dryRun) {
        fs.mkdirSync(path.dirname(d), { recursive: true });
        fs.copyFileSync(s, d);
      }
      count++;
    }
  }
  return count;
}

const dstServerSrc = path.join(args.toBt, 'Spigot/Spigot-Server/src/main/java');
const dstApiSrc = path.join(args.toBt, 'Spigot/Spigot-API/src/main/java');
let origCount = copyDir(cfg.commonSrcDir, dstServerSrc);
for (const s of cfg.sharedSrcDirs) origCount += copyDir(s.dir, dstServerSrc);
origCount += copyDir(cfg.versionSrcDir, dstServerSrc);
for (const s of cfg.sharedApiSrcDirs) origCount += copyDir(s.dir, dstApiSrc);

const report = {
  api: { identical: 0, auto: 0, conflicts: [], missing: [] },
  spigot: { identical: 0, auto: 0, conflicts: [], missing: [] },
  vanilla: { identical: 0, auto: 0, conflicts: [], missing: [] }
};

for (const [kind, dir, repoRel] of [
  ['api', cfg.apiPatchDir, 'Spigot/Spigot-API'],
  ['spigot', cfg.spigotPatchDir, 'Spigot/Spigot-Server']
]) {
  for (const p of listPatches(dir)) {
    const rel = patchTarget(path.join(dir, p));
    const dstPath = path.join(args.toBt, repoRel, rel);
    if (!fs.existsSync(dstPath)) {
      report[kind].missing.push(rel);
      continue;
    }
    const baseText = gitShow(path.join(args.fromBt, repoRel), `stock-base:${rel}`);
    const yoursText = fs.readFileSync(path.join(args.fromBt, repoRel, rel), 'utf8').replace(/\r\n/g, '\n');
    const theirsText = gitShow(path.join(args.toBt, repoRel), `stock-base:${rel}`);
    const r = mergeOne(baseText, yoursText, theirsText, dstPath, `pillow-${args.from}`, `stock-${args.from}`, 'stock-target');
    if (r.status === 'conflict') report[kind].conflicts.push({ rel, markers: r.markers });
    else report[kind][r.status]++;
  }
}

const manifest = fs.readFileSync(cfg.manifestPath, 'utf8').split(/\r?\n/).map(l => l.trim()).filter(Boolean);
for (const rel of manifest) {
  const theirsPath = path.join(args.toBt, 'work', dstDecompile, rel);
  if (!fs.existsSync(theirsPath)) {
    report.vanilla.missing.push(rel);
    continue;
  }
  const baseText = fs.readFileSync(path.join(args.fromBt, 'work', srcDecompile, rel), 'utf8').replace(/\r\n/g, '\n');
  const yoursText = fs.readFileSync(path.join(args.fromBt, 'Spigot/Spigot-Server/src/main/java', rel), 'utf8').replace(/\r\n/g, '\n');
  const theirsText = fs.readFileSync(theirsPath, 'utf8').replace(/\r\n/g, '\n');
  const r = mergeOne(baseText, yoursText, theirsText, path.join(dstServerSrc, rel), `pillow-${args.from}`, `stock-${args.from}`, 'stock-target');
  if (r.status === 'conflict') report.vanilla.conflicts.push({ rel, markers: r.markers });
  else report.vanilla[r.status]++;
}

fs.rmSync(tmpDir, { recursive: true, force: true });

console.log(`3-way merge from PillowMC ${args.from} -> ${args.toBt}${args.dryRun ? ' (DRY RUN)' : ''}`);
console.log(`Originals copied: ${origCount}`);
for (const kind of ['api', 'spigot', 'vanilla']) {
  const s = report[kind];
  console.log(`\n=== ${kind.toUpperCase()} === identical=${s.identical} auto=${s.auto} conflicts=${s.conflicts.length} missing=${s.missing.length}`);
  for (const m of s.missing) console.log(`  MISSING: ${m}`);
  for (const c of s.conflicts) console.log(`  CONFLICT(${c.markers}): ${c.rel}`);
}
