import type { Article } from "./types";
import { Link } from "react-router";
import data from "../data/benchmarks.json";

export default {
  path: "/wiki/benchmarks",
  label: "Benchmarks",
  title: "Benchmarks & Methodology",
  description:
    "Complete PillowMC 26.4.1–1.21.11 benchmark tables, hardware specifications, Raspberry Pi 4 ARM64 measurements, Wave 15–18 results, and raw JSON data links.",
  intro: (
    <p className="lead">
      Compare server startup, terrain generation, and sustained flight across
      all six active Minecraft versions. Check each workload before comparing
      results across machines.
    </p>
  ),
  sections: [
    {
      id: "versions",
      title: "All 6 Active Versions",
      body: (
        <>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Minecraft</th>
                  <th>Runtime</th>
                  <th>Audited files</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Minecraft">
                    26.4.1 <span className="pill">Default</span>
                  </td>
                  <td data-label="Runtime">JDK 25+</td>
                  <td data-label="Audited files">408/408</td>
                </tr>
                <tr>
                  <td data-label="Minecraft">26.4</td>
                  <td data-label="Runtime">JDK 25+</td>
                  <td data-label="Audited files">408/408</td>
                </tr>
                <tr>
                  <td data-label="Minecraft">26.3</td>
                  <td data-label="Runtime">JDK 25+</td>
                  <td data-label="Audited files">402/402</td>
                </tr>
                <tr>
                  <td data-label="Minecraft">26.2</td>
                  <td data-label="Runtime">JDK 25+</td>
                  <td data-label="Audited files">353/353</td>
                </tr>
                <tr>
                  <td data-label="Minecraft">26.1.2</td>
                  <td data-label="Runtime">JDK 25+</td>
                  <td data-label="Audited files">353/353</td>
                </tr>
                <tr>
                  <td data-label="Minecraft">1.21.11</td>
                  <td data-label="Runtime">JDK 21+</td>
                  <td data-label="Audited files">348/348</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p>
            The <Link to="/wiki/developers#audit">release audit</Link> covers
            2,272/2,272 files across all six active versions, with 58 Java
            verifiers (including 16 Safety Hardening suites) and 96 JS tests.
          </p>
        </>
      ),
    },
    {
      id: "riptide",
      title: "Wave 16 Riptide 100 Sustained Flight & Async I/O",
      short: "Riptide 100 flight",
      body: (
        <>
          <p>
            During sustained Riptide 100 flight, PillowMC held{" "}
            <strong>20.0 TPS</strong> against <strong>2.06 TPS</strong> on Stock
            Spigot. All five active versions use asynchronous RegionFile I/O.
          </p>
          <div className="wiki-callout">
            <b>Flight and cooldown</b>
            <p>
              Resident memory peaked at <strong>1,069 MB</strong> and settled at{" "}
              <strong>718 MB</strong> after cooldown. The longest in-flight
              garbage collection pause was <strong>8 ms</strong>, with no
              old-generation collections.
            </p>
          </div>
          <p>
            With <code>sync-chunk-writes=true</code>, the server wrote 1.7 GB
            across 580+ region files and shut down cleanly in{" "}
            <strong>3.9 s</strong>. In a{" "}
            <strong>60-minute MC 26.4 endurance soak</strong> (4 active bots,
            paranoid Netty leak detection, Stock Spigot reload, and raw{" "}
            <code>.mca</code> integrity scan), PillowMC transmitted{" "}
            <strong>4.05M packets</strong> and <strong>1.00M chunks</strong>{" "}
            with <strong>0 Full GCs</strong> (<code>p99 = 20.04 ms</code>) and{" "}
            <strong>0 errors</strong>.
          </p>
        </>
      ),
    },
    {
      id: "methodology",
      title: "How the explorer compares servers",
      body: (
        <>
          <p>
            The console’s Worldgen &amp; Boot view and the desktop estimator use
            the{" "}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/all5_ryzen_9900x.json">
              six-version Ryzen tests
            </a>{" "}
            of the current Stable builds (tested as rc3, the same jars). Each
            run generated 66,049 chunks after a warmup, on a Ryzen 9 9900X in
            its 65 W eco mode. The console shows the median of three passes for
            the generation rate, time to generate that area, and startup time.
            Figures are from after the first restart, when the startup cache is
            in use. A first launch is slower (4,687.7 chunks/s on 26.4.1).
            1.21.11 has no startup cache, so it shows a first launch.
          </p>
          <p>
            The server comparison charts use separate Minecraft 26.3 tests.
            World generation counts saved chunks divided by elapsed time,
            including the save flush. The Ryzen test combines the last three
            areas of each pass. The Pi test generates 625 chunks. Estimates
            count both edge chunks of the square, then divide by a measured
            rate.
          </p>
          <ul>
            <li>
              Memory compares median process-tree PSS on Ryzen with 1,024 chunks
              loaded. The Pi chart shows peak RSS over the load and release
              cycle. Compare servers within each host.
            </li>
            <li>
              Ryzen startup compares two starts per Java profile, excluding
              training. Pi startup uses the time before the 625-chunk generation
              run.
            </li>
            <li>
              Gameplay measures median milliseconds per tick with 100,000 active
              hoppers. Storage compares two PillowMC compression settings using
              the total size of overworld region files after shutdown, including
              warmup and neighboring chunks.
            </li>
          </ul>
          <p>
            Raw results for{" "}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/aot_ryzen_9900x.json">
              startup
            </a>
            ,{" "}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/hoppers_ryzen_9900x.json">
              hoppers
            </a>{" "}
            and{" "}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/compact_ryzen_9900x.json">
              storage
            </a>
            .
          </p>
        </>
      ),
    },
    {
      id: "hardware",
      title: "Test Hosts",
      body: (
        <>
          <ul>
            <li>
              <strong>AMD Ryzen 9 9900X</strong> — 12 cores / 24 threads, NVMe
              RAID 1, Ubuntu 24.04, Temurin Java 25.
            </li>
            <li>
              <strong>Intel Core i5-12600K</strong> — Windows 11, Temurin Java
              25 (41-plugin survival, 100-player swarm, and Stock head-to-head
              verification).
            </li>
            <li>
              <strong>Raspberry Pi 4 Model B</strong> — Broadcom BCM2711 (4×
              Cortex-A72 ARM64), 4 GiB RAM, Ubuntu ARM64, Temurin Java 25.
            </li>
          </ul>
        </>
      ),
    },
    {
      id: "wave15-264",
      title:
        "Minecraft 26.4.1 & 26.3 World Generation, RAM & Boot (Ryzen 9 9900X)",
      short: "26.4.1 worldgen, RAM & boot",
      body: (
        <>
          <p>
            Measured on AMD Ryzen 9 9900X (12 cores / 24 threads, NVMe RAID 1,
            Ubuntu 24.04, Temurin Java 25) with zero user flags (default
            Auto-AOT, AutoRAM, and bundled native AVX2 SIMD +{" "}
            <code>libdeflate</code> + Mbed TLS AES):
          </p>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Workload (Ryzen 9 9900X)</th>
                  <th>PillowMC 26.4.1</th>
                  <th>PillowMC 26.3</th>
                  <th>Stock Spigot</th>
                  <th>Improvement</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Workload (Ryzen 9 9900X)">
                    <strong>
                      Large-area pregen (r = 2,048 · 66,049 chunks)
                    </strong>
                  </td>
                  <td data-label="PillowMC 26.4.1">
                    <strong>12.15 s (5,436.1 ch/s)</strong>
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>15.56 s (4,244.5 ch/s)</strong>
                  </td>
                  <td data-label="Stock Spigot">262 ch/s</td>
                  <td data-label="Improvement">
                    <strong>20.7× faster (26.4.1) · 16.2× faster (26.3)</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload (Ryzen 9 9900X)">
                    <strong>
                      Medium-area pregen (r = 1,024 · 16,641 chunks)
                    </strong>
                  </td>
                  <td data-label="PillowMC 26.4.1">
                    <strong>2.82 s (5,909.4 ch/s)</strong>
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>3.41 s (4,884.4 ch/s)</strong>
                  </td>
                  <td data-label="Stock Spigot">262 ch/s</td>
                  <td data-label="Improvement">
                    <strong>22.6× faster (26.4.1) · 18.6× faster (26.3)</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload (Ryzen 9 9900X)">
                    <strong>First launch of a new install (r = 2,048)</strong>
                  </td>
                  <td data-label="PillowMC 26.4.1">
                    <strong>14.09 s (4,687.7 ch/s)</strong>
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>17.06 s (3,872.7 ch/s)</strong>
                  </td>
                  <td data-label="Stock Spigot">262 ch/s</td>
                  <td data-label="Improvement">
                    <strong>17.9× faster (26.4.1) · 14.8× faster (26.3)</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload (Ryzen 9 9900X)">
                    <strong>
                      Warm saved-world boot (Auto-AOT · <code>-Xmx2G</code>)
                    </strong>
                  </td>
                  <td data-label="PillowMC 26.4.1">
                    <strong>1.36 s</strong> (<code>Done 0.06 s</code>)
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>0.56 s</strong> (zero-flag AOT)
                  </td>
                  <td data-label="Stock Spigot">
                    3.64 s (<code>Done 0.17 s</code>)
                  </td>
                  <td data-label="Improvement">
                    <strong>2.7× faster warm boot</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload (Ryzen 9 9900X)">
                    <strong>
                      Fresh-world warm boot (Auto-AOT · <code>-Xmx2G</code>)
                    </strong>
                  </td>
                  <td data-label="PillowMC 26.4.1">
                    <strong>1.85 s</strong>
                  </td>
                  <td data-label="PillowMC 26.3">—</td>
                  <td data-label="Stock Spigot">5.24 s</td>
                  <td data-label="Improvement">
                    <strong>2.8× faster fresh-world boot</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload (Ryzen 9 9900X)">
                    <strong>
                      Settled idle memory (<code>-Xmx2G</code>)
                    </strong>
                  </td>
                  <td data-label="PillowMC 26.4.1">
                    <strong>350.7 MiB RSS</strong>
                  </td>
                  <td data-label="PillowMC 26.3">—</td>
                  <td data-label="Stock Spigot">778.6 MiB RSS</td>
                  <td data-label="Improvement">
                    <strong>−55.0% idle RAM</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload (Ryzen 9 9900X)">
                    <strong>
                      Low-heap idle memory (<code>-Xmx512M</code>)
                    </strong>
                  </td>
                  <td data-label="PillowMC 26.4.1">
                    <strong>366.1 MiB RSS</strong>
                  </td>
                  <td data-label="PillowMC 26.3">—</td>
                  <td data-label="Stock Spigot">730.4 MiB RSS</td>
                  <td data-label="Improvement">
                    <strong>−49.9% low-heap RAM</strong>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p>
            Full <strong>64×64 = 4,096-chunk</strong> Overworld comparison and{" "}
            <strong>1,024-chunk saved-world memory</strong> (<code>-Xmx4G</code>
            , zero user flags, seed <code>114862964781274189</code>, structures
            enabled, view/sim distance 10) on the same Ryzen 9 9900X host:
          </p>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Server (26.4)</th>
                  <th>Boot</th>
                  <th>4,096 Chunks</th>
                  <th>Throughput</th>
                  <th>vs Stock Spigot</th>
                  <th>Peak RSS</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Server (26.4)">
                    <strong>PillowMC 26.4</strong> (Wave 19 · warm steady-state)
                  </td>
                  <td data-label="Boot">
                    <strong>0.73 s</strong> (Auto-AOT)
                  </td>
                  <td data-label="4,096 Chunks">
                    <strong>2.42 s</strong>
                  </td>
                  <td data-label="Throughput">
                    <strong>1,692 ch/s</strong>
                  </td>
                  <td data-label="vs Stock Spigot">
                    <strong>6.5× faster</strong>
                  </td>
                  <td data-label="Peak RSS">
                    <strong>1,332 MiB</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Server (26.4)">
                    <strong>PillowMC 26.4</strong> (Wave 19 · first run, warm
                    Auto-AOT)
                  </td>
                  <td data-label="Boot">
                    <strong>0.73 s</strong>
                  </td>
                  <td data-label="4,096 Chunks">
                    <strong>3.62 s</strong> (+flush 4.37 s)
                  </td>
                  <td data-label="Throughput">
                    <strong>1,131 ch/s</strong>
                  </td>
                  <td data-label="vs Stock Spigot">
                    <strong>4.3× faster</strong>
                  </td>
                  <td data-label="Peak RSS">
                    <strong>1,149 MiB</strong> (−72%)
                  </td>
                </tr>
                <tr>
                  <td data-label="Server (26.4)">
                    <strong>PillowMC 26.4</strong> (Wave 19 · cold first-ever
                    boot)
                  </td>
                  <td data-label="Boot">
                    <strong>1.32 s</strong>
                  </td>
                  <td data-label="4,096 Chunks">
                    <strong>4.79 s</strong> (+flush 5.70 s)
                  </td>
                  <td data-label="Throughput">
                    <strong>854 ch/s</strong>
                  </td>
                  <td data-label="vs Stock Spigot">
                    <strong>3.3× faster</strong>
                  </td>
                  <td data-label="Peak RSS">
                    <strong>1,131 MiB</strong> (−72%)
                  </td>
                </tr>
                <tr>
                  <td data-label="Server (26.4)">Stock Spigot 26.4</td>
                  <td data-label="Boot">1.61 s</td>
                  <td data-label="4,096 Chunks">15.66 s (+flush 20.86 s)</td>
                  <td data-label="Throughput">262 ch/s</td>
                  <td data-label="vs Stock Spigot">1.0×</td>
                  <td data-label="Peak RSS">4,043 MiB</td>
                </tr>
                <tr>
                  <td data-label="Server (26.4)">
                    Mojang Vanilla 26.4 (Wave 15 baseline)
                  </td>
                  <td data-label="Boot">2.40 s</td>
                  <td data-label="4,096 Chunks">14.15 s</td>
                  <td data-label="Throughput">290 ch/s</td>
                  <td data-label="vs Stock Spigot">1.1×</td>
                  <td data-label="Peak RSS">3,020 MB</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p>
            In an apples-to-apples 4-window sustained{" "}
            <code>/pillow pregen</code> run on 24 threads (same seed, 4 ×
            16,641-chunk windows = 66,564 chunks each,{" "}
            <code>-Xms6G -Xmx6G --add-modules=jdk.incubator.vector</code>,{" "}
            <code>sync-chunk-writes=false</code>), <strong>MC 26.3</strong>{" "}
            averaged <strong>2,619 chunks/s</strong> sustained (
            <strong>2,744 ch/s</strong> peak, <code>2,159 ch/s</code> on Window
            1) and <strong>MC 26.4</strong> averaged{" "}
            <strong>2,483 chunks/s</strong> sustained (
            <strong>2,647 ch/s</strong> peak, <code>2,229 ch/s</code> on Window
            1) — up to <strong>10.0× faster</strong> than Stock Spigot. With
            zero flags (<code>-Xmx4G</code>, default Auto-AOT + AutoRAM,{" "}
            <code>sync-chunk-writes=true</code>), <strong>MC 26.3</strong>{" "}
            averaged <strong>2,340 chunks/s</strong> (
            <strong>2,452 ch/s</strong> peak, <code>0.56 s</code> warm boot) and{" "}
            <strong>MC 26.4</strong> averaged <strong>2,254 chunks/s</strong> (
            <strong>2,434 ch/s</strong> peak, <code>0.67 s</code> warm boot;{" "}
            <strong>188.6 chunks/s</strong> on 1 CPU). In the{" "}
            <strong>1,024-chunk saved-world memory test</strong> (
            <code>-Xmx4G</code>, zero flags), PillowMC 26.4 Wave 19 used{" "}
            <strong>
              858 MiB idle / 972 MiB loaded / 816 MiB after unload
            </strong>{" "}
            versus Stock Spigot 26.4 at{" "}
            <strong>
              4,066 MiB idle / 4,324 MiB loaded / 4,785 MiB after unload
            </strong>{" "}
            (<strong>−78% loaded RAM, −83% after unload</strong>). Parity
            verified across all 4,096 chunks: <strong>100.0000%</strong> biome
            parity (0 / 6,291,456 biome cell differences) and{" "}
            <strong>99.66%</strong> block-state parity matching
            Vanilla-vs-Vanilla parallel feature ordering.
          </p>
        </>
      ),
    },
    {
      id: "raspberry-pi",
      title: "Raspberry Pi 4 ARM64",
      body: (
        <>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Workload</th>
                  <th>PillowMC</th>
                  <th>Stock Spigot</th>
                  <th>Improvement</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Workload">
                    <strong>
                      Zero-flag Auto-AOT boot &amp; live playtest (MC 26.4 ·
                      Wave 19)
                    </strong>
                  </td>
                  <td data-label="PillowMC">
                    <strong>0.90 s saved-world boot</strong> ·{" "}
                    <strong>11.85 s fresh world</strong> ·{" "}
                    <strong>83–159 MiB live heap</strong> ·{" "}
                    <code>20.0 TPS</code> · <code>NI=0</code> server vs{" "}
                    <code>NI=10</code> workers · <code>4 ms/tick</code>{" "}
                    incremental autosave
                  </td>
                  <td data-label="Stock Spigot">
                    51.50 s saved-world boot · ~60–73 s fresh world
                  </td>
                  <td data-label="Improvement">
                    <strong>
                      57× faster warm boot · ~5× faster fresh world
                    </strong>{" "}
                    (ARM64 Auto-AOT + AutoRAM + incremental autosave)
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    625-chunk world gen (<code>-Xmx1G</code>, MC 26.3)
                  </td>
                  <td data-label="PillowMC">
                    <strong>36.37 s (17.19 c/s)</strong> · 1,183.1 MiB peak
                  </td>
                  <td data-label="Stock Spigot">
                    147.86 s (4.23 c/s) · 1,340.6 MiB peak
                  </td>
                  <td data-label="Improvement">
                    <strong>4.07× faster</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    625-chunk world gen (<code>-Xmx1G</code>, low-RAM mode)
                  </td>
                  <td data-label="PillowMC">
                    <strong>37.05 s (16.87 c/s)</strong> ·{" "}
                    <strong>1,042.4 MiB peak</strong>
                  </td>
                  <td data-label="Stock Spigot">
                    147.86 s (4.23 c/s) · 1,340.6 MiB peak
                  </td>
                  <td data-label="Improvement">
                    <strong>3.99× faster · −298 MiB</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    <strong>
                      Zero-flag Auto-AOT fresh boot &amp; idle RAM (
                      <code>-Xmx1G</code>, Wave 6)
                    </strong>
                  </td>
                  <td data-label="PillowMC">
                    <strong>24.81 s fresh boot</strong> ·{" "}
                    <strong>317.2 MiB idle PSS</strong> · 492.8 loaded / 432.7
                    released
                  </td>
                  <td data-label="Stock Spigot">
                    30.66 s pre-Wave 6 · ~60–73 s Stock Spigot
                  </td>
                  <td data-label="Improvement">
                    <strong>−38.1 MiB idle PSS · ~2.5× faster</strong> (0 swap)
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    <strong>
                      Zero-flag Auto-AOT boot &amp; 1,024-chunk RAM (
                      <code>-Xmx1G</code>, Wave 4.1)
                    </strong>
                  </td>
                  <td data-label="PillowMC">
                    <strong>23.42 s boot</strong> · 323.8 idle ·{" "}
                    <strong>435.4 loaded</strong> ·{" "}
                    <strong>465.3 MiB peak</strong>
                  </td>
                  <td data-label="Stock Spigot">
                    51.50 s boot · 469.3 idle · 710.6 loaded · 1,046.2 peak
                  </td>
                  <td data-label="Improvement">
                    <strong>−54.5% boot · −55.5% peak RSS</strong> (0 swap)
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    1,024-chunk RAM (<code>-Xmx1G</code>, Wave V)
                  </td>
                  <td data-label="PillowMC">
                    369.6 idle · 487.0 loaded · 471.4 released ·{" "}
                    <strong>506.2 MiB peak</strong>
                  </td>
                  <td data-label="Stock Spigot">
                    413.3 idle · 623.3 loaded · 773.9 released · 808.7 MiB peak
                  </td>
                  <td data-label="Improvement">
                    <strong>−37.4% peak RAM</strong> (0 swap)
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    1,024-chunk RAM (<code>-Xmx512M</code>)
                  </td>
                  <td data-label="PillowMC">
                    373.2 idle · <strong>397.7 loaded</strong> · 527.9 released
                    · <strong>542.4 MiB peak</strong>
                  </td>
                  <td data-label="Stock Spigot">
                    425.5 idle · 574.4 loaded · 777.0 released · 778.3 MiB peak
                  </td>
                  <td data-label="Improvement">
                    <strong>−30.3% peak RAM</strong> (0 swap)
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p>
            <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/pi4_wave_v_arm64.json">
              Inspect raw pi4_wave_v_arm64.json ↗
            </a>
          </p>
        </>
      ),
    },
    {
      id: "world-generation",
      title: "World Generation (Ryzen 9 9900X)",
      short: "Saved chunks per second",
      body: (
        <>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Server</th>
                  <th>1 CPU · First</th>
                  <th>1 CPU · Sustained</th>
                  <th>24 CPUs · First</th>
                  <th>24 CPUs · Sustained</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Server">
                    <strong>PillowMC</strong>
                  </td>
                  <td data-label="1 CPU · First">
                    <strong>195.6 c/s</strong>
                  </td>
                  <td data-label="1 CPU · Sustained">
                    <strong>252.8 c/s</strong>
                  </td>
                  <td data-label="24 CPUs · First">
                    <strong>2,177.3 c/s</strong>
                  </td>
                  <td data-label="24 CPUs · Sustained">
                    <strong>2,597.2 c/s</strong>
                  </td>
                </tr>
                <tr>
                  <td data-label="Server">Paper + Chunky</td>
                  <td data-label="1 CPU · First">88.7 c/s</td>
                  <td data-label="1 CPU · Sustained">94.3 c/s</td>
                  <td data-label="24 CPUs · First">830.7 c/s</td>
                  <td data-label="24 CPUs · Sustained">925.3 c/s</td>
                </tr>
                <tr>
                  <td data-label="Server">Fabric + C2ME + Chunky</td>
                  <td data-label="1 CPU · First">74.0 c/s</td>
                  <td data-label="1 CPU · Sustained">77.4 c/s</td>
                  <td data-label="24 CPUs · First">750.0 c/s</td>
                  <td data-label="24 CPUs · Sustained">812.2 c/s</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p>
            Rates are saved chunks per second with save flushes included and
            on-disk chunk verification before shutdown on the same Ryzen 9 9900X
            host and seed.{" "}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/generation_pair_ryzen_9900x.json">
              PillowMC raw JSON ↗
            </a>{" "}
            ·{" "}
            <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/comparison_ryzen_9900x.json">
              Paper &amp; C2ME raw JSON ↗
            </a>
          </p>
        </>
      ),
    },
    {
      id: "subsystems",
      title: "Gameplay, Plugins & Network (Ryzen 9 9900X)",
      short: "Gameplay & network",
      body: (
        <>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Workload</th>
                  <th>PillowMC 26.3</th>
                  <th>Stock Spigot 26.3</th>
                  <th>Improvement</th>
                  <th>Data</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td data-label="Workload">
                    100-player walking swarm (3 rounds)
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>20.00 / 20.00 / 20.00 TPS</strong> (1.10 s view)
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    70,900+ chunks · 30,000 chat receipts
                  </td>
                  <td data-label="Improvement">
                    <strong>Full 20 TPS</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/capacity_swarm_100_b2_ryzen_9900x.json.gz">
                      JSON ↗
                    </a>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    48-player tracking + queries (4 rounds)
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>3.60 ms</strong> tick · <strong>434 µs</strong>{" "}
                    tracking · 1.2 KiB/tick
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    9.59 ms tick · 4,354 µs tracking · 21.0 MiB/tick
                  </td>
                  <td data-label="Improvement">
                    <strong>2.66× tick · 10.0× tracking</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/tracking_48_b2_ryzen_9900x.json">
                      JSON ↗
                    </a>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    12-player tracking + queries (4 rounds)
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>2.18 ms</strong> tick · <strong>114 µs</strong>{" "}
                    tracking
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    4.17 ms tick · 1,216 µs tracking
                  </td>
                  <td data-label="Improvement">
                    <strong>1.91× tick · 10.6× tracking</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/tracking_b2_ryzen_9900x.json">
                      JSON ↗
                    </a>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">640 active mobs (4 rounds)</td>
                  <td data-label="PillowMC 26.3">
                    <strong>3.07 ms</strong> median · 3.68 ms p95 · 0.38
                    MiB/tick
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    6.29 ms median · 7.24 ms p95 · 3.56 MiB/tick
                  </td>
                  <td data-label="Improvement">
                    <strong>2.04× · −89.4% alloc</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/mob_contacts_b2_ryzen_9900x.json">
                      JSON ↗
                    </a>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    Redstone wires · 2,048 pulses (4 rounds)
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>180.1 µs</strong> plain · <strong>246.4 µs</strong>{" "}
                    w/ listeners
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    390.0 µs plain · 467.4 µs w/ listeners
                  </td>
                  <td data-label="Improvement">
                    <strong>2.17× / 1.90×</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/wires_b2_ryzen_9900x.json">
                      JSON ↗
                    </a>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    Plugin event dispatch (4 rounds)
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>8.09 ms</strong> (2M single) ·{" "}
                    <strong>15.69 ms</strong> (500k multi)
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    16.30 ms single · 25.89 ms multi
                  </td>
                  <td data-label="Improvement">
                    <strong>2.02× / 1.65×</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/events_b2_ryzen_9900x.json">
                      JSON ↗
                    </a>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">Packet compression (1 CPU)</td>
                  <td data-label="PillowMC 26.3">
                    <strong>6,175 pkt/s</strong> built-in ·{" "}
                    <strong>6,636 pkt/s</strong> native
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    1,917 pkt/s (34,129 B/pkt heap)
                  </td>
                  <td data-label="Improvement">
                    <strong>3.22× / 3.46×</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/compression_b2_ryzen_9900x.json">
                      JSON ↗
                    </a>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    Standard 4 GB memory (1,024 chunks)
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>1,003.9 MiB</strong> loaded ·{" "}
                    <strong>1,035.7 MiB</strong> peak
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    1,096.4 MiB loaded · 1,421.1 MiB peak (Paper: 1,478.8)
                  </td>
                  <td data-label="Improvement">
                    <strong>−27.1% peak vs Spigot</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/memory_b2_ryzen_9900x.json">
                      JSON ↗
                    </a>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">
                    512 MB small Linux memory (1,024 chunks)
                  </td>
                  <td data-label="PillowMC 26.3">
                    <strong>482.1 MiB</strong> loaded ·{" "}
                    <strong>530.4 MiB</strong> peak
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    538.6 MiB loaded · 725.8 MiB peak
                  </td>
                  <td data-label="Improvement">
                    <strong>−26.9% peak vs Spigot</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/small_b2_ryzen_9900x.json">
                      JSON ↗
                    </a>
                  </td>
                </tr>
                <tr>
                  <td data-label="Workload">Live Java heap (1,024 chunks)</td>
                  <td data-label="PillowMC 26.3">
                    <strong>168.0 MiB</strong> loaded · 0 retained sections
                  </td>
                  <td data-label="Stock Spigot 26.3">
                    223.7 MiB loaded (Vanilla: 233.6 MiB)
                  </td>
                  <td data-label="Improvement">
                    <strong>−24.9% live heap</strong>
                  </td>
                  <td data-label="Data">
                    <a href="https://github.com/christianwdev/PillowMC/blob/main/benchmarks/results/live_b2_ryzen_9900x.json">
                      JSON ↗
                    </a>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </>
      ),
    },
    {
      id: "connected-memory",
      title: "48-Client Connected Memory (Ryzen 9 9900X)",
      short: "48-client memory",
      body: (
        <>
          <p>
            Both servers tracked 1,024 armor stands with seven popular survival
            plugins loaded using the tuned 4 GiB Linux profile (median of four
            alternating starts):
          </p>
          <div className="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>Server</th>
                  <th>Process PSS</th>
                  <th>Live Heap</th>
                </tr>
              </thead>
              <tbody>
                {Object.entries(data.connected).map(([key, row]) => (
                  <tr key={key}>
                    <th scope="row">
                      {key === "pillow" ? "PillowMC" : "Stock Spigot"}
                    </th>
                    <td data-label="Process PSS">{row.pss.toFixed(2)} MiB</td>
                    <td data-label="Live Heap">{row.live.toFixed(2)} MiB</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      ),
    },
  ],
} satisfies Article;
