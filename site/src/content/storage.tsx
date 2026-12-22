import type { Article } from './types'

export default {
  path: '/wiki/storage',
  label: 'Storage',
  title: 'Storage & Compression',
  description:
    'How PillowMC accelerates packet and chunk compression with pure-Java FastDeflater HT4, optional libdeflate, automatic truncation, and online Anvil compaction.',
  intro: (
    <p className="lead">
      Standard Vanilla Anvil worlds and standard zlib network packets—just compressed 3.8× faster in pure Java
      and kept compact on disk automatically.
    </p>
  ),
  sections: [
    {
      id: 'compression',
      title: 'Packet & Chunk Compression',
      body: (
        <>
          <p>
            Minecraft compresses both network packets and Anvil <code>.mca</code> chunks with standard
            zlib/DEFLATE (or optional LZ4 region format supported by Vanilla 26.3). PillowMC gives you three
            fully compatible compressors:
          </p>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Mode</th>
                  <th>Throughput (1 CPU)</th>
                  <th>Heap alloc / pkt</th>
                  <th>Wire size vs Stock</th>
                  <th>How to select</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Mode">
                    <strong>
                      Pure-Java <code>FastDeflater</code> (Default)
                    </strong>
                  </td>
                  <td data-label="Throughput (1 CPU)">
                    <strong>6,175 pkt/s (3.22×)</strong>
                  </td>
                  <td data-label="Heap alloc / pkt">
                    <strong>21.0 B</strong> (−99.94%)
                  </td>
                  <td data-label="Wire size vs Stock">+2.80%</td>
                  <td data-label="How to select">
                    Default (<code>fast-deflate: true</code>). Zero native dependencies.
                  </td>
                </tr>
                <tr>
                  <td data-label="Mode">
                    <strong>
                      Optional native <code>libdeflate</code>
                    </strong>
                  </td>
                  <td data-label="Throughput (1 CPU)">
                    <strong>6,636 pkt/s (3.46×)</strong>
                  </td>
                  <td data-label="Heap alloc / pkt">
                    <strong>13.2 B</strong> (−99.96%)
                  </td>
                  <td data-label="Wire size vs Stock">+0.51%</td>
                  <td data-label="How to select">
                    Set <code>libdeflate-path</code> in <code>pillow.yml</code> (or{' '}
                    <code>-Dpillowmc.libdeflate</code>) + <code>--enable-native-access=ALL-UNNAMED</code>.
                  </td>
                </tr>
                <tr>
                  <td data-label="Mode">
                    <strong>JDK Exact Fallback</strong>
                  </td>
                  <td data-label="Throughput (1 CPU)">1,920 pkt/s</td>
                  <td data-label="Heap alloc / pkt">64.6 B</td>
                  <td data-label="Wire size vs Stock">0.00% (byte-exact)</td>
                  <td data-label="How to select">
                    <code>/pillow config set fast-deflate false</code>
                  </td>
                </tr>
                <tr>
                  <td data-label="Mode">Stock Spigot 26.3</td>
                  <td data-label="Throughput (1 CPU)">1,917 pkt/s</td>
                  <td data-label="Heap alloc / pkt">34,129 B</td>
                  <td data-label="Wire size vs Stock">baseline</td>
                  <td data-label="How to select">—</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p>
            Every compressed chunk and packet produced by <code>FastDeflater</code> is 100% RFC 1950 / RFC
            1951 standard zlib—any Vanilla client, Spigot server, or world editor reads it natively with zero
            conversion.
          </p>
        </>
      ),
    },
    {
      id: 'lz4',
      title: 'Choosing LZ4 for region files',
      body: (
        <>
          <p>
            To favor faster reads and writes over smaller world files, back up your world, stop the server and
            set <code>region-file-compression=lz4</code> in <code>server.properties</code>. Restart and check
            that your backup and map tools can read the new chunks.
          </p>
          <p>
            Choose <code>region-file-compression=deflate</code> for the standard format. The setting applies
            as chunks are saved, so older records can keep their previous format. Region compaction reclaims
            empty space without converting compression formats.
          </p>
        </>
      ),
    },
    {
      id: 'region-compaction',
      title: 'Anvil Region Truncation & Online Compaction',
      body: (
        <>
          <p>
            Over time, editing blocks, WorldEdit pastes, and repeated chunk saves leave empty 4 KiB "holes"
            (slack sectors) inside Anvil <code>.mca</code> files. Vanilla never reclaims internal holes until
            a chunk happens to fit them.
          </p>
          <ul>
            <li>
              <strong>Automatic trailing truncation</strong> (
              <code>settings.storage.auto-truncate-regions: true</code>): trims unused sectors at the tail of
              an <code>.mca</code> file whenever chunks shrink or move.
            </li>
            <li>
              <strong>Automatic slack-threshold compaction</strong> (
              <code>settings.storage.auto-compact-slack-percent: 25</code>): triggers crash-safe background
              defragmentation when internal waste exceeds 25% (set to <code>0</code> to disable
              auto-compaction).
            </li>
            <li>
              <strong>Manual online compaction</strong> (<code>/pillow compact [world]</code>): compacts every
              fragmented region file in the target world asynchronously while players stay online.
            </li>
          </ul>
          <div className="wiki-callout">
            <b>Crash-safe copy-and-rename</b>
            <p>
              Compaction writes a fresh sibling file, syncs it, and swaps it atomically while coordinating
              with live chunk reads and pending writes. If power is lost mid-compaction, the original{' '}
              <code>.mca</code> file remains untouched.
            </p>
          </div>
        </>
      ),
    },
    {
      id: 'damaged-chunks',
      title: 'Damaged chunks and backups',
      body: (
        <>
          <p>
            <em>Applies to the v26.4.1-rc2 generation of builds and newer.</em>
          </p>
          <p>
            If PillowMC cannot read a chunk, it copies the original region file next to itself as{' '}
            <code>r.X.Z.mca.corrupt-&lt;time&gt;</code> before anything replaces that chunk. The console logs the
            file name. Keep the copy if you want to try a repair tool or restore the area from a backup.
          </p>
          <p>
            If the copy cannot be written, for example because the disk is full, the server stops instead of
            overwriting the damaged chunk. Free some space or fix the folder permissions, then start it again.
          </p>
        </>
      ),
    },
    {
      id: 'palette-compaction',
      title: 'Palette & Disk Savings on Save',
      body: (
        <>
          <p>
            During chunk serialization, PillowMC automatically compacts over-allocated block-state palettes
            back down to their minimal bit width and uses bounded, streaming chunk NBT serialization so
            low-RAM hosts never spike heap while saving.
          </p>
        </>
      ),
    },
  ],
} satisfies Article
