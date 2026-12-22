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

function resolveLiveBuildToolsDir(versionId, spigotVersion) {
  const candidates = [join('.tools', `buildtools-${versionId}`), 'buildtools'];
  const marker = `<version>${spigotVersion}</version>`;
  for (const dir of candidates) {
    const pom = join(dir, 'Spigot/Spigot-Server/pom.xml');
    if (existsSync(pom) && read(pom).includes(marker)) {
      return dir;
    }
  }
  return null;
}

function auditVersion(versionId) {
  const cfg = getVersionConfig(versionId);
  const liveBt = resolveLiveBuildToolsDir(versionId, cfg.descriptor.spigotVersion);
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
      if (liveBt) {
        const liveCopy = join(liveBt, 'Spigot/Spigot-API/src/main/java', rel);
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
    if (liveBt) {
      const liveCopy = join(liveBt, 'Spigot/Spigot-Server/src/main/java', rel);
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

const CANONICAL_OPT_GROUPS = {
  'look-control': [
    'net/minecraft/world/entity/ai/control/LookControl.java',
    'net/minecraft/world/entity/ai/control/StandardLookControl.java',
  ],
  'surface-and-terrain': [
    'net/minecraft/world/level/levelgen/SurfaceRules.java',
    'net/minecraft/world/level/levelgen/material/MaterialSystem.java',
    'net/minecraft/world/level/levelgen/NoiseBasedChunkGenerator.java',
    'net/minecraft/world/level/levelgen/ChunkTerrainBuilder.java',
  ],
  'density-upscaler': [
    'net/minecraft/world/level/levelgen/densityfunction/op/InterpolatedFunction.java',
    'net/minecraft/world/level/levelgen/densityfunction/op/upscale/Upscaler.java',
    'net/minecraft/world/level/levelgen/densityfunction/op/upscale/PolymorphicUpscaler.java',
  ],
  'noise-chunk': [
    'net/minecraft/world/level/levelgen/NoiseChunk.java',
    'net/minecraft/world/level/levelgen/NoiseColumn.java',
  ],
};

// Version-specific architectural additions or Java 25+ FFM classes that intentionally differ across eras/JDKs
const JDK25_FFM_TARGETS = new Set([
  'net/minecraft/util/NativeDeflater.java',
  'net/minecraft/util/PillowNativeAes.java',
  'net/minecraft/util/PillowNativeSimd.java',
]);
const ERA_SPECIFIC_TARGETS = new Set([
  // 26.4 introduced 16x16x16 per-block biome upscaling via CachedChunkBiomeResolver (4x4x4 in <= 26.3)
  'net/minecraft/world/level/biome/CachedChunkBiomeResolver.java',
  'net/minecraft/world/level/levelgen/densityfunction/op/upscale/UpscaleFunction.java',
]);
const ERA_SPECIFIC_GROUPS = new Set([
  // 26.4 split terrain generation into NoiseColumn + native column-buffered NoiseChunk (in 26.3 that code lives in NoiseBasedChunkGenerator)
  'noise-chunk',
]);

const REQUIRED_ALL_VERSION_TARGETS = [
  'net/minecraft/server/commands/ForceLoadCommand.java',
  'net/minecraft/server/level/ServerLevel.java',
  'net/minecraft/server/level/ServerChunkCache.java',
  'net/minecraft/world/level/lighting/ParallelChunkLighter.java',
  'net/minecraft/world/level/lighting/LayerLightSectionStorage.java',
  'net/minecraft/world/level/chunk/PalettedContainer.java',
  'net/minecraft/world/level/chunk/DataLayer.java',
  'net/minecraft/world/level/chunk/storage/ChunkDeflater.java',
  'net/minecraft/world/level/chunk/storage/IOWorker.java',
  'net/minecraft/world/level/chunk/storage/RegionFile.java',
  'net/minecraft/world/level/chunk/storage/RegionFileStorage.java',
  'net/minecraft/world/level/chunk/storage/SimpleRegionStorage.java',
  'net/minecraft/world/level/chunk/storage/FastChunkDeserializer.java',
  'net/minecraft/server/level/ChunkMap.java',
  'net/minecraft/world/level/biome/BiomeManager.java',
  'net/minecraft/world/level/biome/Climate.java',
  'net/minecraft/world/level/levelgen/Beardifier.java',
  'net/minecraft/world/level/levelgen/NoiseChunk.java',
  'net/minecraft/world/level/levelgen/NoiseBasedChunkGenerator.java',
  'net/minecraft/world/level/levelgen/feature/OreFeature.java',
  'net/minecraft/world/level/block/entity/HopperBlockEntity.java',
  'net/minecraft/util/PillowMemoryGovernor.java',
  'org/spigotmc/PillowCommand.java',
  'org/spigotmc/PillowConfig.java',
];

const REQUIRED_MODERN_TARGETS = [
  'net/minecraft/world/level/levelgen/material/MaterialSystem.java',
  'net/minecraft/world/level/levelgen/densityfunction/op/BinaryFunction.java',
  'net/minecraft/world/level/levelgen/densityfunction/op/RangeChoiceFunction.java',
  'net/minecraft/world/level/levelgen/densityfunction/op/UnaryFunction.java',
  'net/minecraft/world/level/levelgen/synth/GradientNoise.java',
  'net/minecraft/world/level/levelgen/synth/PerlinNoise.java',
];

const REQUIRED_264_PLUS_TARGETS = [
  'net/minecraft/world/level/levelgen/ChunkTerrainBuilder.java',
  'net/minecraft/world/level/levelgen/NoiseColumn.java',
  'net/minecraft/world/level/levelgen/densityfunction/op/upscale/Upscaler.java',
  'net/minecraft/world/level/levelgen/densityfunction/op/upscale/PolymorphicUpscaler.java',
  'net/minecraft/world/level/biome/CachedChunkBiomeResolver.java',
];

const REQUIRED_LEGACY_TARGETS = [
  'net/minecraft/world/level/levelgen/SurfaceRules.java',
  'net/minecraft/world/level/levelgen/SurfaceSystem.java',
];

const REQUIRED_ALL_VERSION_GROUPS = [
  'look-control',
  'surface-and-terrain',
  'noise-chunk',
];

function classifyVersionEra(versionId) {
  const parts = versionId.split('.').map(n => Number.parseInt(n, 10));
  const major = parts[0] || 0;
  const minor = parts[1] || 0;
  const is264Plus = major > 26 || (major === 26 && minor >= 4);
  const isModern = major > 26 || (major === 26 && minor >= 3);
  return { era: isModern ? 'modern' : 'legacy', is264Plus };
}

function auditCrossVersionParity(reports) {
  const errors = [];
  if (reports.length < 2) return errors;

  const targetToGroup = new Map();
  for (const [group, members] of Object.entries(CANONICAL_OPT_GROUPS)) {
    for (const m of members) targetToGroup.set(m, group);
  }

  const byVer = new Map();
  for (const rep of reports) {
    const cfg = getVersionConfig(rep.version);
    const javaVer = cfg.descriptor.java || 25;
    const targetAdded = new Map();
    const groupAdded = new Map();
    for (const e of rep.entries) {
      targetAdded.set(e.target, (targetAdded.get(e.target) ?? 0) + e.added);
      const g = targetToGroup.get(e.target);
      if (g) groupAdded.set(g, (groupAdded.get(g) ?? 0) + e.added);
    }
    const { era, is264Plus } = classifyVersionEra(rep.version);
    byVer.set(rep.version, { targetAdded, groupAdded, era, is264Plus, javaVer });
  }

  for (const [ver, info] of byVer) {
    for (const req of REQUIRED_ALL_VERSION_TARGETS) {
      if (!info.targetAdded.has(req)) {
        errors.push(`[cross-version] ${ver} is missing required core optimization target ${req}`);
      }
    }
    const eraTargets = info.era === 'modern' ? REQUIRED_MODERN_TARGETS : REQUIRED_LEGACY_TARGETS;
    for (const req of eraTargets) {
      if (!info.targetAdded.has(req)) {
        errors.push(`[cross-version/${info.era}] ${ver} is missing required era optimization target ${req}`);
      }
    }
    if (info.is264Plus) {
      for (const req of REQUIRED_264_PLUS_TARGETS) {
        if (!info.targetAdded.has(req)) {
          errors.push(`[cross-version/26.4+] ${ver} is missing required 26.4+ optimization target ${req}`);
        }
      }
    }
    for (const grp of REQUIRED_ALL_VERSION_GROUPS) {
      if (!info.groupAdded.has(grp)) {
        errors.push(`[cross-version] ${ver} is missing required optimization group "${grp}" (${CANONICAL_OPT_GROUPS[grp].join(' | ')})`);
      }
    }
  }

  // Flag silent large patch drops (>= 250 added lines dropping below 40% in a sibling of the same worldgen era)
  for (const era of ['modern', 'legacy']) {
    const siblings = [...byVer.entries()].filter(([, info]) => info.era === era);
    if (siblings.length < 2) continue;
    const allKeys = new Set();
    for (const [, info] of siblings) {
      for (const k of info.targetAdded.keys()) {
        if (!targetToGroup.has(k) && !ERA_SPECIFIC_TARGETS.has(k)) allKeys.add(`file:${k}`);
      }
      for (const g of info.groupAdded.keys()) {
        // Only exempt 'noise-chunk' when comparing modern 26.3 against 26.4+ (never exempt legacy or 26.4+-vs-26.4+)
        if (era === 'modern' && ERA_SPECIFIC_GROUPS.has(g)) {
          const all264 = siblings.every(([, sInfo]) => sInfo.is264Plus);
          if (!all264) continue;
        }
        allKeys.add(`group:${g}`);
      }
    }
    for (const key of [...allKeys].sort()) {
      const isGroup = key.startsWith('group:');
      const name = key.slice(isGroup ? 6 : 5);
      const relevantSiblings = (!isGroup && JDK25_FFM_TARGETS.has(name))
        ? siblings.filter(([, info]) => info.javaVer >= 25)
        : siblings;
      if (relevantSiblings.length < 2) continue;
      const vals = relevantSiblings.map(([v, info]) => ({
        ver: v,
        added: isGroup ? (info.groupAdded.get(name) ?? 0) : (info.targetAdded.get(name) ?? 0),
      }));
      const max = vals.reduce((a, b) => (b.added > a.added ? b : a));
      if (max.added < 250) continue;
      for (const item of vals) {
        if (item.added < Math.floor(max.added * 0.4)) {
          errors.push(`[cross-version/${era}] ${item.ver} ${name} has +${item.added} lines vs ${max.ver} (+${max.added}) — possible dropped optimization during port`);
        }
      }
    }
  }

  return errors;
}

const targetVersions = allMode ? listVersions(undefined, { activeOnly: true }) : [resolveVersionArg()];
const reports = targetVersions.map(auditVersion);
const crossVersionErrors = allMode ? auditCrossVersionParity(reports) : [];
const allErrors = [...reports.flatMap(r => r.summary.errors), ...crossVersionErrors];

if (jsonMode) {
  console.log(JSON.stringify(allMode ? { versions: reports, crossVersionErrors } : reports[0], null, 2));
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
  if (allMode) {
    if (crossVersionErrors.length === 0) {
      console.log(`Cross-Version Optimization Parity: PASS (${reports.length} active versions verified)`);
    } else {
      console.error(`Cross-Version Optimization Parity ERRORS (${crossVersionErrors.length}):`);
      for (const err of crossVersionErrors) console.error(`  - ${err}`);
    }
  }
}

if (checkMode && allErrors.length > 0) {
  process.exit(1);
}
