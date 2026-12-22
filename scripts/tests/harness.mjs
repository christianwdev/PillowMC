import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createInterface } from 'node:readline';
import { appendFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, realpathSync, rmSync, writeFileSync } from 'node:fs';
import { delimiter, join, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';
import { getVersionConfig } from '../versions.mjs';
import { STOCK_SCULK_WARNING } from '../release/common.mjs';

export const root = fileURLToPath(new URL('../../', import.meta.url));
export const at = (...parts) => resolve(root, ...parts);
export const read = file => readFileSync(file, 'utf8');
export const dir = path => { mkdirSync(path, { recursive: true }); return path; };
export const files = path => readdirSync(path, {recursive: true}).map(f => join(path, f));
const windows = process.platform === 'win32';
const cliVersionArg = process.argv.find(a => a.startsWith('--version='));
export const activeVersion = getVersionConfig(cliVersionArg ? cliVersionArg.slice('--version='.length) : null);
export const protocol = activeVersion.descriptor.protocolVersion || 777;
export const regionDir = cwd => {
  const modern = join(cwd, 'world/dimensions/minecraft/overworld/region');
  return existsSync(modern) ? modern : join(cwd, 'world/region');
};
const local = at('.tools/jdk' + activeVersion.descriptor.java);
const local25 = at('.tools/jdk25');
const jdk = process.env.PILLOW_TEST_JDK || (existsSync(local) && filesIn(local)[0]) || (existsSync(local25) && filesIn(local25)[0]) || process.env.JAVA_HOME;
function filesIn(path) {
  return readdirSync(path, {withFileTypes:true}).filter(f => f.isDirectory()).map(f => join(path, f.name));
}
export const bin = tool => jdk ? join(jdk, 'bin', tool + (windows ? '.exe' : '')) : tool;
export const candidate = resolve(process.env.PILLOW_JAR || at('buildtools/Spigot/Spigot-Server/target', activeVersion.descriptor.bootstrapJar));
export const stock = resolve(process.env.SPIGOT_JAR || at('buildtools', activeVersion.descriptor.stockJar));
export const candidateUnit = process.env.PILLOW_UNIT_JAR ? resolve(process.env.PILLOW_UNIT_JAR) : null;
export const stockUnit = process.env.SPIGOT_UNIT_JAR ? resolve(process.env.SPIGOT_UNIT_JAR) : null;
export let scratch, classes, testPath;
export function setup() {
  scratch = mkdtempSync(join(dir(at('.tools/tests')), 'run-'));
  classes = join(scratch, 'classes');
  testPath = [classes, classpath('pillow')].join(delimiter);
}

// Only remove disposable data from this invocation. Keep the diagnostics and
// never descend into links or a failed case. Test JARs may live outside the repo.
export function prune(cwd, extraDirectories = []) {
  if (process.env.PILLOW_KEEP_TEST_DATA === '1') return;
  const base = realpathSync(scratch) + sep;
  const bulky = new Set(['bundler','META-INF','world','world_nether','world_the_end',
    'compat_hybrid','compat_custom','light_complex','light_vanilla','rt_parity', ...extraDirectories]);
  function visit(path) {
    assert.ok(realpathSync(path).startsWith(base), 'Unexpected test path ' + path);
    for (const entry of readdirSync(path, {withFileTypes:true})) {
      if (!entry.isDirectory() || entry.isSymbolicLink()) continue;
      const child = join(path, entry.name);
      if (bulky.has(entry.name)) {
        assert.ok(realpathSync(child).startsWith(base));
        rmSync(child, {recursive:true, maxRetries:3});
      } else visit(child);
    }
  }
  if (existsSync(cwd)) visit(cwd);
}
export const classpath = name => {
  const unitJar = name === 'pillow' ? candidateUnit : name === 'stock' ? stockUnit : null;
  if (unitJar) {
    return [unitJar, join(scratch, name, 'META-INF', 'libraries', '*')].join(delimiter);
  }
  return ['versions', 'libraries'].map(d => join(scratch, name, 'META-INF', d, '*')).join(delimiter);
};
export const vector = '--add-modules=jdk.incubator.vector';
export const native = process.env.PILLOW_LIBDEFLATE && resolve(process.env.PILLOW_LIBDEFLATE);
export const nativeArgs = native ? ['--enable-native-access=ALL-UNNAMED', '-Dpillowmc.libdeflate=' + native] : [];
export const hash = path => createHash('sha256').update(readFileSync(path)).digest('hex');

export function requireLine(output, pattern) {
  const lines = output.split('\n').filter(line => pattern.test(line));
  assert.equal(lines.length, 1, 'Expected exactly one ' + pattern + ', found ' + lines.length);
  console.log('  ' + lines[0]);
}

// Limit the lifetime of every process. Reject Java errors even when Bukkit exits normally.
// What the server logs while it sets a damaged record aside. Tests that damage records allow only these errors.
export const SALVAGE_ERRORS = /ERROR\]: (Unreadable data in \S+\. The original file was copied to |External record for chunk \[[-\d, ]+\] was copied to |Region file \S+ is truncated |Discarding unreadable (chunk|entities|poi) record for chunk \[|Error reading chunk \[[-\d, ]+\] data from disk|Failed to load (entity )?chunk \[?-?\d+, ?-?\d+)/;

export function run(cwd, cmd, args, { seconds = 120, line, close, log = 'output.log', env = {}, allowErrorPattern } = {}) {
  dir(cwd);
  const path = join(cwd, log);
  appendFileSync(path, JSON.stringify([cmd, ...args]) + '\n');
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, { cwd, windowsHide: true, env: { ...process.env, ...env } });
    let failure, killTimer, output = '';
    function fail(error) {
      if (failure) return;
      failure = error;
      if (windows && child.pid && child.exitCode === null) {
        // End the entire subprocess tree (including PillowMC's re-launched child JVM on Windows).
        const stop = spawn('taskkill.exe', ['/T','/F','/PID',String(child.pid)], {windowsHide:true,stdio:'ignore'});
        stop.on('error', () => child.kill());
        stop.on('exit', code => { if (code) child.kill(); });
      } else {
        child.kill();
        // Plugin shutdown hooks can stall once a client fails. Do not leave an
        // isolated test server running forever after the first error.
        if (!windows && child.pid) killTimer = setTimeout(() => child.kill('SIGKILL'), 5000);
      }
    }
    const timer = setTimeout(() => fail(new Error('Timed out after ' + seconds + 's')), seconds * 1000);
    child.on('error', fail);
    child.stdin.on('error', e => { if (e.code !== 'EPIPE') fail(e); });
    const send = command => {
      appendFileSync(path, '> ' + command + '\n');
      child.stdin.write(command + '\n');
    };
    for (const stream of [child.stdout, child.stderr]) {
      createInterface({input:stream}).on('line', value => {
        const text = value.replace(/\x1b\[[0-9;]*m/g, '');
        appendFileSync(path, text + '\n');
        output += text + '\n';
        if (/\/(ERROR|SEVERE|FATAL)\]|Exception in thread |\bOutOfMemoryError\b|AssertionError:|generated an exception|\[PillowMC\].* failed/i.test(text)
            && !STOCK_SCULK_WARNING.test(text) && !allowErrorPattern?.test(text)) {
          fail(new Error(text));
        }
        if (!failure && line) {
          try { line(text, send, fail, child.pid); } catch (e) { fail(e); }
        }
      });
    }
    child.on('close', code => {
      clearTimeout(timer);
      clearTimeout(killTimer);
      close?.();
      if (failure || code !== 0) {
        reject(new Error((failure?.stack || 'Exit ' + code) + '\n' + path + '\n' + output.slice(-1200)));
      } else resolve(output);
    });
  });
}

