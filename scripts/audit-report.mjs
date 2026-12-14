#!/usr/bin/env node
/**
 * PillowMC Auditor Coverage & Patch Hygiene Report
 *
 * Maps every patched and original PillowMC source file against:
 *   - scripts/tests/coverage.json group membership
 *   - Patch hunk count & +/- line counts
 *   - Direct Java verifier references across scripts/tools/Verify*.java
 *   - Byte-for-byte sync between src/main/java/ and buildtools/Spigot/Spigot-Server/src/main/java/ (when checkout exists)
 *
 * Usage:
 *   node scripts/audit-report.mjs [--check] [--json]
 */
import { createHash } from 'node:crypto';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { basename, join } from 'node:path';

const checkMode = process.argv.includes('--check');
const jsonMode = process.argv.includes('--json');

const read = p => readFileSync(p, 'utf8');
const sha256 = p => createHash('sha256').update(readFileSync(p)).digest('hex');

function parsePatchStats(patchText) {
  let hunks = 0, added = 0, removed = 0;
  for (const line of patchText.split(/\r?\n/)) {
    if (line.startsWith('@@ ')) hunks++;
    else if (line.startsWith('+') && !line.startsWith('+++')) added++;
    else if (line.startsWith('-') && !line.startsWith('---')) removed++;
  }
  return { hunks, added, removed };
}

function listFiles(dir, prefix = '') {
  const out = [];
  if (!existsSync(dir)) return out;
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const rel = prefix ? `${prefix}/${entry.name}` : entry.name;
    if (entry.isDirectory()) out.push(...listFiles(join(dir, entry.name), rel));
    else out.push(rel);
  }
  return out;
}

const coverage = JSON.parse(read('scripts/tests/coverage.json'));
const sourceToGroups = new Map();
for (const [group, def] of Object.entries(coverage)) {
  for (const src of def.sources) {
    if (!sourceToGroups.has(src)) sourceToGroups.set(src, []);
    sourceToGroups.get(src).push({ group, checks: def.checks });
  }
}

// Index verifier files for direct class-name references
const verifierDir = 'scripts/tools';
const verifierFiles = readdirSync(verifierDir).filter(f => f.startsWith('Verify') && f.endsWith('.java'));
const verifierContents = new Map(verifierFiles.map(f => [f, read(join(verifierDir, f))]));

function findVerifiersForClass(simpleName) {
  const re = new RegExp(`\\b${simpleName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\b`);
  const hits = [];
  for (const [file, content] of verifierContents) {
    if (re.test(content)) hits.push(file.replace(/^Verify|\.java$/g, ''));
  }
  return hits;
}

const entries = [];
const errors = [];

