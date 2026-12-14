import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {copyFileSync, existsSync, readFileSync, readdirSync, writeFileSync} from 'node:fs';
import {cpus, platform, release, availableParallelism} from 'node:os';
import {delimiter, dirname, join, resolve, sep} from 'node:path';
import {parseArgs} from 'node:util';
import {at, bin, candidate, classpath, dir, hash, prune, read, requireLine, run, scratch, server,
  serverProfile, setup, stock} from '../../scripts/tests/harness.mjs';
import {connectClient, decode, loopbackPort, varint} from '../../scripts/tests/client.mjs';
import {flightClock} from '../../scripts/tests/flight.mjs';
import {capacity, checkShutdown, limits, stackPlugins, summarize, validateCircuits, validateFeeders, validateWork, workload} from './metrics.mjs';

const {values:args} = parseArgs({options:{
  cache:{type:'string', default:at('.tools/cache')}, fetch:{type:'boolean'}, offline:{type:'boolean'}, smoke:{type:'boolean'},
  players:{type:'string'}, servers:{type:'string', default:'stock,pillow'},
  profiles:{type:'string', default:'mixed,heavy'}, circuits:{type:'string'}, calibrate:{type:'boolean'},
  stack:{type:'string', default:'core'}, 'early-login':{type:'boolean'}, sample:{type:'boolean'}
}});
function choices(input, allowed) {
  const values = input.split(',');
  assert.ok(new Set(values).size === values.length && values.every(v => allowed.includes(v)), 'Invalid list ' + input);
  return values;
}
const servers = choices(args.servers, ['stock','pillow']);
const profiles = choices(args.profiles, ['mixed','heavy','stress','balanced']);
const circuits = args.circuits !== undefined ? Number(args.circuits) : profiles.includes('stress') ? 38 : undefined;
validateCircuits(profiles, circuits);
assert.ok(!(args.smoke && args.calibrate), 'Choose either smoke or calibration');
const mode = args.smoke ? 'smoke' : args.calibrate ? 'calibration' : 'capacity';
assert.ok(!args.sample || args.calibrate, 'Use --sample only with --calibrate');
const levels = (args.players ?? (args.smoke ? '4' : profiles.includes('balanced') ? '40' : profiles.includes('stress') ? '16' : '8,16,32,48,64')).split(',').map(Number);
levels.forEach((n,i) => {
  workload(mode, n);
  assert.ok(!i || n > levels[i-1], 'Use increasing, unique player counts');
});
const jars = {stock, pillow:candidate};
const repeats = mode === 'capacity' ? 3 : 1;
const folder = at('benchmarks/capacity');
const full = args.stack === 'full';
assert.ok(full || !args['early-login'], 'The core stack already starts logins at server ready');
const settle = full && !args['early-login'] ? 100 : 0;
const plugins = stackPlugins(args.stack);
const fullLock = join(folder,'full.lock.json');
const extra = full ? JSON.parse(read(fullLock)) : {};
const lock = at('benchmarks/plugins/plugins.lock.json');
const pins = JSON.parse(read(lock));
setup();
console.log('Output', scratch);

