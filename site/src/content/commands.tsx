import type { Article } from './types'
import { CopyBlock } from '../CopyBlock'

export default {
  path: '/wiki/commands',
  label: 'Commands',
  title: 'Commands & Permissions',
  description:
    'Complete reference for all /pillow admin commands, diagnostics tools, live config editing, region compaction, pregeneration, and permissions.',
  intro: (
    <p className="lead">
      PillowMC ships a built-in <code>/pillow</code> (alias <code>/pillowmc</code>) command suite with
      permission-gated tab completion for live diagnostics, configuration, compaction, and pregeneration.
    </p>
  ),
  sections: [
    {
      id: 'command-table',
      title: 'All Subcommands',
      body: (
        <>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Command</th>
                  <th>Permission</th>
                  <th>What it does</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Command">
                    <code>/pillow status</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.status</code>
                  </td>
                  <td data-label="What it does">
                    Live TPS (1m/5m/15m), completed-tick MSPT (avg / p50 / p95 / p99 / max), heap &amp;
                    off-heap memory, GC totals, loaded chunks/entities, and active settings.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow worlds [world]</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.status</code>
                  </td>
                  <td data-label="What it does">
                    Per-world loaded chunks, force-loaded chunks (zero-load NMS count), players,
                    view/simulation distance, and top entity types when a world is specified.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow plugins [plugin]</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.status</code>
                  </td>
                  <td data-label="What it does">
                    Live plugin inspector reporting enabled state, registered event listeners, pending
                    sync/async tasks, active async workers, classloader, dependencies, and commands.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow memory</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.status</code>
                  </td>
                  <td data-label="What it does">
                    Detailed breakdown of heap pools (Eden, Survivor, Old Gen), Metaspace, Code Cache,
                    direct/mapped NIO buffers, GC pause stats, and low-RAM status.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow doctor</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.status</code>
                  </td>
                  <td data-label="What it does">
                    Automated health check verifying Java 25+, <code>CompactObjectHeaders</code>, AOT vs
                    Vector API conflicts, heap headroom, MSPT spikes, low-RAM flags, and{' '}
                    <code>pillow.yml</code> warnings.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow config [list|get|set]</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.config</code>
                  </td>
                  <td data-label="What it does">
                    Inspect effective values, defaults, reload rules, and <code>-Dpillowmc.*</code>{' '}
                    overrides—or live-update and atomically save settings off-thread.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow dump</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.dump</code>
                  </td>
                  <td data-label="What it does">
                    Asynchronously writes a shareable, secret-redacted diagnostics report to{' '}
                    <code>pillow-dumps/pillow-dump-*.txt</code> for bug reports and support.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow reload</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.reload</code>
                  </td>
                  <td data-label="What it does">
                    Asynchronously hot-reloads <code>pillow.yml</code> off the main thread in FIFO order;
                    preserves previous settings on YAML syntax errors.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow aot</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.status</code>
                  </td>
                  <td data-label="What it does">
                    Checks Java 25 AOT Cache launch status, detects Vector API conflicts, and prints one-time
                    setup commands.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow compact [world]</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.compact</code>
                  </td>
                  <td data-label="What it does">
                    Crash-safely defragments Anvil <code>.mca</code> region files asynchronously without
                    blocking live chunk reads or saves.
                  </td>
                </tr>
                <tr>
                  <td data-label="Command">
                    <code>/pillow pregen &lt;cx&gt; &lt;cz&gt; &lt;radius&gt; [world]</code>
                    <br />
                    <code>/pillow pregen status | cancel</code>
                  </td>
                  <td data-label="Permission">
                    <code>pillowmc.pregen</code>
                  </td>
                  <td data-label="What it does">
                    Bounded-memory, tiled async chunk pregenerator with live ETA updates. Cancellation
                    preserves generated chunks and existing force-loaded tickets.
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </>
      ),
    },
    {
      id: 'permissions',
      title: 'Permissions',
      body: (
        <>
          <ul>
            <li>
              <code>pillowmc.admin</code> — grants access to every <code>/pillow</code> subcommand (default:
              operators / console).
            </li>
            <li>
              <code>pillowmc.status</code> — allows <code>status</code>, <code>worlds</code>,{' '}
              <code>plugins</code>, <code>memory</code>, <code>doctor</code>, and <code>aot</code> (read-only
              diagnostics).
            </li>
            <li>
              <code>pillowmc.config</code> — allows <code>/pillow config list | get | set</code>.
            </li>
            <li>
              <code>pillowmc.reload</code> — allows <code>/pillow reload</code>.
            </li>
            <li>
              <code>pillowmc.dump</code> — allows <code>/pillow dump</code>.
            </li>
            <li>
              <code>pillowmc.compact</code> — allows <code>/pillow compact</code>.
            </li>
            <li>
              <code>pillowmc.pregen</code> — allows <code>/pillow pregen</code>.
            </li>
          </ul>
        </>
      ),
    },
    {
      id: 'safe-dumps',
      title: 'Sanitized Diagnostics Dumps (/pillow dump)',
      body: (
        <>
          <div className="wiki-callout">
            <b>Safe to share in bug reports</b>
            <p>
              Before writing <code>pillow-dumps/pillow-dump-*.txt</code>, PillowMC automatically redacts
              sensitive JVM flags (passwords, tokens, secrets, API keys, auth headers), embedded URL userinfo
              (<code>user:pass@host</code>), and credential-bearing URL query/fragment/JDBC parameters (
              <code>?password=…</code>, <code>;password=…</code>, <code>#token=…</code>).
            </p>
          </div>
          <p>
            The snapshot is captured cleanly on the server thread and written asynchronously on a background
            worker so generating a dump never causes a tick spike.
          </p>
        </>
      ),
    },
    {
      id: 'workflows',
      title: 'Common Admin Workflows',
      body: (
        <>
          <h3>Diagnosing a lag spike</h3>
          <CopyBlock>
            {
              '/pillow doctor\n/pillow status\n/pillow worlds world\n/pillow config set slow-tick-warning-ms 100'
            }
          </CopyBlock>
          <h3>Pre-generating a 5,000-block survival map</h3>
          <CopyBlock>{'/pillow pregen 0 0 5000 world\n/pillow pregen status'}</CopyBlock>
          <h3>Reclaiming disk space after heavy building/WorldEdit</h3>
          <CopyBlock>{'/pillow compact world'}</CopyBlock>
        </>
      ),
    },
  ],
} satisfies Article