// 1. Spigot patches
for (const f of readdirSync('patches/spigot').filter(x => x.endsWith('.patch')).sort()) {
  const text = read(join('patches/spigot', f));
  const m = text.match(/^--- a\/(.+)$/m);
  const target = m ? m[1].replace(/^src\/main\/java\//, '') : f;
  entries.push({ kind: 'spigot', patch: f, target, ...parsePatchStats(text) });
}

// 2. Vanilla patches
const vanillaPatches = readdirSync('patches/vanilla').filter(x => x.endsWith('.patch')).sort();
const manifestLines = read('patches/vanilla/manifest.txt').trim().split(/\r?\n/).filter(Boolean);
if (vanillaPatches.length !== manifestLines.length) {
  errors.push(`Vanilla patch count (${vanillaPatches.length}) != manifest.txt lines (${manifestLines.length})`);
}
for (let i = 0; i < Math.min(vanillaPatches.length, manifestLines.length); i++) {
  const f = vanillaPatches[i];
  const target = manifestLines[i].trim();
  const text = read(join('patches/vanilla', f));
  entries.push({ kind: 'vanilla', patch: f, target, ...parsePatchStats(text) });
}

// 3. API patches
for (const f of readdirSync('patches/api').filter(x => x.endsWith('.patch')).sort()) {
  const text = read(join('patches/api', f));
  const m = text.match(/^--- a\/(.+)$/m);
  const target = 'api/' + (m ? m[1].replace(/^src\/main\/java\//, '') : f);
  entries.push({ kind: 'api', patch: f, target, ...parsePatchStats(text) });
}

// 4. Original PillowMC Java files in src/main/java
for (const rel of listFiles('src/main/java').filter(x => x.endsWith('.java')).sort()) {
  const lines = read(join('src/main/java', rel)).split(/\r?\n/).length;
  const liveCopy = join('buildtools/Spigot/Spigot-Server/src/main/java', rel);
  let synced = null;
  if (existsSync(liveCopy)) {
    synced = sha256(join('src/main/java', rel)) === sha256(liveCopy);
    if (!synced) {
      errors.push(`Drift between src/main/java/${rel} and ${liveCopy}`);
    }
  }
  entries.push({ kind: 'original', patch: null, target: rel, hunks: 1, added: lines, removed: 0, synced });
}

let unmapped = 0;
let directRefCount = 0;
let totalHunks = 0;
let totalAdded = 0;
let totalRemoved = 0;

for (const e of entries) {
  totalHunks += e.hunks;
  totalAdded += e.added;
  totalRemoved += e.removed;
  const groups = sourceToGroups.get(e.target) ?? [];
  e.groups = groups.map(g => g.group);
  e.checks = [...new Set(groups.flatMap(g => g.checks))];
  const simpleName = basename(e.target, '.java');
  e.directVerifiers = e.target.endsWith('.java') ? findVerifiersForClass(simpleName) : [];
  if (e.directVerifiers.length > 0) directRefCount++;
  if (e.groups.length === 0) {
    unmapped++;
    errors.push(`Unmapped modified file in coverage.json: ${e.target}`);
  }
}

const summary = {
  totalFiles: entries.length,
  byKind: {
    spigot: entries.filter(e => e.kind === 'spigot').length,
    vanilla: entries.filter(e => e.kind === 'vanilla').length,
    api: entries.filter(e => e.kind === 'api').length,
    original: entries.filter(e => e.kind === 'original').length,
  },
  totalHunks,
  totalAdded,
  totalRemoved,
  verifiers: verifierFiles.length,
  coverageGroups: Object.keys(coverage).length,
  mappedFiles: entries.length - unmapped,
  unmappedFiles: unmapped,
  directVerifierReferencedFiles: directRefCount,
  errors,
};

if (jsonMode) {
  console.log(JSON.stringify({ summary, entries }, null, 2));
} else {
  console.log(`PillowMC Audit Report`);
  console.log(`  Modified files: ${summary.totalFiles} (spigot=${summary.byKind.spigot}, vanilla=${summary.byKind.vanilla}, api=${summary.byKind.api}, original=${summary.byKind.original})`);
  console.log(`  Patch surface:  ${summary.totalHunks} hunks, +${summary.totalAdded} / -${summary.totalRemoved} lines`);
  console.log(`  Test inventory: ${summary.verifiers} Java verifiers across ${summary.coverageGroups} coverage groups`);
  console.log(`  Coverage map:   ${summary.mappedFiles}/${summary.totalFiles} mapped (${summary.unmappedFiles} unmapped)`);
  console.log(`  Direct refs:    ${summary.directVerifierReferencedFiles}/${summary.totalFiles} classes directly referenced by Verify*.java`);
  const topHotspots = [...entries].sort((a, b) => (b.added + b.removed) - (a.added + a.removed)).slice(0, 12);
  console.log(`  Largest modified files (audit priority):`);
  for (const h of topHotspots) {
    console.log(`    ${h.target} (+${h.added}/-${h.removed}, ${h.hunks} hunks, ${h.checks.length} suites, ${h.directVerifiers.length} direct refs)`);
  }
  if (errors.length > 0) {
    console.error(`  AUDIT ERRORS (${errors.length}):`);
    for (const err of errors) console.error(`    - ${err}`);
  }
}

if (checkMode && errors.length > 0) {
  process.exit(1);
}
