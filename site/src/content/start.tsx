import type { Article } from './types'
import { CopyBlock } from '../CopyBlock'
import { Link } from 'react-router'

export default {
  path: '/wiki',
  label: 'Getting started',
  title: 'Getting Started',
  description:
    'Get started with PillowMC for Minecraft 26.4.1 through 26.1.2 and 1.21.11, including requirements, safe Spigot migration checklist, first-boot setup, and documentation index.',
  intro: (
    <p className="lead">
      Replace Stock Spigot with PillowMC in under five minutes. Keep your worlds, <code>spigot.yml</code>, and
      Bukkit plugins.
    </p>
  ),
  sections: [
    {
      id: 'requirements',
      title: 'Requirements & Supported Versions',
      body: (
        <>
          <ul>
            <li>
              <strong>
                Minecraft <code>26.4.1</code> (default), <code>26.3</code>, <code>26.2</code>,{' '}
                <code>26.1.2</code>:
              </strong>{' '}
              <strong>Java 25 or newer</strong> (Adoptium Temurin 25 JDK/JRE recommended on Linux, Windows,
              macOS, and ARM64 Raspberry Pi).
            </li>
            <li>
              <strong>
                Minecraft <code>1.21.11</code>:
              </strong>{' '}
              <strong>Java 21 or newer</strong> (automatically guards Java 25-only JVM flags when booting on
              JDK 21).
            </li>
            <li>
              <strong>Memory:</strong> <code>512 MiB</code> minimum heap for small / Raspberry Pi hosts,{' '}
              <code>2–4 GiB</code> for typical friend servers, <code>4–8 GiB</code> for busy plugin survival
              servers.
            </li>
          </ul>
        </>
      ),
    },
    {
      id: 'quick-start',
      title: 'Quick Start',
      body: (
        <>
          <ol>
            <li>
              Download the latest PillowMC JAR for your Minecraft version from{' '}
              <Link to="/#downloads">Downloads</Link> (or build from source via the{' '}
              <Link to="/wiki/developers#build">Developers guide</Link>).
            </li>
            <li>
              Place the JAR in your server directory. For these examples, rename it to{' '}
              <code>pillowmc-26.4.1.jar</code> or replace the filename with the one you downloaded.
            </li>
            <li>
              Choose the command for your platform. Omit <code>-Xms</code> so AutoRAM can shrink the idle
              heap. On Linux and macOS, JDK 25+ enables compact headers, string deduplication, and AOT caching
              automatically.
              <CopyBlock>
                {
                  '# Linux / macOS / Raspberry Pi (zero extra flags needed)\njava -Xmx4G -jar pillowmc-26.4.1.jar --nogui\n\n# Windows on Java 25+ (optional explicit compact headers)\njava -XX:+UseCompactObjectHeaders -Xmx4G -jar pillowmc-26.4.1.jar --nogui\n\n# Minecraft 1.21.11 on Java 21\njava -Xmx4G -jar pillowmc-1.21.11.jar --nogui'
                }
              </CopyBlock>
            </li>
            <li>
              Accept <code>eula.txt</code> if this is a brand-new server folder, then start again.
            </li>
            <li>
              Once the server prints <code>[PillowMC] Ready on Java ...</code>, run{' '}
              <code>/pillow doctor</code> and <code>/pillow plugins</code> in console to verify your JVM
              flags, memory headroom, plugins, and <code>pillow.yml</code> settings.
            </li>
          </ol>
        </>
      ),
    },
    {
      id: 'migration',
      title: 'Migrating from Stock Spigot',
      body: (
        <>
          <div className="wiki-callout">
            <b>Always back up first</b>
            <p>
              PillowMC is designed for 100% world and plugin compatibility, but you should always back up your
              world folders and plugin databases before upgrading any server JAR.
            </p>
          </div>
          <ol>
            <li>
              For this 26.4.1 example, stop your Stock Spigot server cleanly with <code>stop</code>.
            </li>
            <li>
              Copy your entire server folder (<code>world/</code>, <code>world_nether/</code>,{' '}
              <code>world_the_end/</code>, <code>plugins/</code>, configs) to a backup location.
            </li>
            <li>
              Replace your Spigot JAR with <code>pillowmc-26.4.1.jar</code>. Keep your existing{' '}
              <code>server.properties</code>, <code>bukkit.yml</code>, <code>spigot.yml</code>, and{' '}
              <code>plugins/</code> folder untouched.
            </li>
            <li>
              Start the server. PillowMC automatically generates <code>pillow.yml</code> (v2) with strict
              Vanilla/Spigot parity defaults.
            </li>
            <li>
              Run <code>/pillow doctor</code> and <code>/pillow status</code> to verify tick times and plugin
              startup.
            </li>
          </ol>
        </>
      ),
    },
    {
      id: 'next-steps',
      title: 'Where to go next',
      body: (
        <>
          <ul>
            <li>
              <Link to="/wiki/configuration">Configuration (pillow.yml)</Link> — inspect all 16 settings, live
              hot-reload rules, and <code>-Dpillowmc.*</code> overrides.
            </li>
            <li>
              <Link to="/wiki/commands">Commands &amp; Permissions</Link> — learn <code>/pillow doctor</code>,{' '}
              <code>worlds</code>, <code>memory</code>, <code>config</code>, <code>dump</code>,{' '}
              <code>compact</code>, and <code>pregen</code>.
            </li>
            <li>
              <Link to="/wiki/tuning">JVM, AOT &amp; Raspberry Pi</Link> — copy-paste tuned flags for 512 MiB
              VPSes, Raspberry Pi 4 ARM64, and Java 25 AOT caches.
            </li>
            <li>
              <Link to="/wiki/storage">Storage &amp; Compression</Link> — understand pure-Java{' '}
              <code>FastDeflater</code> HT4, optional <code>libdeflate</code>, and online region compaction.
            </li>
          </ul>
        </>
      ),
    },
  ],
} satisfies Article
