#!/usr/bin/env node
/**
 * PillowMC Multi-Version Scaffolding & Patch-Porting Assistant
 *
 * Scaffolds a new Minecraft version directory under versions/<target>/ (either empty
 * or cloned from an existing version like 26.4.1), registers it in versions.json as
 * "wip", and optionally runs a non-destructive `git apply --check` dry-run against
 * a Spigot BuildTools checkout to report which patches apply cleanly vs need rebasing.
 *
 * Usage:
 *   node scripts/scaffold-version.mjs <version> [--from=26.4.1] [--java=25] [--protocol=778] [--root=<dir>]
 *   node scripts/scaffold-version.mjs --check-apply <version> --buildtools=<dir>
 */
import { cpSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { getVersionConfig, loadRegistry, repoRoot } from './versions.mjs';

export function scaffoldVersion({
  version,
  from = null,
  java = 25,
  protocolVersion = null,
  status = 'wip',
  root = repoRoot
}) {
  if (!/^\d+\.\d+(?:\.\d+)?$/.test(version)) {
    throw new Error('Invalid Minecraft version format: ' + version);
  }
  const registryPath = join(root, 'versions.json');
  const registry = loadRegistry(root);
  if (registry.versions[version]) {
    throw new Error(`Version ${version} already exists in versions.json`);
  }
  const versionDir = join(root, 'versions', version);
  if (existsSync(versionDir)) {
    throw new Error(`Directory already exists: ${versionDir}`);
  }

  mkdirSync(join(versionDir, 'patches', 'api'), { recursive: true });
  mkdirSync(join(versionDir, 'patches', 'spigot'), { recursive: true });
  mkdirSync(join(versionDir, 'patches', 'vanilla'), { recursive: true });
  mkdirSync(join(versionDir, 'src', 'main', 'java'), { recursive: true });

  if (from) {
    const srcCfg = getVersionConfig(from, root);
    cpSync(srcCfg.patchesDir, join(versionDir, 'patches'), { recursive: true });
    cpSync(srcCfg.versionSrcDir, join(versionDir, 'src', 'main', 'java'), { recursive: true });
    if (existsSync(srcCfg.coveragePath)) {
      cpSync(srcCfg.coveragePath, join(versionDir, 'coverage.json'));
    }
  } else {
    writeFileSync(join(versionDir, 'patches', 'vanilla', 'manifest.txt'), '');
    writeFileSync(join(versionDir, 'coverage.json'), '{}\n');
  }

  let inheritedSharedGroups = [];
  let inheritedSharedApiGroups = [];
  let inheritedApiFeatures = [];
  let inheritedSkipVerifiers = [];
  if (from) {
    const srcCfg = getVersionConfig(from, root);
    if (Array.isArray(srcCfg.descriptor.sharedGroups)) inheritedSharedGroups = [...srcCfg.descriptor.sharedGroups];
    if (Array.isArray(srcCfg.descriptor.sharedApiGroups)) inheritedSharedApiGroups = [...srcCfg.descriptor.sharedApiGroups];
    if (Array.isArray(srcCfg.descriptor.apiFeatures)) inheritedApiFeatures = [...srcCfg.descriptor.apiFeatures];
    if (Array.isArray(srcCfg.descriptor.skipVerifiers)) inheritedSkipVerifiers = [...srcCfg.descriptor.skipVerifiers];
  }
  const descriptor = {
    minecraft: version,
    status,
    buildToolsRev: version,
    spigotVersion: `${version}-R0.1-SNAPSHOT`,
    bootstrapJar: `spigot-${version}-R0.1-SNAPSHOT-bootstrap.jar`,
    stockJar: `spigot-${version}.jar`,
    java: Number(java),
    protocolVersion: protocolVersion !== null ? Number(protocolVersion) : null,
    paths: {
      patches: 'patches',
      src: 'src/main/java',
      coverage: 'coverage.json'
    },
    ...(inheritedSharedGroups.length ? { sharedGroups: inheritedSharedGroups } : {}),
    ...(inheritedSharedApiGroups.length ? { sharedApiGroups: inheritedSharedApiGroups } : {}),
    ...(inheritedApiFeatures.length ? { apiFeatures: inheritedApiFeatures } : {}),
    ...(inheritedSkipVerifiers.length ? { skipVerifiers: inheritedSkipVerifiers } : {}),
    overrides: []
  };
  writeFileSync(join(versionDir, 'version.json'), JSON.stringify(descriptor, null, 2) + '\n');

  registry.versions[version] = {
    dir: `versions/${version}`,
    status,
    java: Number(java)
  };
  writeFileSync(registryPath, JSON.stringify(registry, null, 2) + '\n');
  return { versionDir, descriptor };
}

export function checkPatchCompatibility(versionId, buildToolsDir, root = repoRoot) {
  const cfg = getVersionConfig(versionId, root);
  const bt = resolve(buildToolsDir);
  const spigotSrv = join(bt, 'Spigot', 'Spigot-Server');
  const spigotApi = join(bt, 'Spigot', 'Spigot-API');
  const results = {
    version: versionId,
    spigot: { clean: [], conflict: [] },
    api: { clean: [], conflict: [] },
    vanilla: { clean: [], conflict: [], missing: [] }
  };

  for (const [kind, dir, repo] of [
    ['spigot', cfg.spigotPatchDir, spigotSrv],
    ['api', cfg.apiPatchDir, spigotApi]
  ]) {
    if (!existsSync(dir) || !existsSync(repo)) continue;
    for (const f of readdirSync(dir).filter(x => x.endsWith('.patch')).sort()) {
      try {
        execFileSync('git', ['-C', repo, 'apply', '--check', '--ignore-whitespace', join(dir, f)], { stdio: 'pipe' });
        results[kind].clean.push(f);
      } catch {
        results[kind].conflict.push(f);
      }
    }
  }

  const workDir = join(bt, 'work');
  const decompileName = existsSync(workDir)
    ? readdirSync(workDir).find(n => n.startsWith('decompile-'))
    : null;
  if (decompileName && existsSync(cfg.vanillaPatchDir)) {
    const decompileDir = join(workDir, decompileName);
    const scratch = mkdtempSync(join(tmpdir(), 'pillow-vanillacheck-'));
    try {
      for (const f of readdirSync(cfg.vanillaPatchDir).filter(x => x.endsWith('.patch')).sort()) {
        const patchPath = join(cfg.vanillaPatchDir, f);
        const text = readFileSync(patchPath, 'utf8');
        const m = text.match(/^--- a\/src\/main\/java\/(.+)$/m);
        if (!m) {
          results.vanilla.conflict.push(f);
          continue;
        }
        const rel = m[1].trim();
        const src = join(decompileDir, rel);
        if (!existsSync(src)) {
          results.vanilla.missing.push(`${f} (${rel})`);
          continue;
        }
        const dst = join(scratch, 'src', 'main', 'java', rel);
        mkdirSync(dirname(dst), { recursive: true });
        cpSync(src, dst);
        try {
          execFileSync('git', ['apply', '--check', '--ignore-whitespace', patchPath], { cwd: scratch, stdio: 'pipe' });
          results.vanilla.clean.push(f);
        } catch {
          results.vanilla.conflict.push(f);
        }
      }
    } finally {
      rmSync(scratch, { recursive: true, force: true });
    }
  }
  return results;
}

if (process.argv[1] && resolve(process.argv[1]) === resolve(new URL(import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1'))) {
  const args = process.argv.slice(2);
  const flag = name => {
    const found = args.find(a => a.startsWith(`--${name}=`));
    return found ? found.slice(name.length + 3) : null;
  };
  if (args.includes('--check-apply')) {
    const ver = args.find(a => !a.startsWith('--'));
    const bt = flag('buildtools');
    if (!ver || !bt) {
      console.error('Usage: node scripts/scaffold-version.mjs --check-apply <version> --buildtools=<dir>');
      process.exit(1);
    }
    const report = checkPatchCompatibility(ver, bt);
    console.log(`Patch compatibility dry-run [${ver}]:`);
    console.log(`  Spigot:  ${report.spigot.clean.length} clean, ${report.spigot.conflict.length} need rebase`);
    console.log(`  API:     ${report.api.clean.length} clean, ${report.api.conflict.length} need rebase`);
    console.log(`  Vanilla: ${report.vanilla.clean.length} clean, ${report.vanilla.conflict.length} need rebase, ${report.vanilla.missing.length} missing`);
    if (report.spigot.conflict.length) console.log('  Spigot conflicts:', report.spigot.conflict.join(', '));
    if (report.api.conflict.length) console.log('  API conflicts:', report.api.conflict.join(', '));
    if (report.vanilla.conflict.length) console.log('  Vanilla conflicts:', report.vanilla.conflict.join(', '));
    if (report.vanilla.missing.length) console.log('  Vanilla missing:', report.vanilla.missing.join(', '));
  } else {
    const version = args.find(a => !a.startsWith('--'));
    if (!version) {
      console.error('Usage: node scripts/scaffold-version.mjs <version> [--from=26.4.1] [--java=25] [--protocol=778]');
      process.exit(1);
    }
    const { versionDir, descriptor } = scaffoldVersion({
      version,
      from: flag('from'),
      java: flag('java') || 25,
      protocolVersion: flag('protocol')
    });
    console.log(`Scaffolded PillowMC ${version} at ${versionDir} (status=${descriptor.status}, java=${descriptor.java})`);
  }
}
