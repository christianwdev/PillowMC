#!/usr/bin/env node
/**
 * PillowMC Auditor Coverage, Common-Core Purity & Patch Hygiene Report
 *
 * Maps every patched and original PillowMC source file for one or all active versions against:
 *   - versions/<ver>/coverage.json group membership
 *   - Patch hunk count & +/- line counts
 *   - Direct Java verifier references across scripts/tools/Verify*.java
 *   - common/src/main/java/ NMS-purity check (no version-coupled net.minecraft.* imports outside common/)
 *   - Byte-for-byte sync between common/ + versions/<ver>/src/ and buildtools/Spigot/Spigot-Server/ (for default version when checkout exists)
 *
 * Usage:
 *   node scripts/audit-report.mjs [--version=<ver> | --all] [--check] [--json]
 */
import { createHash } from 'node:crypto';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { basename, join } from 'node:path';
import { getVersionConfig, listVersions, loadRegistry, resolveVersionArg } from './versions.mjs';

const checkMode = process.argv.includes('--check');
const jsonMode = process.argv.includes('--json');
const allMode = process.argv.includes('--all');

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

function auditVersion(versionId) {
  const cfg = getVersionConfig(versionId);
  const registry = loadRegistry();
  const isDefault = versionId === registry.defaultVersion;
  const coverage = JSON.parse(read(cfg.coveragePath));
  const sourceToGroups = new Map();
  for (const [group, def] of Object.entries(coverage)) {
    for (const src of def.sources) {
      if (!sourceToGroups.has(src)) sourceToGroups.set(src, []);
      sourceToGroups.get(src).push({ group, checks: def.checks });
    }
  }

  const entries = [];
  const errors = [];

  // 1. Spigot patches
  if (existsSync(cfg.spigotPatchDir)) {
    for (const f of readdirSync(cfg.spigotPatchDir).filter(x => x.endsWith('.patch')).sort()) {
      const text = read(join(cfg.spigotPatchDir, f));
      const m = text.match(/^--- a\/(.+)$/m);
      const target = m ? m[1].replace(/^src\/main\/java\//, '') : f;
      entries.push({ kind: 'spigot', patch: f, target, ...parsePatchStats(text) });
    }
  }

  // 2. Vanilla patches
  const vanillaPatches = existsSync(cfg.vanillaPatchDir)
    ? readdirSync(cfg.vanillaPatchDir).filter(x => x.endsWith('.patch')).sort()
    : [];
  const manifestLines = existsSync(cfg.manifestPath)
    ? read(cfg.manifestPath).trim().split(/\r?\n/).filter(Boolean)
    : [];
  if (vanillaPatches.length !== manifestLines.length) {
    errors.push(`[${versionId}] Vanilla patch count (${vanillaPatches.length}) != manifest.txt lines (${manifestLines.length})`);
  }
  for (let i = 0; i < Math.min(vanillaPatches.length, manifestLines.length); i++) {
    const f = vanillaPatches[i];
    const target = manifestLines[i].trim();
    const text = read(join(cfg.vanillaPatchDir, f));
    entries.push({ kind: 'vanilla', patch: f, target, ...parsePatchStats(text) });
  }

  // 3. API patches
  const apiPatchTargets = new Set();
  if (existsSync(cfg.apiPatchDir)) {
    for (const f of readdirSync(cfg.apiPatchDir).filter(x => x.endsWith('.patch')).sort()) {
      const text = read(join(cfg.apiPatchDir, f));
      const m = text.match(/^--- a\/(.+)$/m);
      const target = 'api/' + (m ? m[1].replace(/^src\/main\/java\//, '') : f);
      apiPatchTargets.add(target);
      entries.push({ kind: 'api', patch: f, target, ...parsePatchStats(text) });
    }
  }

  // 3b. Opt-in shared API sources (common-api/src/main/java -> Spigot-API)
  const seenSharedApi = new Map();
  for (const { group, dir } of cfg.sharedApiSrcDirs) {
    for (const rel of listFiles(dir).filter(x => x.endsWith('.java')).sort()) {
      const target = 'api/' + rel;
      if (apiPatchTargets.has(target)) {
        errors.push(`[${versionId}] Shared API source api:${group}/${rel} collides with patched upstream API file ${target}`);
      }
      if (seenSharedApi.has(rel)) {
        errors.push(`[${versionId}] Duplicate shared API source ${rel} across groups ${seenSharedApi.get(rel)} and ${group}`);
      }
      seenSharedApi.set(rel, group);
      const srcPath = join(dir, rel);
      const text = read(srcPath);
      const stripped = text.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/[^\r\n]*/g, '');
      for (const m of stripped.matchAll(/\b(net\.minecraft\.[A-Za-z0-9_.]+|org\.bukkit\.craftbukkit\.[A-Za-z0-9_.]+)/g)) {
        errors.push(`[${versionId}] common-api/${rel} references implementation class ${m[1]}`);
      }
      const lines = text.split(/\r?\n/).length;
      let synced = null;
      if (isDefault) {
        const liveCopy = join('buildtools/Spigot/Spigot-API/src/main/java', rel);
        if (existsSync(liveCopy)) {
          synced = sha256(srcPath) === sha256(liveCopy);
          if (!synced) {
            errors.push(`[${versionId}] Drift between sharedApi:${group}/${rel} and ${liveCopy}`);
          }
        }
      }
      entries.push({ kind: 'commonApi', patch: null, target, hunks: 1, added: lines, removed: 0, synced });
    }
  }

  // 4. Shared common/ + sharedGroups (e.g. common-mojang/) + version-specific original PillowMC Java files
  const commonFiles = listFiles(cfg.commonSrcDir).filter(x => x.endsWith('.java')).sort();
  const commonFqcns = new Set(commonFiles.map(rel => rel.replace(/\.java$/, '').replace(/\//g, '.')));
  const sharedGroupEntries = [];
  for (const { group, dir } of cfg.sharedSrcDirs) {
    for (const rel of listFiles(dir).filter(x => x.endsWith('.java')).sort()) {
      sharedGroupEntries.push({ group, rel, path: join(dir, rel) });
    }
  }
  const versionFiles = listFiles(cfg.versionSrcDir).filter(x => x.endsWith('.java')).sort();
  const versionSet = new Set(versionFiles);
  const allowedOverrides = new Set(cfg.overrides);

  // Enforce common/ purity: common classes may only import other common classes from net.minecraft.*
  for (const rel of commonFiles) {
    const text = read(join(cfg.commonSrcDir, rel));
    for (const m of text.matchAll(/^import\s+(?:static\s+)?(net\.minecraft\.[A-Za-z0-9_.]+);/gm)) {
      const imported = m[1];
      if (!commonFqcns.has(imported)) {
        errors.push(`[${versionId}] common/${rel} imports version-coupled NMS class ${imported}`);
      }
    }
    if (versionSet.has(rel) && !allowedOverrides.has(rel)) {
      errors.push(`[${versionId}] Duplicate source ${rel} in both common/ and versions/${versionId}/src/ (add to version.json overrides if intentional)`);
    }
  }
  for (const { group, rel } of sharedGroupEntries) {
    if (versionSet.has(rel) && !allowedOverrides.has(rel)) {
      errors.push(`[${versionId}] Duplicate source ${rel} in both shared:${group} and versions/${versionId}/src/ (add to version.json overrides if intentional)`);
    }
  }

  const effectiveOriginals = new Map();
  for (const rel of commonFiles) effectiveOriginals.set(rel, { scope: 'common', path: join(cfg.commonSrcDir, rel) });
  for (const { group, rel, path: srcPath } of sharedGroupEntries) effectiveOriginals.set(rel, { scope: `shared:${group}`, path: srcPath });
  for (const rel of versionFiles) effectiveOriginals.set(rel, { scope: 'version', path: join(cfg.versionSrcDir, rel) });

  for (const rel of [...effectiveOriginals.keys()].sort()) {
    const { scope, path: srcPath } = effectiveOriginals.get(rel);
    const lines = read(srcPath).split(/\r?\n/).length;
    let synced = null;
    if (isDefault) {
      const liveCopy = join('buildtools/Spigot/Spigot-Server/src/main/java', rel);
      if (existsSync(liveCopy)) {
        synced = sha256(srcPath) === sha256(liveCopy);
        if (!synced) {
          errors.push(`[${versionId}] Drift between ${scope}/${rel} and ${liveCopy}`);
        }
      }
    }
    const kind = scope === 'common' ? 'common' : (scope.startsWith('shared:') ? 'shared' : 'version');
    entries.push({ kind, patch: null, target: rel, hunks: 1, added: lines, removed: 0, synced });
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
      errors.push(`[${versionId}] Unmapped modified file in coverage.json: ${e.target}`);
    }
  }

  return {
    version: versionId,
    summary: {
      totalFiles: entries.length,
      byKind: {
        spigot: entries.filter(e => e.kind === 'spigot').length,
        vanilla: entries.filter(e => e.kind === 'vanilla').length,
        api: entries.filter(e => e.kind === 'api').length,
        commonApi: entries.filter(e => e.kind === 'commonApi').length,
        common: entries.filter(e => e.kind === 'common').length,
        shared: entries.filter(e => e.kind === 'shared').length,
        version: entries.filter(e => e.kind === 'version').length,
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
    },
    entries
  };
}

const targetVersions = allMode ? listVersions(undefined, { activeOnly: true }) : [resolveVersionArg()];
const reports = targetVersions.map(auditVersion);
const allErrors = reports.flatMap(r => r.summary.errors);

if (jsonMode) {
  console.log(JSON.stringify(allMode ? { versions: reports } : reports[0], null, 2));
} else {
  for (const { version, summary, entries } of reports) {
    console.log(`PillowMC Audit Report [${version}]`);
    console.log(`  Modified files: ${summary.totalFiles} (spigot=${summary.byKind.spigot}, vanilla=${summary.byKind.vanilla}, api=${summary.byKind.api}, commonApi=${summary.byKind.commonApi}, common=${summary.byKind.common}, shared=${summary.byKind.shared}, version=${summary.byKind.version})`);
    console.log(`  Patch surface:  ${summary.totalHunks} hunks, +${summary.totalAdded} / -${summary.totalRemoved} lines`);
    console.log(`  Test inventory: ${summary.verifiers} Java verifiers across ${summary.coverageGroups} coverage groups`);
    console.log(`  Coverage map:   ${summary.mappedFiles}/${summary.totalFiles} mapped (${summary.unmappedFiles} unmapped)`);
    console.log(`  Direct refs:    ${summary.directVerifierReferencedFiles}/${summary.totalFiles} classes directly referenced by Verify*.java`);
    const topHotspots = [...entries].sort((a, b) => (b.added + b.removed) - (a.added + a.removed)).slice(0, 10);
    console.log(`  Largest modified files (audit priority):`);
    for (const h of topHotspots) {
      console.log(`    ${h.target} (+${h.added}/-${h.removed}, ${h.hunks} hunks, ${h.checks.length} suites, ${h.directVerifiers.length} direct refs)`);
    }
    if (summary.errors.length > 0) {
      console.error(`  AUDIT ERRORS (${summary.errors.length}):`);
      for (const err of summary.errors) console.error(`    - ${err}`);
    }
  }
}

if (checkMode && allErrors.length > 0) {
  process.exit(1);
}
