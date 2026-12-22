#!/usr/bin/env node
// Compares terrain and lighting with stock Spigot on versions whose server JARs use Spigot's old names (1.21.11).
// The benchmark plugin is written for Mojang's names, so this converts copies of both servers to them first.
// Usage: node scripts/tests/legacy-parity.mjs --buildtools=<dir> [--version=1.21.11] [--maven-repo=<dir>]
//          [--pillow-jar=<jar>] [--stock-jar=<jar>] [--suite=terrain|lighting|all] [--output=<dir>]
import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { copyFileSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { delimiter, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { getVersionConfig } from '../versions.mjs';

const root = fileURLToPath(new URL('../../', import.meta.url));
const options = Object.fromEntries(process.argv.slice(2).map(arg => {
  const match = arg.match(/^--([a-z-]+)=(.+)$/);
  assert.ok(match, 'Unknown argument ' + arg);
  return [match[1], match[2]];
}));
assert.ok(options.buildtools, 'Set --buildtools to the BuildTools folder of the version');
const { descriptor } = getVersionConfig(options.version || '1.21.11');
const suite = options.suite || 'all';
assert.ok(['terrain', 'lighting', 'all'].includes(suite), 'Unknown suite ' + suite);

const jdk = process.env.PILLOW_TEST_JDK || process.env.JAVA_HOME;
assert.ok(jdk, 'Set PILLOW_TEST_JDK or JAVA_HOME');
const bin = name => join(jdk, 'bin', process.platform === 'win32' ? name + '.exe' : name);
const buildtools = resolve(options.buildtools);
const server = descriptor.spigotVersion;
const maps = join(resolve(options['maven-repo'] || join(homedir(), '.m2/repository')), 'org/spigotmc/minecraft-server', server, `minecraft-server-${server}-maps-`);
const jars = {
  stock: resolve(options['stock-jar'] || join(buildtools, descriptor.stockJar)),
  pillow: resolve(options['pillow-jar'] || join(buildtools, 'Spigot/Spigot-Server/target', descriptor.bootstrapJar))
};
const output = resolve(options.output || join(root, '.tools/tests', 'legacy-parity-' + Date.now()));
mkdirSync(output, {recursive:true});

const exec = async (cwd, command, args) => (await promisify(execFile)(command, args, {cwd, maxBuffer:1 << 26})).stdout;
const files = path => readdirSync(path, {recursive:true, withFileTypes:true}).filter(f => f.isFile()).map(f => join(f.parentPath, f.name));
const remap = (cwd, args) => exec(cwd, bin('java'), ['-Xmx2G', '-jar', join(buildtools, 'BuildData/bin/SpecialSource.jar'), '-q', ...args]);

async function convert(side) {
  const work = join(output, side);
  mkdirSync(work);
  await exec(work, bin('jar'), ['xf', jars[side]]);
  const versions = join(work, 'META-INF/versions');
  const [name, ...others] = readdirSync(versions).filter(f => f.endsWith('.jar'));
  assert.ok(name && !others.length, 'Expected one server JAR in ' + jars[side]);
  const jar = join(versions, name);
  const packages = (await exec(work, bin('jar'), ['tf', jar])).match(/^org\/bukkit\/craftbukkit\/v\w+\//m);
  assert.ok(packages, 'No versioned CraftBukkit package in ' + jars[side]);
  writeFileSync(join(work, 'packages.csrg'), packages[0] + ' org/bukkit/craftbukkit/\n');
  await remap(work, ['-L', '-r', '-i', jar, '-m', maps + 'spigot.csrg', '-o', 'obfuscated.jar']);
  await remap(work, ['-L', '-i', 'obfuscated.jar', '-m', maps + 'mojang.txt', '-o', 'mojang.jar']);
  await remap(work, ['-i', 'mojang.jar', '-m', 'packages.csrg', '-o', 'server.jar']);
  copyFileSync(join(work, 'server.jar'), jar);
  const hash = createHash('sha256').update(readFileSync(jar)).digest('hex');
  writeFileSync(join(work, 'META-INF/versions.list'), hash + ' *' + name + '\n');
  copyFileSync(jars[side], join(output, side + '.jar'));
  await exec(output, bin('jar'), ['uf', side + '.jar', '-C', work, 'META-INF/versions', '-C', work, 'META-INF/versions.list']);
  return jar;
}

console.log('Converting the servers to Mojang names');
const servers = Object.fromEntries(await Promise.all(Object.keys(jars).map(async side => [side, await convert(side)])));

// ChunkPos became a record after 1.21.11.
const plugin = join(output, 'plugin');
mkdirSync(join(plugin, 'classes'), {recursive:true});
const sources = readdirSync(join(root, 'benchmarks/plugin/src/main/java/dev/chunkbench')).filter(f => f.endsWith('.java'));
for (const name of sources) {
  writeFileSync(join(plugin, name), readFileSync(join(root, 'benchmarks/plugin/src/main/java/dev/chunkbench', name), 'utf8')
    .replace(/\b(pos|p|getPos\(\))\.([xz])\(\)/g, '$1.$2').replaceAll('ChunkPos.pack(', 'ChunkPos.asLong('));
}
writeFileSync(join(plugin, 'classes/plugin.yml'), readFileSync(join(root, 'benchmarks/plugin/src/main/resources/plugin.yml'), 'utf8')
  .replace(/api-version: .*/, "api-version: '1.21'"));
const classpath = [servers.stock, ...files(join(output, 'stock/META-INF/libraries')).filter(f => f.endsWith('.jar'))].join(delimiter);
writeFileSync(join(plugin, 'javac.args'), `-proc:none -nowarn -encoding UTF-8 -cp "${classpath.replaceAll('\\', '/')}" -d classes ${sources.join(' ')}`);
await exec(plugin, bin('javac'), ['@javac.args']);
await exec(output, bin('jar'), ['cf', 'ChunkBench.jar', '-C', join(plugin, 'classes'), '.']);
for (const side of Object.keys(jars)) rmSync(join(output, side), {recursive:true}); // about 300 MB

const run = name => new Promise((done, fail) => {
  const workspace = join(output, name);
  mkdirSync(workspace);
  const child = spawn(process.platform === 'win32' ? 'powershell' : 'pwsh', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File',
    join(root, 'scripts/test-worldgen-parity.ps1'), '-StockJar', join(output, 'stock.jar'), '-ServerJar', join(output, 'pillow.jar'),
    '-Suite', name, '-Workspace', workspace, '-PluginJar', join(output, 'ChunkBench.jar')],
  {env:{...process.env, PILLOW_TEST_JDK:jdk}, stdio:['ignore', 'pipe', 'inherit']});
  let text = '';
  child.stdout.on('data', data => text += data);
  child.on('error', fail);
  child.on('close', code => {
    writeFileSync(join(output, name + '.log'), text);
    console.log((text.match(/^Passed .*|^Parity failure.*/gm) || []).join('\n'));
    if (code === 0 && /^Passed /m.test(text)) done();
    else fail(new Error(`${name} parity failed (exit ${code})\n${text.slice(-1500)}`));
  });
});
const results = await Promise.allSettled((suite === 'all' ? ['terrain', 'lighting'] : [suite]).map(run));
for (const result of results) if (result.status === 'rejected') { console.error(result.reason.message); process.exitCode = 1; }
console.log((process.exitCode ? 'FAILED ' : 'PASSED ') + output);
