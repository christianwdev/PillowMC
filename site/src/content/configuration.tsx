import type { Article } from './types'
import { CopyBlock } from '../CopyBlock'

export default {
  path: '/wiki/configuration',
  label: 'Configuration',
  title: 'Configuration (pillow.yml)',
  description:
    'Complete reference for all 16 pillow.yml v2 settings, defaults, live hot-reloading, atomic saves, and -Dpillowmc.* JVM overrides.',
  intro: (
    <p className="lead">
      PillowMC automatically creates <code>pillow.yml</code> (schema v2) next to <code>spigot.yml</code>.
      Every default preserves strict Vanilla and Spigot gameplay parity.
    </p>
  ),
  sections: [
    {
      id: 'how-it-works',
      title: 'Precedence, Atomic Saves & Hot Reload',
      body: (
        <>
          <ul>
            <li>
              <strong>JVM flags win:</strong> Explicit <code>-Dpillowmc.*</code> system properties always take
              precedence over <code>pillow.yml</code> so launch scripts, Docker containers, and benchmarks
              stay deterministic.
            </li>
            <li>
              <strong>Live editing:</strong> Use <code>/pillow config list</code>,{' '}
              <code>/pillow config get &lt;key&gt;</code>, and{' '}
              <code>/pillow config set &lt;key&gt; &lt;value&gt;</code> to inspect or edit settings in-game or
              from console. You can use either the full path or the short leaf name (for example{' '}
              <code>slow-tick-warning-ms</code>).
            </li>
            <li>
              <strong>Crash-safe atomic persistence:</strong> Every config save writes to a sibling temporary
              file and replaces <code>pillow.yml</code> atomically (with backup-and-restore protection if a
              filesystem does not support atomic moves). If persistence fails, the previous settings and
              existing YAML stay intact.
            </li>
            <li>
              <strong>Non-blocking FIFO I/O:</strong> Both <code>/pillow config set</code> and{' '}
              <code>/pillow reload</code> run asynchronously in strict submission order on a dedicated
              background thread so disk I/O never stalls the tick loop.
            </li>
            <li>
              <strong>Validation warnings:</strong> Out-of-range numbers are clamped safely and surfaced in
              both the console log and <code>/pillow doctor</code>.
            </li>
          </ul>
        </>
      ),
    },
    {
      id: 'all-settings',
      title: 'Complete Settings Reference (16 Keys)',
      body: (
        <>
          <div className="table-wrap">
            <table className="settings">
              <thead>
                <tr>
                  <th>
                    Key (<code>settings.*</code>)
                  </th>
                  <th>Type &amp; Default</th>
                  <th>Reload</th>
                  <th>JVM Property</th>
                  <th>Description</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>compression.fast-deflate</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>boolean</code> · <code>true</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.fastDeflate</code>
                  </td>
                  <td data-label="Description">
                    Enable PillowMC’s pure-Java HT4 <code>FastDeflater</code> (~3.8× faster than JDK Deflater,
                    zero native deps). Set <code>false</code> for byte-exact JDK output.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>compression.packet-deflate-level</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>int(-1..9)</code> · <code>-1</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.packetDeflateLevel</code>
                  </td>
                  <td data-label="Description">
                    Network packet compression level (<code>-1</code>=auto-tiered L1/L4/L6 for native{' '}
                    <code>libdeflate</code> or L6 for <code>FastDeflater</code>, <code>0</code>=store,{' '}
                    <code>1..9</code>=fixed).
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>compression.chunk-deflate-level</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>int(-1..9)</code> · <code>-1</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.deflateLevel</code>
                  </td>
                  <td data-label="Description">
                    Anvil chunk zlib compression level (<code>-1</code>=default, <code>0..9</code>).
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>compression.adaptive-chunk-deflate</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>boolean</code> · <code>false</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.adaptiveDeflate</code>
                  </td>
                  <td data-label="Description">
                    Adapt chunk compression effort automatically based on payload compressibility.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>compression.native-packets</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>boolean</code> · <code>true</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.nativePackets</code>
                  </td>
                  <td data-label="Description">
                    Use bundled native MIT <code>libdeflate</code> for network packet compression and
                    decompression when available.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>compression.libdeflate-path</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>string</code> · <code>""</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill warn">Restart · File only</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.libdeflate</code>
                  </td>
                  <td data-label="Description">
                    Absolute path to native <code>libdeflate</code> shared library. Blocked from{' '}
                    <code>/pillow config set</code> to preserve the native-code trust boundary; edit{' '}
                    <code>pillow.yml</code> on disk or pass <code>-Dpillowmc.libdeflate</code>.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>worldgen.serial-features</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>boolean</code> · <code>false</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill warn">Restart</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.serialFeatures</code>
                  </td>
                  <td data-label="Description">
                    Serialize feature decoration across chunks for strict ordering. Latched at startup so
                    reload cannot race in-flight worldgen workers.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>worldgen.parallel-lighting</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>boolean</code> · <code>true</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.parallelLighting</code>
                  </td>
                  <td data-label="Description">
                    Use PillowMC’s parallel chunk lighting worker during generation.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>worldgen.high-core-scaling</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>boolean</code> · <code>false</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill warn">Restart</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.highCoreScaling</code>
                  </td>
                  <td data-label="Description">
                    Opt-in worker and pregen tile scaling for dedicated 32+ CPU servers with at least 4 GiB heap
                    (raises default worker cap from 20 up to 64 and auto pregen tiles up to 32). Off by default so
                    desktop and low-RAM hosts keep lean memory usage.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>networking.tick-packet-batching</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>boolean</code> · <code>true</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.tickPacketBatching</code>
                  </td>
                  <td data-label="Description">
                    Coalesce per-tick outbound packet writes to cut Netty event-loop overhead while preserving
                    FIFO ordering and listener barriers.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>storage.auto-truncate-regions</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>boolean</code> · <code>true</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.autoTruncateRegions</code>
                  </td>
                  <td data-label="Description">
                    Automatically trim trailing unused sectors when saving Anvil <code>.mca</code> files.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>storage.auto-compact-slack-percent</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>int(0..90)</code> · <code>25</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.autoCompactSlackPercent</code>
                  </td>
                  <td data-label="Description">
                    Minimum internal fragmentation slack percentage before online region auto-compaction
                    triggers (<code>0</code>=disabled).
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>storage.parallel-region-io-threads</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>int(1..8)</code> · <code>1</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill warn">Restart</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.parallelRegionIoThreads</code>
                  </td>
                  <td data-label="Description">
                    Opt-in sharded parallel Anvil <code>.mca</code> region writer threads per dimension
                    (<code>1</code>=default single-threaded, <code>2..8</code>=per-region FIFO shards for high-core
                    NVMe hosts).
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>storage.region-batch-size</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>int(16..1024)</code> · <code>128</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.regionBatchSize</code>
                  </td>
                  <td data-label="Description">
                    Maximum same-region chunks coalesced into one single-header <code>.mca</code> write batch
                    (<code>16..1024</code>, default <code>128</code>).
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>pregen.max-in-flight-tiles</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>int(0..16)</code> · <code>0</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.pregenMaxInFlightTiles</code>
                  </td>
                  <td data-label="Description">
                    Concurrent pregeneration tiles for <code>/pillow pregen</code> (<code>0</code>=auto based
                    on CPU count, max <code>16</code>).
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>pregen.progress-interval-seconds</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>int(1..300)</code> · <code>2</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.pregenProgressIntervalSeconds</code>
                  </td>
                  <td data-label="Description">
                    Seconds between <code>/pillow pregen</code> progress and ETA messages.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>memory.idle-scratch-sweep-ticks</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>int(20..6000)</code> · <code>20</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.idleScratchSweepTicks</code>
                  </td>
                  <td data-label="Description">
                    Server ticks between sweeps that release idle worker scratch buffers to keep RAM low.
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>diagnostics.slow-tick-warning-ms</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>int(0..60000)</code> · <code>0</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.slowTickWarningMs</code>
                  </td>
                  <td data-label="Description">
                    Log a rate-limited console warning whenever a single tick exceeds this many milliseconds (
                    <code>0</code>=disabled; try <code>100</code> to spot lag spikes).
                  </td>
                </tr>
                <tr>
                  <td data-label="Key (settings.*)">
                    <code>diagnostics.startup-summary</code>
                  </td>
                  <td data-label="Type &amp; Default">
                    <code>boolean</code> · <code>true</code>
                  </td>
                  <td data-label="Reload">
                    <span className="pill">Hot</span>
                  </td>
                  <td data-label="JVM Property">
                    <code>-Dpillowmc.startupSummary</code>
                  </td>
                  <td data-label="Description">
                    Print a 1-line runtime summary (Java version, heap, deflate mode, CompactObjectHeaders,
                    AOT, Vector API) once startup finishes.
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </>
      ),
    },
    {
      id: 'example-yaml',
      title: 'Default pillow.yml Example',
      body: (
        <>
          <CopyBlock>
            {
              "config-version: 2\nsettings:\n  compression:\n    fast-deflate: true\n    packet-deflate-level: -1\n    chunk-deflate-level: -1\n    adaptive-chunk-deflate: false\n    native-packets: true\n    libdeflate-path: ''\n  worldgen:\n    serial-features: false\n    parallel-lighting: true\n  networking:\n    tick-packet-batching: true\n  storage:\n    auto-truncate-regions: true\n    auto-compact-slack-percent: 25\n  pregen:\n    max-in-flight-tiles: 0\n    progress-interval-seconds: 2\n  memory:\n    idle-scratch-sweep-ticks: 20\n  diagnostics:\n    slow-tick-warning-ms: 0\n    startup-summary: true"
            }
          </CopyBlock>
        </>
      ),
    },
  ],
} satisfies Article
