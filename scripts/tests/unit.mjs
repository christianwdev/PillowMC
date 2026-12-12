import { delimiter } from 'node:path';
import { at, bin, classes, classpath, nativeArgs, read, requireLine, run, testPath, vector } from './harness.mjs';

const tests = {
  MobAi: /Verified 4 goal flags, callback mutations, memory expiry and attributes/,
  FlightTickets: /Verified loading tickets/,
  ParallelGeneration: /Verified support and collision shapes for [1-9]\d* states, 1000 claim cycles/,
  DensityBuffers: /Verified 1000 nested density cache lifetimes/,
  BiomeLookup: /Verified 320000 biome queries/,
  TerrainKernels: /Verified 100000 aquifer rankings and [1-9]\d* exact noise samples/,
  FeaturePlacement: /10000 modifier chains passed/,
  SculkSpread: /10000 sculk cases passed/,
  LightNotifications: /Verified 4096 local positions/,
  FlatPalette: /39 wire and 107 Anvil palette comparisons passed, including uniform copies and access conflicts, plus isolated save snapshots/,
  ChunkWrites: /Verified [1-9]\d* scheduled ticks and 12 zlib records, native=false/,
  PendingWrites: /Pending loads, scans, overwrites, cancellation, flush, reopen and deletion passed/,
  RegionFlush: /Verified 19 region flushes/
};

export function verifier(name) {
  const source = read(at('scripts/tools/Verify' + name + '.java'));
  const pkg = source.match(/^package ([\w.]+);/m);
  return (pkg ? pkg[1] + '.' : '') + 'Verify' + name;
}

export async function verify(cwd, name, pattern, args=[], flags=[], cp=testPath) {
  const output = await run(cwd, bin('java'), ['-Xmx768M', '-XX:ActiveProcessorCount=4', ...flags,
    '-cp', cp, verifier(name), ...args.map(String)], {log:name+'.log'});
  requireLine(output, pattern);
}

export function units(add) {
  for (const [name, pattern] of Object.entries(tests)) {
    const flags = name === 'TerrainKernels' ? ['-Dpillow.test.expectVector=false'] : [];
    add('unit', name, cwd => verify(cwd, name, pattern, [], flags));
  }
  add('parity', 'StockMobAi', cwd => verify(cwd, 'MobAi', tests.MobAi, [], [], [classes, classpath('stock')].join(delimiter)));
  add('unit', 'VectorKernels', cwd => verify(cwd, 'TerrainKernels', tests.TerrainKernels, [], [vector, '-Dpillow.test.expectVector=true']));
  add('native', 'NativeWrites', cwd => verify(cwd, 'ChunkWrites', /12 zlib records, native=true/, ['native'], nativeArgs));
}
