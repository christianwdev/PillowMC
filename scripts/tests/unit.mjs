import assert from 'node:assert/strict';
import { delimiter, join } from 'node:path';
import { at, bin, classes, classpath, nativeArgs, read, requireLine, run, SALVAGE_ERRORS, testPath, vector } from './harness.mjs';

// The audit also makes a backup fail.
const auditErrors = new RegExp(SALVAGE_ERRORS.source + /|ERROR\]: Failed to read entities of chunk \[0, 0\]\. The stored record is kept|ERROR\]: (?:Error reading|Unable to set aside unreadable) data of chunk \[0, 0\]|ERROR\]: Error reading chunk \[0, 0\] data from disk/.source);

const tests = {
  ChunkIoWorldgenAudit: /CHUNK_IO_WORLDGEN_AUDIT_OK/,
  MobAi: /Verified 4 goal flags, callback mutations, memory expiry and attributes/,
  FlightTickets: /Verified loading tickets/,
  ParallelGeneration: /Verified support and collision shapes for [1-9]\d* states, 1000 claim cycles/,
  DensityBuffers: /Verified 1000 nested density cache lifetimes/,
  BiomeLookup: /Verified 320000 biome queries/,
  TerrainKernels: /Verified 100000 aquifer rankings and [1-9]\d* exact noise samples/,
  FeaturePlacement: /10000 modifier chains passed/,
  SculkSpread: /10000 sculk cases passed/,
  LightNotifications: /Verified 4096 local positions/,
  LightPackets: /Verified 1024 filtered light packets and 2000 concurrent snapshots, 256 void reload orders/,
  VarInts: /Verified 827800 VarInts across five buffer types and 15 partial writes/,
  SurfaceRules: /Verified 672000 surface gradient decisions with two random factories/,
  PacketCompression: /Verified 1200 compression cases, limit and pipeline removal, exact=false/,
  FastDeflate: /FAST_DEFLATE_OK fuzz=[1-9]\d* nativeCrossCheck=(true|false)/,
  NativeIoCrypto: /NATIVE_IO_CRYPTO_OK simd=native-\S+ bundledLibdeflate=true hwAes=(true|false) aesCases=\d+/,
  FlatPalette: /39 wire and 107 Anvil palette comparisons passed, including uniform copies and access conflicts, plus isolated save snapshots/,
  ChunkWrites: /Verified [1-9]\d* scheduled ticks and 12 zlib records, native=(true|false)/,
  PendingWrites: /Pending loads, scans, overwrites, cancellation, flush, reopen and deletion passed/,
  RegionFlush: /Verified 19 region flushes/,
  WorldgenScaling: /WORLDGEN_SCALING_OK/,
  WorldgenCpuBreakthroughs: /WORLDGEN_CPU_OK [0-9a-f]{64}/,
  StreamingChunkNbt: /STREAMING_CHUNK_NBT_OK/,
  GameplayPhysicsAudit: /GAMEPLAY_PHYSICS_AUDIT_OK 19_suites_passed/,
  SafetyHardening: /SAFETY_HARDENING_OK 17_suites_passed/
};

export function verifier(name) {
  const source = read(at('scripts/tools/Verify' + name + '.java'));
  const pkg = source.match(/^package ([\w.]+);/m);
  return (pkg ? pkg[1] + '.' : '') + 'Verify' + name;
}

export async function verify(cwd, name, pattern, args=[], flags=[], cp=testPath) {
  const output = await run(cwd, bin('java'), ['-Xmx768M', '-XX:-OmitStackTraceInFastThrow', '-XX:ActiveProcessorCount=4', ...flags,
    '-cp', cp, verifier(name), ...args.map(String)], {log:name+'.log',
      allowErrorPattern:name === 'ChunkIoWorldgenAudit' ? auditErrors : undefined});
  requireLine(output, pattern);
  return output;
}

