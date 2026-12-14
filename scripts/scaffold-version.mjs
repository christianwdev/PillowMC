#!/usr/bin/env node
/**
 * PillowMC Multi-Version Scaffolding & Patch-Porting Assistant
 *
 * Scaffolds a new Minecraft version directory under versions/<target>/ (either empty
 * or cloned from an existing version like 26.3), registers it in versions.json as
 * "wip", and optionally runs a non-destructive `git apply --check` dry-run against
 * a Spigot BuildTools checkout to report which patches apply cleanly vs need rebasing.
 *
 * Usage:
 *   node scripts/scaffold-version.mjs <version> [--from=26.3] [--java=25] [--protocol=778] [--root=<dir>]
 *   node scripts/scaffold-version.mjs --check-apply <version> --buildtools=<dir>
 */
import { cpSync, existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { join, resolve } from 'node:path';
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
  const results = { version: versionId, spigot: { clean: [], conflict: [] }, api: { clean: [], conflict: [] } };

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
    console.log(`  Spigot: ${report.spigot.clean.length} clean, ${report.spigot.conflict.length} need rebase`);
    console.log(`  API:    ${report.api.clean.length} clean, ${report.api.conflict.length} need rebase`);
    if (report.spigot.conflict.length) console.log('  Spigot conflicts:', report.spigot.conflict.join(', '));
    if (report.api.conflict.length) console.log('  API conflicts:', report.api.conflict.join(', '));
  } else {
    const version = args.find(a => !a.startsWith('--'));
    if (!version) {
      console.error('Usage: node scripts/scaffold-version.mjs <version> [--from=26.3] [--java=25] [--protocol=778]');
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
