import type { Article } from './types'
import { CopyBlock } from '../CopyBlock'
import { Link } from 'react-router'

export default {
  path: '/wiki/developers',
  label: 'Developers',
  title: 'Developers & Safety',
  description:
    'Build PillowMC from source across all 5 active versions, use Paper async and PillowMC DX APIs, understand LambdaMetafactory event dispatch, and run the 1,860-file audit & release validation harness.',
  intro: (
    <p className="lead">
      Build PillowMC from source across all 5 active versions (<code>26.4.1</code>, <code>26.3</code>,{' '}
      <code>26.2</code>, <code>26.1.2</code>, <code>1.21.11</code>), target built-in Paper async &amp;
      PillowMC DX APIs, and inspect the 1,860-file audit and release validation harness.
    </p>
  ),
  sections: [
    {
      id: 'build',
      title: 'Building from Source & Multi-Version Layout',
      body: (
        <>
          <p>
            PillowMC uses a 3-tier shared source layout separating Java-17 pure Bukkit APIs (
            <code>common-api/src/main/java/</code>), pure-Java server helpers (
            <code>common/src/main/java/</code>), and shared Mojang-mapped NMS utilities (
            <code>common-mojang/src/main/java/</code>) from per-version patches and adapters (
            <code>versions/&lt;ver&gt;/</code>, registered in <code>versions.json</code>).
          </p>
          <p>
            Install Git and JDK 25 (or JDK 21+ for <code>1.21.11</code>), download Spigot{' '}
            <code>BuildTools.jar</code> into <code>buildtools\BuildTools.jar</code>, and run:
          </p>
          <CopyBlock>
            {
              'Push-Location .\\buildtools\njava -jar BuildTools.jar --rev 4680 --compile SPIGOT\nPop-Location\n\n.\\scripts\\apply-patches.ps1 -BuildToolsDir .\\buildtools -Version 26.4.1'
            }
          </CopyBlock>
          <p>
            Pass <code>-Version 26.3</code>, <code>26.2</code>, <code>26.1.2</code>, or <code>1.21.11</code>{' '}
            to build any other active version, with BuildTools <code>--rev</code>{' '}
            <code>4666</code>, <code>4648</code>, <code>4632</code>, or <code>4598</code>. For{' '}
            <code>26.4</code>, use <code>--rev 4678</code>: Spigot's <code>--rev 26.4</code> now builds 26.4.1.
            After editing patched files, export updated diffs with{' '}
            <code>.\scripts\export-patches.ps1 -BuildToolsDir .\buildtools -Version 26.4.1</code>. To scaffold
            a new target (like <code>26.5</code>), see{' '}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/docs/multi-version.md">
              docs/multi-version.md ↗
            </a>
            .
          </p>
        </>
      ),
    },
    {
      id: 'paper-apis',
      title: 'Supported Paper Async & Developer Experience APIs',
      body: (
        <>
          <p>
            PillowMC ships strict, main-thread-safe implementations of high-demand Paper async and
            zero-boilerplate developer APIs directly on Spigot-API across{' '}
            <strong>all 5 active versions</strong> without spoofing <code>PaperConfig</code>:
          </p>
          <ul>
            <li>
              <strong>Async &amp; Performance:</strong> <code>World.getChunkAtAsync*</code>,{' '}
              <code>World.getChunkAtAsyncUrgently*</code>, <code>Entity.teleportAsync</code>,{' '}
              <code>Server.getTPS()</code>, <code>getAverageTickTime()</code>, <code>getTickTimes()</code>,
              and <code>getCurrentTick()</code>.
            </li>
            <li>
              <strong>Zero-Boilerplate Bukkit Extensions (all 5 versions):</strong> <code>Server</code>/
              <code>Bukkit.getCommandMap()</code>, <code>isStopping()</code>,{' '}
              <code>getMinecraftVersion()</code>, <code>Event.callEvent()</code>, <code>ItemStack</code> (
              <code>isEmpty</code>, <code>asOne</code>, <code>asQuantity</code>, <code>add</code>,{' '}
              <code>subtract</code>, <code>editMeta</code>, <code>editPersistentDataContainer</code>),{' '}
              <code>World.getEntity(UUID)</code>, <code>getPlayerCount()</code>, <code>getEntityCount()</code>
              , runtime <code>setViewDistance</code> / <code>setSimulationDistance</code>,{' '}
              <code>Player.getClientBrandName()</code>, and <code>Player.sendActionBar(String)</code>.
            </li>
            <li>
              <strong>Bounded Transactional Binary Serialization:</strong>{' '}
              <code>ItemStack.serializeAsBytes()</code> / <code>deserializeBytes(byte[])</code> (compressed
              NBT + <code>DataVersion</code> + DataFixer upgrade + 2 MiB decompression guard) and{' '}
              <code>PersistentDataContainer.serializeToBytes()</code> /{' '}
              <code>readFromBytes(byte[], boolean)</code> (transactional validation + dirty-state tracking).
            </li>
            <li>
              <strong>
                PillowMC Capability &amp; Event API (<code>dev.pillowmc.api.*</code>):
              </strong>{' '}
              Reusable Java-17 shared API tier (<code>common-api/src/main/java/</code>) providing{' '}
              <code>PillowApi.isFeatureSupported(...)</code> and zero-steady-state-allocation events (
              <code>ServerTickStartEvent</code>, <code>ServerTickEndEvent</code>,{' '}
              <code>PlayerPostRespawnEvent</code>, <code>PlayerPickupExperienceEvent</code>).
            </li>
          </ul>
          <p>
            When <code>gen=false</code>, PillowMC prefetches chunk and POI data off-thread and never creates a
            generation ticket for missing or incomplete chunks. All callbacks execute strictly on the primary
            server thread.
          </p>
        </>
      ),
    },
    {
      id: 'api-artifact',
      title: 'Installing the pillowmc-api Dependency',
      body: (
        <>
          <p>
            To compile plugins against PillowMC's DX APIs without polluting stock{' '}
            <code>org.spigotmc:spigot-api</code> coordinates, install the distinct{' '}
            <code>dev.pillowmc:pillowmc-api</code> artifact (verified under <code>--release 17</code> with
            zero NMS/CraftBukkit on classpath, plus sources and Javadocs) into your local Maven repository for
            any active version:
          </p>
          <CopyBlock>
            {'.\\scripts\\install-api.ps1 -BuildToolsDir .\\buildtools -Version 26.4.1 -VerifyApiOnly'}
          </CopyBlock>
          <p>
            Then depend on <code>dev.pillowmc:pillowmc-api:&lt;spigotVersion&gt;</code> (e.g.{' '}
            <code>26.4.1-R0.1-SNAPSHOT</code> or <code>1.21.11-R0.2-SNAPSHOT</code>) as <code>provided</code>{' '}
            / <code>compileOnly</code>. See{' '}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/docs/developer-experience.md">
              docs/developer-experience.md ↗
            </a>{' '}
            and{' '}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/CONTRIBUTING.md">
              CONTRIBUTING.md ↗
            </a>
            .
          </p>
        </>
      ),
    },
    {
      id: 'event-dispatch',
      title: 'Direct Event Dispatch (LambdaMetafactory)',
      body: (
        <>
          <p>
            PillowMC compiles plugin <code>@EventHandler</code> methods at registration time using per-
            <code>PluginClassLoader</code> hidden lookup anchors and <code>LambdaMetafactory</code>
            —eliminating reflection overhead while preserving Stock Spigot’s exact <code>isCancelled()</code>{' '}
            evaluation order, reentrant executor swaps, timings toggles, and <code>EventException</code>{' '}
            wrapping.
          </p>
        </>
      ),
    },
    {
      id: 'audit',
      title: 'Safety Audit, Release Validation & Regression Harness',
      body: (
        <>
          <ul>
            <li>
              <strong>Multi-version audit</strong> — <code>node scripts/audit-report.mjs --all --check</code>{' '}
              checks <strong>1,860/1,860 audited files</strong> across{' '}
              <Link to="/wiki/benchmarks#versions">five active versions</Link>. The suite includes{' '}
              <strong>58 Java verifiers</strong> (including <code>VerifyStartupAndMemory</code> and{' '}
              <code>VerifyDeveloperApi</code>) and <strong>87+ JS tests</strong>.
            </li>
            <li>
              <strong>
                Automated Release Safety Gates (<code>scripts/release-validate.mjs</code>):
              </strong>{' '}
              Every release runs validation against the exact binary SHA-256: <code>productionBootstrap</code>{' '}
              (cold + warm ordinary launch), <code>killSwitches</code> (all 9 toggles + restart-latched + JVM
              override + 512 MiB low-heap), <code>worldRoundTrip</code> (<code>Stock → PillowMC → Stock</code>{' '}
              rollback SHA-256 parity across Overworld &amp; Nether), <code>crashRecovery</code> (
              <code>SIGKILL</code> mid-pregen + pre-reboot raw <code>.mca</code>/NBT/YAML integrity scanner +
              PillowMC &amp; Stock reboots), plus paranoid-Netty multi-version deep soak verification.
            </li>
            <li>
              <strong>16 Safety Hardening suites:</strong> Run{' '}
              <code>
                node scripts/test.mjs SafetyHardening LifecycleResilience StartupAndMemory DeveloperApi
              </code>{' '}
              to exercise native FFM bounds checks, seqlock concurrency invariants, packet ordering barriers,
              chunk-cache invalidation, config atomic rollback, secret redaction, lazy advancements, and DX
              APIs.
            </li>
            <li>
              <strong>Verified plugin compatibility:</strong> WorldEdit, WorldGuard, LuckPerms,
              PlaceholderAPI, CoreProtect, GriefPrevention, and Multiverse-Core passed write/read/restart
              cross-server verification and 12/48-client tracking suites.
            </li>
          </ul>
          <CopyBlock>
            {
              'node scripts/audit-report.mjs --all --check\nnode scripts/release-validate.mjs --version=26.4.1 --profile=quick\nnode scripts/test.mjs --version=26.4.1 StartupAndMemory DeveloperApi SafetyHardening LifecycleResilience\nnode --test scripts/tests/harness.test.mjs scripts/tests/site.test.mjs scripts/tests/versions.test.mjs scripts/tests/release.test.mjs benchmarks/capacity/metrics.test.mjs'
            }
          </CopyBlock>
          <p>
            See{' '}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/docs/release-process.md">
              docs/release-process.md ↗
            </a>
            ,{' '}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/docs/auditor-guide.md">
              docs/auditor-guide.md ↗
            </a>
            , and{' '}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/docs/development.md">
              docs/development.md ↗
            </a>{' '}
            for deep engineering notes.
          </p>
        </>
      ),
    },
  ],
} satisfies Article