async function compile() {
  const cache = resolve(args.cache);
  const libs = [];
  for (const name of plugins) {
    const key = name.toLowerCase();
    const pin = extra[name] ?? pins[key];
    const path = extra[name] ? join(cache,'full',pin.slug + '.jar') : join(cache,key + '.jar');
    if (!existsSync(path) && args.fetch) {
      const response = await fetch(pin.url, {signal:AbortSignal.timeout(90000)});
      assert.ok(response.ok, 'Download failed for ' + name);
      const bytes = Buffer.from(await response.arrayBuffer());
      assert.equal(createHash('sha512').update(bytes).digest('hex'), pin.sha512);
      dir(dirname(path));
      writeFileSync(path, bytes, {flag:'wx'});
    }
    assert.ok(existsSync(path), 'Missing ' + path + '. Use --fetch or --cache.');
    const bytes = readFileSync(path);
    assert.equal(createHash('sha512').update(bytes).digest('hex'), pin.sha512, name);
    const dest = join(dir(join(scratch,'plugins')), key + '.jar');
    writeFileSync(dest, bytes);
    libs.push(dest);
  }
  const version = await run(scratch, bin('javac'), ['-version']);
  assert.match(version, /javac 25\b/);
  const java = await run(scratch, bin('java'), ['-version']);
  assert.match(java, /version "25\b/);
  // Compile once against stock, including for a candidate-only run.
  const classes = dir(join(scratch, 'classes'));
  await run(join(scratch, 'stock'), bin('jar'), ['xf', stock, 'META-INF/versions', 'META-INF/libraries']);
  await run(scratch, bin('javac'), ['-proc:none','-encoding','UTF-8','-cp',[classpath('stock'), ...libs].join(delimiter),
    '-d', classes, join(folder, 'CapacityProbe.java'), ...(full ? [join(folder,'FullWork.java')] : [])]);
  const descriptor = read(join(folder,'plugin.yml')).replace(/^depend: .*$/m, 'depend: ['+plugins.join(', ')+']');
  writeFileSync(join(classes,'plugin.yml'), descriptor);
  await run(scratch, bin('jar'), ['cf', join(scratch,'plugins','capacity.jar'), '-C', classes, '.']);
  prune(join(scratch,'stock'));
  return java.trim();
}

function client(port, index, trial, state, fail) {
  const clock = flightClock();
  const stats = {sent:0, chunks:0, streamed:0, batches:0};
  let ready = false, x, y, z, batch = null;
  const {socket, send} = connectClient({port, name:'Load'+index, index, radius:6, threshold:256,
    fail, done:() => state.done, play(id, p) {
      if (id === 73) {
        assert.equal(stats.sent, 0, 'Position correction during workload for ' + index);
        const [tp,i] = decode(p);
        x = p.readDoubleBE(i);
        y = p.readDoubleBE(i+8);
        z = p.readDoubleBE(i+16);
        clock.position(() => {
          send(0, varint(tp), p.subarray(i, i+24), Buffer.alloc(8));
          if (!ready) send(44);
          ready = true;
        });
      } else if (id === 105 && p.readFloatBE(0) === 0.5) {
        if (clock.pulse(p)) return;
        const step = decode(p,4)[0] - 1000;
        if (step < 0) return;
        assert.ok(ready);
        assert.equal(step, stats.sent, 'Missing or duplicate server pulse');
        const explorer = index % 4 === 0;
        const pos = Buffer.alloc(25);
        const walk = 0.16 * (10 - Math.abs((step+11) % 40 - 20));
        pos.writeDoubleBE(x + (explorer ? (step+1)*0.8 : walk));
        pos.writeDoubleBE(y, 8);
        pos.writeDoubleBE(z, 16);
        pos[24] = explorer ? 0 : 1;
        send(30, pos);
        send(13);
        stats.sent++;
      } else if (id === 45) send(28,p);
      else if (id === 32) throw new Error('Disconnected ' + index + ' ' + p.toString().slice(0,140));
      else if (id === 12) {
        assert.equal(batch, null);
        batch = 0;
      } else if (id === 46) {
        assert.notEqual(batch, null);
        batch++;
        stats.chunks++;
        if (stats.sent >= trial.warmup && stats.sent < trial.warmup + trial.ticks) stats.streamed++;
      } else if (id === 11) {
        assert.equal(decode(p)[0], batch);
        batch = null;
        const ack = Buffer.alloc(4);
        ack.writeFloatBE(12);
        send(11,ack);
        stats.batches++;
      }
    }});
  return {socket, stats};
}

// Sample on the two measurement log messages. This includes other processes
// and all visible logical CPUs, even if the JVM has a narrower CPU affinity.
function hostSample() {
  const cores = cpus();
  return {time:performance.now(), idle:cores.reduce((sum,c) => sum + c.times.idle, 0), cores:cores.length};
}

const persistentDepsDir = join(resolve(args.cache), 'deps');
const persistentDepsManifestPath = join(persistentDepsDir, 'manifest.json');
function loadPersistentDeps() {
  if (!existsSync(persistentDepsManifestPath)) return null;
  try {
    const manifest = JSON.parse(read(persistentDepsManifestPath));
    for (const [rel, expectedSha] of Object.entries(manifest)) {
      const p = join(persistentDepsDir, rel);
      if (!existsSync(p) || hash(p) !== expectedSha) return null;
    }
    return manifest;
  } catch {
    return null;
  }
}
function savePersistentDeps(depsMap, sourceRoot) {
  const existing = loadPersistentDeps() ?? {};
  const merged = {...existing};
  for (const [rel, expectedSha] of Object.entries(depsMap)) {
    const src = join(sourceRoot, rel);
    const dst = join(persistentDepsDir, rel);
    if (existsSync(src)) {
      dir(dirname(dst));
      copyFileSync(src, dst);
      merged[rel] = expectedSha;
    }
  }
  dir(persistentDepsDir);
  writeFileSync(persistentDepsManifestPath, JSON.stringify(merged, null, 2) + '\n');
}
const persistentDeps = loadPersistentDeps();
if (args.offline && !persistentDeps) {
  throw new Error('Missing verified persistent dependency cache at ' + persistentDepsDir + '. Run once without --offline to populate.');
}
if (persistentDeps) {
  console.log('Pre-seeded', Object.keys(persistentDeps).length, 'verified plugin runtime dependencies from', persistentDepsDir);
}

async function measure(trial) {
  const {players, warmup, ticks, profile, engine, round} = trial;
  const cwd = dir(join(scratch, [engine,profile,players,round].join('-')));
  const target = dir(join(cwd,'plugins'));
  // Pre-seed verified runtime plugin dependencies (e.g. CoreProtect duckdb_jdbc, LuckPerms/ajLeaderboards libs)
  // so ephemeral trial runs never hang downloading from Maven Central.
  const seedMap = report.dependencies ?? persistentDeps ?? {};
  const seedRoot = report.dependencies ? join(scratch, 'dependencies') : persistentDepsDir;
  for (const file of Object.keys(seedMap)) {
    const src = join(seedRoot, file);
    if (existsSync(src)) {
      dir(dirname(join(cwd, file)));
      copyFileSync(src, join(cwd, file));
    }
  }
  for (const name of [...plugins, 'capacity']) {
    const file = name.toLowerCase()+'.jar';
    copyFileSync(join(scratch,'plugins',file), join(target,file));
  }
  writeFileSync(join(dir(join(target,'GriefPreventionData')),'config.yml'),
    'GriefPrevention:\n  MaxPlayersPerIpAddress: '+players+'\n  Claims:\n    Mode:\n      world: Survival\n'+
    (full ? '  PvP:\n    PunishLogout: false\n    CombatTimeoutSeconds: 0\n' : ''));
  if (full) {
    writeFileSync(join(dir(join(target,'bStats')),'config.yml'), 'enabled: false\n');
    writeFileSync(join(dir(join(target,'CraftBook')),'config.yml'), 'enabled-mechanics: [Bridge, Door, Gate, Elevator]\n');
    const menus = dir(join(target,'DeluxeMenus'));
    writeFileSync(join(menus,'config.yml'), 'check_updates: false\ngui_menus:\n  capacity:\n    file: capacity.yml\n');
    writeFileSync(join(dir(join(menus,'gui_menus')),'capacity.yml'),
      "open_command: capacitymenu\nmenu_title: 'Market - %capacity_name%'\nsize: 9\nitems:\n  gem:\n    material: EMERALD\n    slot: 4\n");
  }
  const port = await loopbackPort();
  const clients = [], state = {done:false};
  let login, wait, start, end;
  const output = await server(cwd, {jar:jars[engine], seconds:(trial.circuits || profile === 'balanced' ? 540 : 240)+players+(full ? 420 : 0),
    flags:['-Duser.home='+cwd, '-Dcapacity.full='+full, '-Dcapacity.settle='+settle, '-Dcapacity.sample='+!!args.sample,
    '-Dcapacity.players='+players,'-Dcapacity.warmup='+warmup,'-Dcapacity.ticks='+ticks,'-Dcapacity.heavy='+(profile!=='mixed'),
    '-Dcapacity.balanced='+(profile === 'balanced'), '-Dcapacity.circuits='+(profile === 'balanced' ? 2 : trial.circuits ?? 0)],
    properties:{'server-port':port, 'network-compression-threshold':256, 'max-players':players,
      'gamemode':'survival', difficulty:'normal', 'spawn-protection':0, ...(full ? {'pause-when-empty-seconds':-1} : {})},
    line(text, command, fail) {
      if (text.includes(settle ? 'CAPACITY_LOGIN' : 'Done (') && !login) {
        login = setInterval(() => {
          try {
            clients.push(client(port, clients.length, trial, state, fail));
            if (clients.length === players) clearInterval(login);
          } catch (err) { clearInterval(login); fail(err); }
        }, 250);
      }
      if (text.includes('CAPACITY_MEASURING')) start = hostSample();
      if (text.includes('CAPACITY_OK ')) {
        end = hostSample();
        const deadline = Date.now() + 5000;
        wait = setInterval(() => {
          if (clients.length === players && clients.every(c => c.stats.sent === ticks + warmup)) {
            clearInterval(wait);
            state.done = true;
            command('stop');
          } else if (Date.now() > deadline) {
            clearInterval(wait);
            fail(new Error('Client pulse backlog'));
          }
        }, 10);
      }
    },
    close() {
      clearInterval(login);
      clearInterval(wait);
      for (const c of clients) c.socket.destroy();
    }});
  requireLine(output, /CAPACITY_OK /);
  checkShutdown(output);
  assert.ok(state.done);
  const warning = output.split('\n').find(line => /moved too quickly|moved wrongly|OutOfMemoryError/i.test(line));
  assert.ok(!warning, warning);
  const versions = Object.fromEntries([...output.matchAll(/CAPACITY_PLUGIN (\S+) (.+)$/gm)].map(m => [m[1],m[2]]));
  assert.deepEqual(Object.keys(versions).sort(), [...plugins].sort());
  const hooks = Object.fromEntries([...output.matchAll(/CAPACITY_HOOKS (\S+) (\d+) (\d+)$/gm)]
    .map(m => [m[1],{listeners:Number(m[2]), pendingTasks:Number(m[3])}]));
  assert.deepEqual(Object.keys(hooks).sort(), [...plugins].sort());
  for (const name of plugins) {
    const file = name.toLowerCase()+'.jar';
    assert.equal(hash(join(target,file)), hash(join(scratch,'plugins',file)), name+' changed during trial');
  }
  const work = Object.fromEntries([...output.match(/CAPACITY_OK (.*)/)[1].matchAll(/(\w+)=(\d+)/g)].map(m => [m[1],Number(m[2])]));
  const memMatch = output.match(/CAPACITY_MEM (.*)/);
  const memory = memMatch
    ? Object.fromEntries([...memMatch[1].matchAll(/(\w+)=(-?\d+)/g)].map(m => [m[1], Number(m[2])]))
    : undefined;
  const moves = JSON.parse(read(join(cwd,'moves.txt')));
  const traffic = clients.map(c => c.stats);
  validateWork(trial, work, moves, traffic);
  const feeders = profile === 'balanced' ? JSON.parse(read(join(cwd,'feeders.json'))) : undefined;
  if (profile === 'balanced') validateFeeders(players,ticks,feeders,work.transferred);
  const rows = read(join(cwd,'ticks.tsv')).trim().split(/\r?\n/).map(r => r.split('\t').map(Number));
  const metrics = summarize(rows, ticks);
  let samples;
  if (args.sample) {
    const raw = await run(cwd, bin('java'), [join(folder,'TickSamples.java'), 'measurement.jfr'], {log:'samples.log'});
    samples = JSON.parse(raw.match(/^\{.*\}$/m)[0]);
    console.log('Main-thread samples', samples);
  }
  console.log(engine, profile, players, 'round', round, metrics.tps.toFixed(2), 'TPS', metrics.p95ms.toFixed(2), 'p95 ms');
  const deps = {};
  for (const tree of ['libraries','plugins/LuckPerms/libs', ...(full ? ['plugins/ajLeaderboards/libs',
    'plugins/UltimateAdvancementAPI/.libs','plugins/BKCommonLib/minecraft'] : [])]) {
    const root = join(cwd,tree);
    if (!existsSync(root)) continue;
    for (const path of readdirSync(root, {recursive:true})) {
      if (!path.endsWith('.jar') || /-(remapped|relocated)\.jar$/.test(path) || path.split(sep).includes('relocated')) continue;
      const file = tree + '/' + path.split(sep).join('/');
      deps[file] = hash(join(root,path));
      if (!report.dependencies) {
        const dest = join(scratch, 'dependencies', file);
        dir(dirname(dest));
        copyFileSync(join(root,path), dest);
      }
    }
  }
  report.dependencies ??= deps;
  savePersistentDeps(deps, join(scratch, 'dependencies'));
  assert.deepEqual(deps, report.dependencies, 'Plugin dependencies changed between servers');
  assert.equal(hash(jars[engine]), builds[engine], 'Server JAR changed during suite');
  prune(cwd, ['libraries','plugins']);
  assert.ok(start && end && start.cores === end.cores);
  const hostCpu = {cores:start.cores, elapsedMs:end.time-start.time, idleMs:end.idle-start.idle};
  return {...trial, versions, hooks, work, memory, hostCpu, moves, traffic, rows, metrics, samples, feeders};
}

const builds = Object.fromEntries(servers.map(k => [k,hash(jars[k])]));
assert.equal(new Set(Object.values(builds)).size, servers.length, 'Identical server JARs');
const report = {schema:2, mode, levels, repeats, profiles, circuits, servers, builds, stack:args.stack, settle,
  sampled:!!args.sample,
  ...(args.sample ? {classifier:hash(join(folder,'TickSamples.java'))} : {}),
  ...(full ? {fullPins:hash(fullLock), fullProbe:hash(join(folder,'FullWork.java'))} : {}),
  stockApi:hash(stock), pins:hash(lock), probe:hash(join(folder,'CapacityProbe.java')), limits,
  started:new Date().toISOString(), runner:hash(join(folder,'run.mjs')), scoring:hash(join(folder,'metrics.mjs')),
  host:{cpu:cpus()[0].model, logical:availableParallelism(), os:platform(), release:release(), node:process.version,
    java:await compile(), profile:serverProfile ? hash(serverProfile) : null}, trials:[]};
const save = () => writeFileSync(join(scratch,'results.json'), JSON.stringify(report,null,2)+'\n');
save();
for (const players of levels) for (let round=1; round<=repeats; round++) {
  const order = round%2 ? servers : [...servers].reverse();
  for (const profile of profiles) for (const engine of order) {
    console.log('RUN', {players, round, profile, engine});
    const trial = await measure({...workload(mode,players), engine, profile, round, stack:args.stack, settle,
      circuits:profile === 'stress' ? circuits : undefined});
    assert.deepEqual(trial.versions, report.trials[0]?.versions ?? trial.versions);
    report.trials.push(trial);
    save();
  }
}
if (mode === 'capacity') {
  report.capacity = {};
  for (const engine of servers) for (const profile of profiles) {
    const trials = report.trials.filter(t => t.engine === engine && t.profile === profile);
    report.capacity[engine+'/'+profile] = capacity(levels, trials, repeats);
  }
  console.log(report.capacity);
} else console.log(mode + ' only. No capacity estimate.');
report.complete = true;
save();