export function units(add) {
  for (const [name, pattern] of Object.entries(tests)) {
    const requireHwAes = name === 'NativeIoCrypto' && process.arch === 'x64' && process.env.PILLOW_ALLOW_NO_HW_AES !== '1';
    const flags = name === 'TerrainKernels' ? ['-Dpillow.test.expectVector=false']
      : name === 'PacketCompression' ? ['-Dpillow.test.fastDeflate=true']
      : requireHwAes ? ['-Dpillow.test.requireHwAes=true'] : [];
    const expected = requireHwAes
      ? /NATIVE_IO_CRYPTO_OK simd=native-\S+ bundledLibdeflate=true hwAes=true aesCases=[1-9]\d*/
      : pattern;
    add('unit', name, cwd => verify(cwd, name, expected, [], flags));
  }
  add('unit', 'LightingConcurrencyAudit', async cwd => {
    await verify(cwd, 'LightingConcurrencyAudit', /LIGHTING_CONCURRENCY_OK workers=3/, [], ['-Dmax.bg.threads=3']);
    // With five active processors, Util reserves one and hits the old four-worker threshold.
    await verify(join(cwd, 'saturated'), 'LightingConcurrencyAudit', /SATURATION_OK workers=4/,
      ['saturation'], ['-XX:ActiveProcessorCount=5']);
    // Override the four-worker cap for the verifier's 768 MiB heap.
    await verify(join(cwd, 'parallel'), 'LightingConcurrencyAudit', /PARALLEL_LAYERS_OK workers=9/,
      ['parallel'], ['-XX:ActiveProcessorCount=10', '-Dmax.bg.threads=9']);
  });
  add('parity', 'LegacyBlocks', async cwd => {
    const pattern = /LEGACY_OK \d+ [0-9a-f]{64}/;
    for (const order of ['early', 'late']) {
      const stock = await verify(join(cwd, order, 'stock'), 'LegacyBlocks', pattern, [order], [], [classes, classpath('stock')].join(delimiter));
      const pillow = await verify(join(cwd, order, 'pillow'), 'LegacyBlocks', pattern, [order]);
      assert.equal(pillow.match(pattern)[0], stock.match(pattern)[0]);
    }
  });
  for (const [name, pattern] of [
    ['StateTransitions', /TRANSITIONS_OK \d+ \d+ \d+ [0-9a-f]{64}/],
    ['Geometry', /GEOMETRY_OK \d+ [0-9a-f]{64}/],
    ['TickQueues', /TICK_QUEUES_OK [1-9]\d* [0-9a-f]{64}/],
    ['CoreStructures', /CORE_STRUCTURES_OK [0-9a-f]{64}/],
    ['SpawningAndEvents', /SPAWNING_EVENTS_OK [0-9a-f]{64}/],
    ['MultiplayerScaling', /MULTIPLAYER_SCALING_OK [0-9a-f]{64}/],
    ['AiPathPhysics', /AI_PATH_PHYSICS_OK [0-9a-f]{64}/],
    ['RecipesHoppersTicks', /RECIPES_HOPPERS_TICKS_OK [0-9a-f]{64}/],
    ['NetworkCraftBukkit', /NETWORK_CRAFTBUKKIT_OK [0-9a-f]{64}/],
    ['WorldgenAndIO', /WORLDGEN_IO_OK [0-9a-f]{64}/],
  ]) {
    add('parity', name, async cwd => {
      const stock = await verify(join(cwd, 'stock'), name, pattern, [], [], [classes, classpath('stock')].join(delimiter));
      const pillow = await verify(join(cwd, 'pillow'), name, pattern);
      assert.equal(pillow.match(pattern)[0], stock.match(pattern)[0]);
    });
  }
  add('parity', 'Movement', async cwd => {
    const pattern = /MOVEMENT_OK [0-9a-f]{64}/;
    const stock = await verify(join(cwd, 'stock'), 'Movement', pattern, [], [], [classes, classpath('stock')].join(delimiter));
    const pillow = await verify(join(cwd, 'pillow'), 'Movement', pattern);
    assert.equal(pillow.match(pattern)[0], stock.match(pattern)[0]);
  });
  add('parity', 'StockMobAi', cwd => verify(cwd, 'MobAi', tests.MobAi, [], [], [classes, classpath('stock')].join(delimiter)));
  add('parity', 'StockLightPackets', cwd => verify(cwd, 'LightPackets', tests.LightPackets, [], [], [classes, classpath('stock')].join(delimiter)));
  add('parity', 'StockVarInts', cwd => verify(cwd, 'VarInts', tests.VarInts, [], [], [classes, classpath('stock')].join(delimiter)));
  add('parity', 'StockPacketCompression', cwd => verify(cwd, 'PacketCompression', /Verified 1200 compression cases, limit and pipeline removal, exact=true/, [], ['-Dpillow.test.stock=true'], [classes, classpath('stock')].join(delimiter)));
  add('unit', 'VectorKernels', async cwd => {
    const flags = [vector, '-Dpillow.test.expectVector=true'];
    const output = await verify(cwd, 'TerrainKernels', tests.TerrainKernels, [], flags);
    const lanes = Number(output.match(/Noise vector lanes: (\d+)/)?.[1]);
    assert.ok(lanes > 0, 'Missing preferred vector width');
    // Also exercise narrower loops on wide hosts without changing the other server tests.
    for (const bytes of [32, 16]) {
      if (lanes * 4 <= bytes) continue;
      const run = await verify(join(cwd, 'max-' + bytes), 'TerrainKernels', tests.TerrainKernels, [],
        [...flags, '-XX:MaxVectorSize=' + bytes]);
      assert.ok(Number(run.match(/Noise vector lanes: (\d+)/)?.[1]) * 4 <= bytes);
    }
  });
  add('native', 'NativeWrites', cwd => verify(cwd, 'ChunkWrites', /12 zlib records, native=true/, ['native'], nativeArgs));
  add('unit', 'ChunkWritesFallback', cwd => verify(cwd, 'ChunkWrites', /12 zlib records, native=false/, ['java'], ['-Dpillowmc.nativeSimd=false']));
  add('native', 'NativeFastDeflate', cwd => verify(cwd, 'FastDeflate', /FAST_DEFLATE_OK fuzz=[1-9]\d* nativeCrossCheck=true/, ['10000'], nativeArgs));
  add('unit', 'PacketJdkExact', cwd => verify(cwd, 'PacketCompression', /Verified 1200 compression cases, limit and pipeline removal, exact=true/,
    [], ['-Dpillowmc.fastDeflate=false', '-Dpillowmc.nativePackets=false']));
  add('unit', 'PacketFallback', cwd => verify(cwd, 'PacketCompression', /Verified 1200 compression cases, limit and pipeline removal, exact=true/,
    [], ['-Dpillowmc.nativePackets=true', '-Dpillowmc.fastDeflate=false', '-Dpillowmc.nativeSimd=false']));
  add('native', 'NativePackets', cwd => verify(cwd, 'PacketCompression', /1200 compression cases, limit and pipeline removal, exact=false/,
    [], [...nativeArgs, '-Dpillowmc.nativePackets=true', '-Dpillowmc.fastDeflate=false', '-Dpillow.test.nativePackets=true']));
}
