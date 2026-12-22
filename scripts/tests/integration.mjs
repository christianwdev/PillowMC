import assert from 'node:assert/strict';
import { copyFileSync, cpSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { delimiter, join } from 'node:path';
import { activeVersion, bin, candidate, classes, classpath, dir, nativeArgs, read, regionDir, requireLine, run, SALVAGE_ERRORS, scratch, server, stock } from './harness.mjs';
import { verifier, verify } from './unit.mjs';

export async function installPlugin(cwd, name) {
  const path = verifier(name).replaceAll('.', '/');
  const source = join(classes, path.slice(0, path.lastIndexOf('/')));
  const stage = dir(join(cwd, 'plugin'));
  const destination = dir(join(stage, path.slice(0, path.lastIndexOf('/'))));
  for (const file of readdirSync(source)) {
    if (file.split(/[.$]/)[0] === 'Verify' + name) copyFileSync(join(source,file), join(destination,file));
  }
  const apiVer = activeVersion.descriptor.minecraft.startsWith('1.21') ? '1.21' : '26.1';
  writeFileSync(join(stage, 'plugin.yml'), "name: Verify" + name + "\nversion: 1.0\napi-version: '" + apiVer + "'\nmain: " + verifier(name) + '\n');
  await run(cwd, bin('jar'), ['cf', join(dir(join(cwd,'plugins')), 'Verify.jar'), '-C', stage, '.']);
}

async function plugin(cwd, name, marker, jar = candidate) {
  await installPlugin(cwd, name);
  const output = await server(cwd, {
    jar, flat:name !== 'RegionAttributes', activeAnimals:name === 'ActiveMobs',
    // Manual tick loops must finish every tile, even on a cold or busy JVM.
    tileBudget:name === 'HopperBatches' ? 60000 : 50,
    flags:['-Dpillowmc.verifyRegionAttributes=true', '-Dpillow.test.expectBatch=' + (jar === candidate), '-Dpillow.test.bootstrapJar=' + jar],
    line(text, send) {
      if (name === 'RegionAttributes' && marker.test(text)) send('stop');
    }
  });
  requireLine(output, marker);
}

async function runtime(cwd) {
  const results = [];
  for (const [side, jar] of [['stock',stock],['pillow',candidate]]) {
    const work = dir(join(cwd, side));
    copyFileSync(join(scratch,'ChunkBench.jar'), join(dir(join(work,'plugins')), 'ChunkBench.jar'));
    await server(work, {jar, flags:['-Dbench.mode=runtime-parity','-Dbench.parityOut=parity.txt']});
    const hashes = read(join(work,'parity.txt')).trim().split(/\r?\n/);
    assert.equal(hashes.length, 5);
    assert.match(hashes[0], /\(found=80\/80\)$/);
    assert.match(hashes[1], /\(shapes=[1-9]\d*\)$/);
    assert.match(hashes[2], /\(hits=[1-9]\d*\)$/);
    for (const field of ['PATHFINDER','BLOCK_COLLISIONS','ENTITY_QUERIES','REDSTONE_FLUID']) {
      requireLine(hashes.join('\n'), new RegExp('^' + field + '=[0-9a-f]{64}( |$)'));
    }
    requireLine(hashes.join('\n'), /^CHUNK_PACKETS=chunk=[0-9a-f]{64} light=[0-9a-f]{64}$/);
    results.push(hashes);
  }
  assert.deepEqual(results[1], results[0], 'Runtime output differs from stock');
}

// Cross both negative chunk boundaries and a region boundary, with an existing forced chunk.
async function pregen(cwd, adaptive = false) {
  let stage = 'start';
  let verification;
  const bounds = () => [regionDir(cwd), -62499, 62493, -62493, 62499];
  let poll;
  const output = await server(cwd, {
    flags:adaptive ? [...nativeArgs, '-Dpillowmc.adaptiveDeflate=true'] : [],
    close:() => clearInterval(poll),
    line(text, send, fail) {
      if (/\[PillowMC\]|marked for force loading/i.test(text)) console.log('  ' + text);
      if (stage === 'start' && /Done \(/.test(text)) {
        stage = 'starting';
        send('forceload add -999936 999936');
        send('pillow pregen -999936 999936 1024');
        send('pillow pregen -999936 999936 48');
      } else if (stage === 'starting' && text.includes('Pregen world started: 16641 chunks')) {
        stage = 'working';
        poll = setInterval(() => send('pillow pregen status'), 250);
      } else if (stage === 'working' && /inFlight=[1-9]/.test(text)) {
        clearInterval(poll);
        stage = 'cancel';
        send('pillow pregen cancel');
      } else if (stage === 'cancel' && text.includes('Cancelled pregen job')) {
        // Cancellation acknowledges the request. The next server task releases
        // the old tickets and clears ACTIVE_JOB before accepting a new job.
        stage = 'draining';
        poll = setInterval(() => send('pillow pregen status'), 250);
        send('pillow pregen status');
      } else if (stage === 'draining' && text.includes('[PillowMC] No active pregen job.')) {
        clearInterval(poll);
        stage = 'generate';
        send('pillow pregen -999936 999936 48');
      } else if (stage === 'generate' && text.includes('Pregen world done:')) {
        assert.match(text, /done: 49 chunks/);
        stage = 'verify';
        // Read disk while the server is still running. Shutdown must not rescue a partial flush.
        verification = verify(cwd, 'Pregen', /Verified 49 FULL chunks/, bounds())
          .then(() => adaptive && verify(cwd, 'AdaptiveDeflate', /records=49 /, bounds(), nativeArgs))
          .then(() => {
            stage = 'query';
            send('forceload query -999936 999936');
          }).catch(fail);
      } else if (stage === 'query' && /marked for force loading|force loaded/i.test(text)) {
        assert.match(text, /Chunk at \[-62496, 62496\] in minecraft:overworld is marked for force loading/);
        stage = 'stop';
        send('stop');
      }
    }
  });
  await verification;
  assert.equal(stage, 'stop');
  requireLine(output, /A pregen job is already running/);
  requireLine(output, /Cancelled pregen job/);
  assert.match(output, /Cancelled pregen job\.[\s\S]*No active pregen job\.[\s\S]*Pregen world started: 49 chunks/);
  requireLine(output, /Pregen world done: 49 chunks/);
  if (adaptive) requireLine(output, /Loaded (?:bundled MIT libdeflate|external libdeflate for chunk and packet I\/O|libdeflate for Anvil chunk (?:I\/O|saves))/);
  await verify(cwd, 'Pregen', /Verified 49 FULL chunks/, bounds());
  return bounds();
}

// Both readers get an untouched snapshot, including the same entities and lighting.
// A generated replacement would invalidate the test, so inspect all 49 disk records first.
async function reload(cwd) {
  const writer = join(cwd, 'writer');
  const bounds = await pregen(writer);
  await verify(cwd, 'Pregen', /Verified all saved heightmaps for 49 chunks/,
    [...bounds, '--heights'], [], [classes, classpath('stock')].join(delimiter));
  const results = [];
  for (const [name, jar] of [['stock',stock],['pillow',candidate]]) {
    const work = dir(join(cwd, name));
    cpSync(join(writer, 'world'), join(work, 'world'), {recursive:true});
    copyFileSync(join(scratch,'ChunkBench.jar'), join(dir(join(work,'plugins')), 'ChunkBench.jar'));
    const output = await server(work, {jar, flags:['-Dbench.mode=wg-parity-exact',
      '-Dbench.wgCenterX=-62496', '-Dbench.wgCenterZ=62496', '-Dbench.wgRadius=3', '-Dbench.parityOut=reload.txt']});
    requireLine(output, /WG-PARITY-EXACT verified 49 chunks/);
    const hashes = read(join(work, 'reload.txt')).trim().split(/\r?\n/);
    const coords = hashes.filter(line => /^-?\d+,-?\d+=[a-f0-9]{64} blk=[a-f0-9]{12} lgt=[a-f0-9]{12}$/.test(line))
      .map(line => line.split('=')[0]);
    const expected = [];
    for (let x = -62499; x <= -62493; x++) for (let z = 62493; z <= 62499; z++) expected.push(x + ',' + z);
    assert.deepEqual(coords, expected);
    for (const field of ['BLOCKS','BIOMES','HEIGHTMAPS','LIGHT','BLOCKENTITIES','STRUCTURES','PACKETS','MASTER']) {
      requireLine(hashes.join('\n'), new RegExp('^' + field + '=[0-9a-f]{64}$'));
    }
    results.push(hashes);
  }
  assert.deepEqual(results[1], results[0], 'Reloaded chunks differ from stock');
}

// Damage one chunk, one entity and one POI record. The server must boot, save and stop, and keep the original bytes.
async function damagedRecords(cwd) {
  // Reads that fail while the server stops are not set aside, so wait for every expected copy first.
  const boot = (commands, {copies = 0, ...options} = {}) => {
    let started = false;
    let stopping = false;
    return server(cwd, {flat:true, ...options, line(text, send) {
      copies -= text.match(/The original file was copied to /g)?.length ?? 0;
      if (/Done \(/.test(text)) {
        started = true;
        for (const command of commands) send(command);
      }
      if (started && !stopping && copies <= 0) {
        stopping = true;
        send('save-all flush');
        send('stop');
      }
    }});
  };
  await boot(['forceload add 160 160', 'forceload add 208 160',
    'setblock 165 10 165 minecraft:diamond_block', 'summon minecraft:armor_stand 165 20 165 {NoGravity:1b}',
    'setblock 213 10 165 minecraft:diamond_block', 'setblock 214 10 165 minecraft:lectern']);

  const damaged = [];
  const regions = regionDir(cwd);
  for (const [kind, x, damage] of [
    ['region', 10, (bytes, at) => bytes.writeUInt32BE(0x0fffff01, at)], // points far past the end of the file
    ['entities', 10, (bytes, at) => bytes.fill(0x5a, (bytes.readUInt32BE(at) >>> 8) * 4096 + 5, (bytes.readUInt32BE(at) >>> 8) * 4096 + 200)],
    ['poi', 13, (bytes, at) => bytes.fill(0x5a, (bytes.readUInt32BE(at) >>> 8) * 4096 + 5, (bytes.readUInt32BE(at) >>> 8) * 4096 + 200)]
  ]) {
    const path = join(regions, '..', kind, 'r.0.0.mca');
    const bytes = readFileSync(path);
    const at = 4 * (x + 10 * 32);
    assert.notEqual(bytes.readUInt32BE(at), 0, 'No ' + kind + ' record to damage');
    damage(bytes, at);
    writeFileSync(path, bytes);
    damaged.push([kind, bytes]);
  }

  const recovered = await boot(['execute if block 165 10 165 minecraft:diamond_block run say OLD_CHUNK_KEPT',
    'execute if block 213 10 165 minecraft:diamond_block run say HEALTHY_CHUNK_KEPT',
    'setblock 165 11 165 minecraft:emerald_block'], {copies:3, allowErrorPattern:SALVAGE_ERRORS});
  assert.doesNotMatch(recovered, /OLD_CHUNK_KEPT|crash report/i);
  requireLine(recovered, /HEALTHY_CHUNK_KEPT/);
  for (const [kind, bytes] of damaged) {
    const folder = join(regions, '..', kind);
    const copies = readdirSync(folder).filter(name => name.includes('.corrupt-'));
    assert.equal(copies.length, 1, kind + ' copies: ' + copies);
    assert.ok(readFileSync(join(folder, copies[0])).equals(bytes), kind + ' copy differs from the damaged file');
  }

  const clean = await boot(['execute if block 165 11 165 minecraft:emerald_block run say REGENERATED_CHUNK_SAVED']);
  requireLine(clean, /REGENERATED_CHUNK_SAVED/);
}

export function integration(add) {
  add('server', 'DamagedRecords', damagedRecords);
  add('parity', 'Gameplay', async cwd => {
    const traces = [];
    for (const [side, jar] of [['stock',stock],['pillow',candidate]]) {
      const work = dir(join(cwd, side));
      await installPlugin(work, 'Gameplay');
      const output = await server(work, {jar, flat:true, activeAnimals:true});
      const marker = /GAMEPLAY_OK trace=[0-9a-f]+ physics=[1-9]\d* redstone=[1-9]\d* air=2/;
      requireLine(output, marker);
      traces.push(output.match(marker)[0]);
    }
    assert.equal(traces[1], traces[0], 'Gameplay callbacks or collision results differ');
  });
  add('parity', 'EntityPhysicsWave3', async cwd => {
    const hashes = [];
    for (const [side, jar] of [['stock',stock],['pillow',candidate]]) {
      const work = dir(join(cwd, side));
      await installPlugin(work, 'EntityPhysicsWave3');
      const output = await server(work, {jar, flat:true});
      const marker = /ENTITY_PHYSICS_WAVE3_OK [0-9a-f]{64}/;
      requireLine(output, marker);
      hashes.push(output.match(marker)[0]);
    }
    assert.equal(hashes[1], hashes[0], 'EntityPhysicsWave3 physics/fluid output differs from stock');
  });
  add('parity', 'AiFluidsTickLoop', async cwd => {
    const hashes = [];
    for (const [side, jar] of [['stock',stock],['pillow',candidate]]) {
      const work = dir(join(cwd, side));
      await installPlugin(work, 'AiFluidsTickLoop');
      const output = await server(work, {jar, flat:true});
      const marker = /AI_FLUIDS_TICKLOOP_OK [0-9a-f]{64}/;
      requireLine(output, marker);
      hashes.push(output.match(marker)[0]);
    }
    assert.equal(hashes[1], hashes[0], 'AiFluidsTickLoop AI/fluid/tickloop output differs from stock');
  });
  add('parity', 'CapacityWaves', async cwd => {
    const hashes = [];
    for (const [side, jar] of [['stock',stock],['pillow',candidate]]) {
      const work = dir(join(cwd, side));
      await installPlugin(work, 'CapacityWaves');
      const output = await server(work, {jar, flat:true});
      const marker = /CAPACITY_WAVES_OK [0-9a-f]{64}/;
      requireLine(output, marker);
      hashes.push(output.match(marker)[0]);
    }
    assert.equal(hashes[1], hashes[0], 'CapacityWaves output differs from stock');
  });
  add('server', 'ActiveMobs', cwd => plugin(cwd, 'ActiveMobs', /MOBS_OK count=64 ticks=30 events=1920 /));
  add('server', 'PaperApi', cwd => plugin(cwd, 'PaperApi', /PAPER_API_OK /));
  add('server', 'DeveloperApi', cwd => plugin(cwd, 'DeveloperApi', /DEVELOPER_API_OK /));
  add('server', 'StartupAndMemory', cwd => plugin(cwd, 'StartupAndMemory', /STARTUP_AND_MEMORY_OK .*govProbes=18 .*launcher=true /));
  add('server', 'LifecycleResilience', cwd => plugin(cwd, 'LifecycleResilience', /LIFECYCLE_RESILIENCE_OK /));
  add('parity', 'EventDispatch', async cwd => {
    const checksums = [];
    for (const [side, jar] of [['stock',stock],['pillow',candidate]]) {
      const work = dir(join(cwd, side));
      await installPlugin(work, 'EventDispatch');
      const output = await server(work, {jar, flat:true, flags:['-Dprobe.singleCalls=50000','-Dprobe.multiCalls=20000']});
      const marker = /EVENTS_OK singleCalls=50000 singleNs=\d+ singleBytes=\d+ multiCalls=20000 multiNs=\d+ multiBytes=\d+ checksum=([0-9a-f]+)/;
      requireLine(output, marker);
      checksums.push(output.match(marker)[1]);
    }
    assert.equal(checksums[1], checksums[0], 'EventDispatch checksum differs from stock');
  });
  add('parity', 'StockActiveMobs', cwd => plugin(cwd, 'ActiveMobs', /MOBS_OK count=64 ticks=30 events=1920 /, stock));
  add('parity', 'ChunkWrappers', async cwd => {
    const marker = /WRAPPERS_OK both modes and independent biomes/;
    await plugin(join(cwd, 'stock'), 'ChunkWrappers', marker, stock);
    await plugin(join(cwd, 'pillow'), 'ChunkWrappers', marker);
  });
  add('server', 'SaveSnapshots', cwd => plugin(cwd, 'SaveSnapshots', /SAVE_SNAPSHOTS_OK 17 reverse-order saves/));
  add('server', 'ParallelLight', cwd => plugin(cwd, 'ParallelLight', /PARALLEL_LIGHT_OK 24576 cells/));
  add('server', 'ChunkSender', cwd => plugin(cwd, 'ChunkSender', /SENDER_OK 500 batches/));
  add('server', 'HopperEvents', cwd => plugin(cwd, 'HopperEvents', /HOPPER_CHECK_OK/));
  add('server', 'HopperBatches', cwd => plugin(cwd, 'HopperBatches', /BATCH_CHECK_OK 5241\b/));
  add('parity', 'StockHopperEvents', cwd => plugin(cwd, 'HopperEvents', /HOPPER_CHECK_OK/, stock));
  add('parity', 'StockHopperBatches', cwd => plugin(cwd, 'HopperBatches', /BATCH_CHECK_OK 5241\b/, stock));
  add('server', 'RegionAttributes', cwd => plugin(cwd, 'RegionAttributes', /Verified [1-9]\d* region attribute queries/));
  add('server', 'Pregen', cwd => pregen(cwd));
  add('parity', 'Reload', reload);
  add('parity', 'Runtime', runtime);
  add('native', 'AdaptiveDeflate', cwd => pregen(cwd, true));
}
