import { existsSync, readFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export const repoRoot = resolve(fileURLToPath(new URL('..', import.meta.url)));

export function loadRegistry(root = repoRoot) {
  const path = join(root, 'versions.json');
  if (!existsSync(path)) {
    throw new Error('Missing versions.json registry at ' + path);
  }
  const registry = JSON.parse(readFileSync(path, 'utf8'));
  if (!registry || typeof registry.defaultVersion !== 'string' || !registry.versions || typeof registry.versions !== 'object') {
    throw new Error('Invalid versions.json registry structure');
  }
  if (!registry.versions[registry.defaultVersion]) {
    throw new Error('defaultVersion "' + registry.defaultVersion + '" is not declared in versions.json');
  }
  return registry;
}

export function compareVersionsDesc(a, b) {
  const pa = String(a).split('.').map(Number);
  const pb = String(b).split('.').map(Number);
  const len = Math.max(pa.length, pb.length);
  for (let i = 0; i < len; i++) {
    const da = Number.isFinite(pa[i]) ? pa[i] : 0;
    const db = Number.isFinite(pb[i]) ? pb[i] : 0;
    if (da !== db) return db - da;
  }
  return String(b).localeCompare(String(a));
}

export function listVersions(root = repoRoot, { activeOnly = false } = {}) {
  const registry = loadRegistry(root);
  return Object.entries(registry.versions)
    .filter(([, meta]) => !activeOnly || meta.status === 'active')
    .map(([id]) => id)
    .sort(compareVersionsDesc);
}

export function resolveVersionArg(argv = process.argv.slice(2), root = repoRoot) {
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg.startsWith('--version=')) return arg.slice('--version='.length);
    if (arg === '--version' && i + 1 < argv.length) return argv[i + 1];
  }
  if (process.env.PILLOW_MC_VERSION) return process.env.PILLOW_MC_VERSION;
  return loadRegistry(root).defaultVersion;
}

export function getVersionConfig(versionId = null, root = repoRoot) {
  const registry = loadRegistry(root);
  const id = versionId || process.env.PILLOW_MC_VERSION || registry.defaultVersion;
  const entry = registry.versions[id];
  if (!entry) {
    throw new Error(`Unknown PillowMC version "${id}". Available: ${Object.keys(registry.versions).join(', ')}`);
  }
  const versionDir = resolve(root, entry.dir);
  const descriptorPath = join(versionDir, 'version.json');
  if (!existsSync(descriptorPath)) {
    throw new Error('Missing version descriptor: ' + descriptorPath);
  }
  const descriptor = JSON.parse(readFileSync(descriptorPath, 'utf8'));
  const patchesRel = descriptor.paths?.patches || 'patches';
  const srcRel = descriptor.paths?.src || 'src/main/java';
  const coverageRel = descriptor.paths?.coverage || 'coverage.json';
  const patchesDir = join(versionDir, patchesRel);
  const commonSrcDir = resolve(root, registry.commonSourceDir || 'common/src/main/java');
  const sharedGroups = Array.isArray(descriptor.sharedGroups) ? descriptor.sharedGroups : [];
  const sharedDirMap = (registry.sharedSourceDirs && typeof registry.sharedSourceDirs === 'object') ? registry.sharedSourceDirs : {};
  const sharedSrcDirs = sharedGroups.map(group => {
    const rel = sharedDirMap[group];
    if (!rel) throw new Error(`Unknown sharedGroup "${group}" in ${descriptorPath}`);
    return { group, dir: resolve(root, rel) };
  });
  const sharedApiGroups = Array.isArray(descriptor.sharedApiGroups) ? descriptor.sharedApiGroups : [];
  const sharedApiDirMap = (registry.sharedApiSourceDirs && typeof registry.sharedApiSourceDirs === 'object') ? registry.sharedApiSourceDirs : {};
  const sharedApiSrcDirs = sharedApiGroups.map(group => {
    const rel = sharedApiDirMap[group];
    if (!rel) throw new Error(`Unknown sharedApiGroup "${group}" in ${descriptorPath}`);
    return { group, dir: resolve(root, rel) };
  });
  const apiFeatures = Array.isArray(descriptor.apiFeatures) ? descriptor.apiFeatures : [];
  return {
    id,
    root,
    registry,
    entry,
    descriptor,
    descriptorPath,
    versionDir,
    commonSrcDir,
    sharedSrcDirs,
    sharedApiSrcDirs,
    apiFeatures,
    versionSrcDir: join(versionDir, srcRel),
    patchesDir,
    spigotPatchDir: join(patchesDir, 'spigot'),
    vanillaPatchDir: join(patchesDir, 'vanilla'),
    apiPatchDir: join(patchesDir, 'api'),
    manifestPath: join(patchesDir, 'vanilla', 'manifest.txt'),
    coveragePath: join(versionDir, coverageRel),
    overrides: Array.isArray(descriptor.overrides) ? descriptor.overrides : [],
    skipVerifiers: Array.isArray(descriptor.skipVerifiers) ? descriptor.skipVerifiers : []
  };
}