export async function compile(withStock, sources) {
  const version = await run(scratch, bin('javac'), ['-version']);
  const match = version.match(/javac (\d+)\b/);
  const minJava = activeVersion.descriptor.java || 25;
  assert.ok(match && Number(match[1]) >= minJava, `Set PILLOW_TEST_JDK to JDK ${minJava}+ (got: ${version.trim()})`);
  for (const [name, jar] of Object.entries(withStock ? {pillow:candidate, stock} : {pillow:candidate})) {
    const digest = hash(jar);
    console.log('  ' + jar + ' SHA-256 ' + digest);
    if (name === 'stock') assert.notEqual(digest, hash(candidate), 'Identical stock and candidate JARs');
    await run(join(scratch, name), bin('jar'), ['xf', jar, 'META-INF/versions', 'META-INF/libraries']);
    const versions = readdirSync(join(scratch, name, 'META-INF/versions')).filter(f => f.endsWith('.jar'));
    assert.equal(versions.length, 1, 'Expected one bundled server JAR');
  }
  await run(scratch, bin('javac'), ['-proc:none', '-encoding', 'UTF-8', '--add-modules', 'jdk.incubator.vector',
    '-cp', classpath('pillow'), '-d', classes, ...sources]);
  if (withStock) {
    const plugin = dir(join(scratch, 'chunkbench'));
    const src = at('benchmarks/plugin/src/main');
    await run(scratch, bin('javac'), ['-proc:none', '-encoding', 'UTF-8', '-cp', classpath('stock'), '-d', plugin,
      ...files(join(src, 'java')).filter(f => f.endsWith('.java'))]);
    await run(scratch, bin('jar'), ['cf', 'ChunkBench.jar', '-C', plugin, '.', '-C', join(src, 'resources'), '.']);
  }
}

