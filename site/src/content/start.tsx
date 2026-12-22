import type { Article } from './types'
import { CopyBlock } from '../CopyBlock'
import { Link } from 'react-router'
import { catalog } from '../catalog'

const requirements = new Map<string, string[]>()
for (const { java, minecraft } of catalog.versions) {
  if (!requirements.has(java)) requirements.set(java, [])
  requirements.get(java)!.push(minecraft)
}

export default {
  path: '/wiki',
  label: 'Getting started',
  title: 'Getting started',
  description:
    'Get started with PillowMC for Minecraft 26.4.1 through 26.1.2 and 1.21.11, including requirements, safe Spigot migration checklist, first-boot setup, and documentation index.',
  intro: (
    <p className="lead">
      Start a new server below, or follow the <Link to="/wiki#migration">migration checklist</Link> to
      keep your existing Spigot worlds, settings, and Bukkit plugins.
    </p>
  ),
  sections: [
    {
      id: 'requirements',
      title: 'Server requirements',
      body: (
        <>
          <table className="requirements">
            <thead>
              <tr><th>Minecraft</th><th>Java</th></tr>
            </thead>
            <tbody>
              {Array.from(requirements, ([java, versions]) => (
                <tr key={java}>
                  <td data-label="Minecraft">{versions.join(', ')}</td>
                  <td data-label="Java">{java}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <p>
            We recommend Temurin 25 on Linux, Windows, macOS, and ARM64 Raspberry Pi.
            PillowMC skips Java 25 flags when running on Java 21.
          </p>
          <p>
            Start with <strong>2–4 GiB</strong> of heap for a server with friends, or <strong>4–8 GiB</strong> for a
            busy survival server with plugins. Small hosts can run with as little as{' '}
            <Link to="/wiki/tuning#raspberry-pi">512 MiB</Link>.
          </p>
        </>
      ),
    },
    {
      id: 'quick-start',
      title: 'Quick start',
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
              <small>Linux, macOS or Raspberry Pi</small>
              <CopyBlock label="Copy Unix command" compact>java -Xmx4G -jar pillowmc-26.4.1.jar --nogui</CopyBlock>
              <small>Windows with Java 25+ and optional compact headers</small>
              <CopyBlock label="Copy Windows command" compact>
                java -XX:+UseCompactObjectHeaders -Xmx4G -jar pillowmc-26.4.1.jar --nogui
              </CopyBlock>
              <small>Minecraft 1.21.11 on Java 21</small>
              <CopyBlock label="Copy Java 21 command" compact>java -Xmx4G -jar pillowmc-1.21.11.jar --nogui</CopyBlock>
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
      title: 'Moving from Spigot',
      body: (
        <>
          <div className="wiki-callout">
            <b>Always back up first</b>
            <p>
              Save a copy of your worlds and plugin databases before you replace the server JAR.
            </p>
          </div>
          <ol>
            <li>
              Stop your Spigot server with <code>stop</code>.
            </li>
            <li>
              Copy your entire server folder (<code>world/</code>, <code>world_nether/</code>,{' '}
              <code>world_the_end/</code>, <code>plugins/</code>, configs) to a backup location.
            </li>
            <li>
              Replace the Spigot JAR with the PillowMC JAR for the same Minecraft version. Keep your existing{' '}
              <code>server.properties</code>, <code>bukkit.yml</code>, <code>spigot.yml</code>, and{' '}
              <code>plugins/</code> folder untouched.
            </li>
            <li>
              Start the server. PillowMC creates <code>pillow.yml</code> (v2) alongside your existing configuration.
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
              <Link to="/wiki/configuration">Configuration (pillow.yml)</Link> — inspect settings, live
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
