import type { Article } from './types'
import { CopyBlock } from '../CopyBlock'
import data from '../data/benchmarks.json'

export default {
  path: '/wiki/tuning',
  label: 'Performance tuning',
  title: 'JVM, AOT & Raspberry Pi Tuning',
  description:
    'Tested Java 25 launch profiles for desktop servers, 512 MiB VPSes, Raspberry Pi 4 ARM64, and Java 25 AOT startup caches.',
  intro: (
    <p className="lead">
      Copy-paste Java 25 launch flags tested on real x86_64 servers, 512 MiB Linux containers, and Raspberry
      Pi 4 ARM64 hardware.
    </p>
  ),
  sections: [
    {
      id: 'standard',
      title: 'Standard Desktop / VPS (2–8 GiB) — Zero-Config Default',
      body: (
        <>
          <p>
            Across all 5 active versions (<code>26.4.1</code>, <code>26.3</code>, <code>26.2</code>,{' '}
            <code>26.1.2</code>, <code>1.21.11</code>), PillowMC automatically tunes HotSpot heap shrinkage (
            <code>MinHeapFreeRatio=5</code>, <code>MaxHeapFreeRatio=20</code>, adaptive{' '}
            <code>G1PeriodicGCInterval=2000</code> while idle — automatically relaxing to <code>25%/50%</code>{' '}
            and <code>30s</code> periodic GC when players connect, then snapping back 15 s after disconnect),
            caps Netty allocator arenas, runs Linux glibc <code>malloc_trim(0)</code>, lowers Linux background
            chunk/lighting workers to per-thread <code>nice +10</code> so the <code>Server thread</code> stays
            at <code>NI=0</code>, bounds post-tick chunk overrun to <code>5 ms</code> while players are
            online, defers DataFixerUpper until legacy NBT is encountered, initializes block-state caches in
            parallel, and automatically enables <code>-XX:+UseCompactObjectHeaders</code>,{' '}
            <code>-XX:+UseStringDeduplication</code>, bundled native <code>libdeflate v1.27</code>, and
            hash-fingerprinted JDK 25 Auto-AOT on <strong>Linux and macOS</strong> (in-place POSIX{' '}
            <code>execve()</code>; opt-in on Windows, see below). On <code>1.21.11</code>{' '}
            running Java 21, JDK 25-only flags are skipped automatically.
          </p>
          <p>
            The startup cache also speeds up world generation, and it works best when it was recorded during
            heavy generation. From the <code>v26.4.1-rc3</code> generation of builds, PillowMC notices when a
            session generated far more chunks than the cache learned from and records a new cache on the next
            launch. That one launch runs a little slower, and the old cache stays in use unless the new one is
            better.
          </p>
          <p>
            <strong>
              Omit <code>-Xms</code>
            </strong>{' '}
            so G1 can uncommit unused heap freely when idle (on <code>-Xmx2G</code>, idle committed heap
            shrinks down to <strong>92–103 MiB</strong> with <strong>69–83 MiB</strong> live heap):
          </p>
          <CopyBlock>
            {
              '# Linux / macOS / Windows / Raspberry Pi (AutoRAM + libdeflate automatic; CompactHeaders + Auto-AOT on Linux / macOS)\njava -Xmx4G -jar pillowmc-26.4.1.jar --nogui'
            }
          </CopyBlock>
          <p>
            Explicit <code>-XX:</code> flags always take precedence. Escape hatches:{' '}
            <code>-Dpillowmc.autoMemory=false</code> (disable AutoRAM), <code>-Dpillowmc.autoAot=false</code>{' '}
            (disable Auto-AOT), <code>-Dpillowmc.workerNice=0</code> (disable Linux worker{' '}
            <code>nice +10</code>, or set <code>1..19</code>), <code>-Dpillowmc.noReexec=true</code> (disable
            in-place re-exec / launcher).
          </p>
          <p>
            For heavy world generation bursts on AVX2 / AVX-512 x86_64 CPUs (+28.6% 4-player virgin flight
            chunk-gen), add the Vector API module (automatically skips AOT on JDK 25):
          </p>
          <CopyBlock>
            {'java -Xmx6G --add-modules=jdk.incubator.vector -jar pillowmc-26.4.1.jar --nogui'}
          </CopyBlock>
        </>
      ),
    },
    {
      id: 'raspberry-pi',
      title: 'Raspberry Pi 4 ARM64 & Low-RAM Hosts',
      body: (
        <>
          <p>
            PillowMC automatically reserves 1 dedicated core for the <code>Server thread</code>, sets Linux
            chunk workers to <code>nice +10</code>, caps post-tick overrun to <code>5 ms</code> when players
            are online, relaxes G1 ratios while players are connected, shrinks internal scratch pool caps when
            max heap is <code>&le; 1 GiB</code>, and enables AutoRAM + ARM64 Auto-AOT with zero extra flags.
            Below are measurements on a Raspberry Pi 4 Model B (4× Cortex-A72, Ubuntu ARM64, Temurin 25).
          </p>

          <h3>Recommended: Zero-Flag 1–2 GiB Heap (Auto-AOT · 0.97 s Warm Boot · 83–159 MiB Live Heap)</h3>
          <p>
            On Linux ARM64, plain <code>java -Xmx2G -jar pillowmc-26.4.1.jar --nogui</code> (or{' '}
            <code>-Xmx1G</code> on 2 GiB boards) automatically enables Compact Object Headers, String
            Deduplication, glibc trimming, AutoRAM, bundled ARM64 <code>libdeflate</code>,{' '}
            <code>nice +10</code> workers, and JDK 25 Auto-AOT caching on the second launch—reaching{' '}
            <strong>0.97 s warm saved-world boot</strong> (<strong>11.85 s fresh world</strong> vs Stock
            Spigot’s 51.50 s saved-world boot), <strong>83–159 MiB live heap</strong>,{' '}
            <strong>20.0 TPS</strong>, and <strong>465.3 MiB peak RSS @ 1,024 chunks</strong> on{' '}
            <code>-Xmx1G</code> (<strong>−55.5%</strong> vs Stock Spigot’s 1,046.2 MiB, <code>0.0 MiB</code>{' '}
            swap):
          </p>
          <CopyBlock>{'java -Xmx2G -jar pillowmc-26.4.1.jar --nogui'}</CopyBlock>

          <h3>Ultra-Low RAM: 512 MiB Heap (SerialGC · 397.7 MiB @ 1,024ch · 542.4 MiB Peak)</h3>
          <p>
            Ideal for 1–2 GiB Pi / micro-VPS hosts where OS headroom is tight (30.3% lower peak RSS than Stock
            Spigot’s 778.3 MiB, <code>0.0 MiB</code> swap):
          </p>
          <CopyBlock>
            {
              'MALLOC_ARENA_MAX=4 java \\\n  -Xms96M -Xmx512M \\\n  -XX:+UseSerialGC -XX:+UseCompactObjectHeaders \\\n  -XX:MinHeapFreeRatio=5 -XX:MaxHeapFreeRatio=20 \\\n  -XX:TrimNativeHeapInterval=5000 \\\n  -jar pillowmc-26.4.1.jar --nogui'
            }
          </CopyBlock>

          <div className="wiki-callout">
            <b>Raspberry Pi Vector API tip</b>
            <p>
              On ARM64 Cortex-A72 (128-bit NEON), standard mode (without{' '}
              <code>--add-modules=jdk.incubator.vector</code>) generates 625 chunks in{' '}
              <strong>37.05 s</strong> while peaking at <strong>1,042 MiB RAM</strong> (141 MiB less than
              Vector mode at 36.37 s). For 1–2 GiB Pi boards, standard mode is usually the sweet spot.
            </p>
          </div>
        </>
      ),
    },
    {
      id: 'aot',
      title: 'Java 25 AOT Startup Cache',
      body: (
        <>
          <p>
            On <strong>Linux and macOS</strong> (JDK 25+), PillowMC trains and loads a
            hash-fingerprinted JDK 25 AOT cache (<code>bundler/pillow-&lt;hash&gt;.aot</code>){' '}
            <strong>automatically</strong>—no wrapper script required (cutting desktop boot to{' '}
            <strong>0.78 s</strong> and Raspberry Pi 4 saved-world boot from 51.50 s down to{' '}
            <strong>0.97 s</strong>). Stale caches are cleaned up automatically on JAR or flag updates.
          </p>
          <p>
            On Windows this is off by default because it needs a second JVM. Enable it with{' '}
            <code>-Dpillowmc.windowsReexec=true</code> if you have memory for two heaps, and stop the server with
            the <code>stop</code> command: killing the parent process leaves the server running.
          </p>
          <p>
            If you prefer to pre-train an explicit <code>pillow.aot</code> outside your live world:
          </p>
          <ol>
            <li>
              Train a cache once in a temporary world (never touches your live world):
              <CopyBlock>
                {
                  '# Linux / macOS / Raspberry Pi\n./scripts/pillow-aot.sh --jar pillowmc-26.4.1.jar --accept-eula --heap 4G\n\n# Windows (PowerShell)\n.\\scripts\\pillow-aot.ps1 -Jar pillowmc-26.4.1.jar -AcceptEula -Heap 4G'
                }
              </CopyBlock>
            </li>
            <li>
              Launch with <code>-XX:AOTCache=pillow.aot</code>:
              <CopyBlock>
                {
                  'java -XX:+UseCompactObjectHeaders -Xms512M -Xmx4G -XX:AOTCache=pillow.aot -jar pillowmc-26.4.1.jar --nogui'
                }
              </CopyBlock>
            </li>
            <li>
              Verify in console with <code>/pillow aot</code> (or pass <code>-Xlog:aot=info</code> to confirm
              linked classes loaded).
            </li>
          </ol>
          <div className="wiki-callout">
            <b>Do not mix AOT and Vector API on JDK 25</b>
            <p>
              JDK 25 cannot archive the full boot layer when <code>--add-modules=jdk.incubator.vector</code>{' '}
              is enabled. Choose either <code>-XX:AOTCache=pillow.aot</code> for faster restarts or{' '}
              <code>jdk.incubator.vector</code> for AVX2/AVX-512 worldgen bursts. <code>/pillow doctor</code>{' '}
              and <code>/pillow aot</code> warn automatically if both are present.
            </p>
          </div>
        </>
      ),
    },
    {
      id: 'c2-profiles',
      title: 'Memory vs Compiler Profile Measurements',
      body: (
        <>
          <p>
            The tables below compare PillowMC’s standard tiered JIT, C2-only (
            <code>-XX:-TieredCompilation</code>), and tuned 512 MiB profiles on Ryzen 9 9900X across 1,024
            loaded chunks:
          </p>
          <div className="table-wrap">
            {data.compilerTables.map((group) => (
              <table key={group.title}>
                <caption>{group.title}</caption>
                <thead>
                  <tr>
                    <th>Profile</th>
                    <th>Ready</th>
                    <th>1,024 chunks</th>
                    <th>Released</th>
                  </tr>
                </thead>
                <tbody>
                  {group.rows.map((row) => (
                    <tr key={row.label}>
                      <th scope="row">{row.label}</th>
                      <td data-label="Ready">{row.ready.toFixed(2)} s</td>
                      <td data-label="1,024 chunks">{row.loaded.toFixed(2)} MiB</td>
                      <td data-label="Released">{row.released.toFixed(2)} MiB</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            ))}
          </div>
          <p>
            With 48 connected clients and seven plugins, C2-only profiles reduce process PSS slightly further
            at the cost of higher warm-up P95 tick latency—so PillowMC leaves tiered compilation enabled by
            default.
          </p>
        </>
      ),
    },
  ],
} satisfies Article
