#!/usr/bin/env node
// Checks that the committed native libraries match a fresh build of native/pillow-simd.
// Usage: node scripts/verify-native.mjs <folder with the fresh build>
import { readFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const LIBRARIES = [
  'windows-x86_64/pillow_simd.dll',
  'linux-x86_64/libpillow_simd.so',
  'linux-aarch64/libpillow_simd.so',
  'macos-aarch64/libpillow_simd.dylib',
];

/** Clears the fields that change with every build: the PE timestamp, and the Mach-O UUID and signature. */
export function normalizeLibrary(input) {
  const bytes = Buffer.from(input);
  if (bytes.toString('latin1', 0, 2) === 'MZ') {
    bytes.fill(0, bytes.readUInt32LE(0x3c) + 8, bytes.readUInt32LE(0x3c) + 12);
  } else if (bytes.readUInt32LE(0) === 0xfeedfacf) {
    let at = 32;
    for (let left = bytes.readUInt32LE(16); left > 0; --left) {
      const command = bytes.readUInt32LE(at);
      const size = bytes.readUInt32LE(at + 4);
      if (command === 0x1b) bytes.fill(0, at + 8, at + 24);
      if (command === 0x1d) {
        const start = bytes.readUInt32LE(at + 8);
        bytes.fill(0, start, start + bytes.readUInt32LE(at + 12));
      }
      at += size;
    }
  }
  return bytes;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  if (!process.argv[2]) throw new Error('Usage: node scripts/verify-native.mjs <folder with the fresh build>');
  const committed = fileURLToPath(new URL('../common/src/main/resources/META-INF/pillow-native/', import.meta.url));
  for (const library of LIBRARIES) {
    const same = normalizeLibrary(readFileSync(join(committed, library)))
      .equals(normalizeLibrary(readFileSync(join(process.argv[2], library))));
    console.log(library + (same ? ' matches its source' : ' DIFFERS from a fresh build'));
    if (!same) process.exitCode = 1;
  }
}