// Only the server processes launched by server() use the optional profile.
const profile = process.env.PILLOW_TEST_PROFILE;
assert.ok(!profile || ['small-linux','elastic-linux'].includes(profile), 'Unknown PILLOW_TEST_PROFILE');
export const serverProfile = profile && at('benchmarks/memory/' + profile + '.args');
const serverHeap = serverProfile
  ? ['@' + serverProfile]
  : ['-Xms384M', '-Xmx3G', ...((activeVersion.descriptor.java || 25) >= 25 ? ['-XX:+UseCompactObjectHeaders'] : [])];

export function server(cwd, {jar=candidate, flags=[], properties={}, flat=false, tileBudget=50, activeAnimals=false, ...options} = {}) {
  dir(cwd);
  writeFileSync(join(cwd, 'eula.txt'), 'eula=true\n');
  const config = {
    'server-ip':'127.0.0.1', 'server-port':0, 'online-mode':false, 'white-list':false,
    'enforce-secure-profile':false, 'network-compression-threshold':-1, 'view-distance':6,
    'simulation-distance':6, 'level-seed':'114862964781274189', 'sync-chunk-writes':false,
    'allow-nether':false, 'difficulty':'peaceful', 'allow-flight':true,
    ...(flat ? {'level-type':'minecraft:flat', 'generate-structures':false,
      'generator-settings':JSON.stringify({biome:'minecraft:plains', layers:[
        {block:'minecraft:bedrock',height:1}, {block:'minecraft:dirt',height:2},
        {block:'minecraft:grass_block',height:1}
      ]})} : {}), ...properties
  };
  writeFileSync(join(cwd, 'server.properties'), Object.entries(config).map(([k,v]) => k+'='+v+'\n').join(''));
  writeFileSync(join(cwd, 'bukkit.yml'), 'settings:\n  allow-end: false\n  connection-throttle: -1\n');
  writeFileSync(join(cwd, 'spigot.yml'), 'settings:\n  restart-on-crash: false\n' +
    'world-settings:\n  default:\n    max-tick-time:\n      tile: ' + tileBudget + '\n' +
    (activeAnimals ? '    entity-activation-range:\n      animals: 0\n' : ''));
  return run(cwd, bin('java'), [...serverHeap, vector,
    ...flags, '-jar', jar, '--nogui'], {seconds:180, ...options});
}

export async function parity(cwd, suite) {
  const shell = windows ? 'powershell.exe' : 'pwsh';
  const args = ['-NoProfile', ...(windows ? ['-ExecutionPolicy','Bypass'] : []), '-File',
    at('scripts/test-worldgen-parity.ps1'), '-Workspace', cwd, '-PluginJar', join(scratch, 'ChunkBench.jar'),
    '-StockJar', stock, '-ServerJar', candidate, '-Suite', suite, '-HeapGB', '2'];
  const output = await run(cwd, shell, args, {
    seconds:1200, env:jdk ? {PILLOW_TEST_JDK:jdk} : {},
    line: text => { if (/^===|Passed |WARNING:|differen/.test(text)) console.log('  ' + text); }
  });
  for (const key of {terrain:['vector','scalar'], lighting:['fresh','lighting'], plugins:['sequential','bulk plugin','replay']}[suite]) {
    assert.ok(output.includes('Passed ' + key), 'Missing parity check ' + key);
  }
}
