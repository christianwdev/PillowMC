# Faster startup with Java 25

[Setup](#prepare-a-cache) · [Measurements](#measurements) · [Reproduction](#reproduce-the-experiment) · [Memory profiles](README.md) · [PillowMC](../../README.md)

A Java 25 ahead-of-time (AOT) cache saves class metadata and initial method profiles from a training run. HotSpot still compiles methods as the server runs. See [Java 25 performance updates](https://www.oracle.com/news/announcement/oracle-releases-java-25-2025-09-16/) and the [Java launcher reference](https://docs.oracle.com/en/java/javase/25/docs/specs/man/java.html#ahead-of-time-cache).

## Prepare a cache

Use this optional profile for a server that restarts often. The standard launch in the [README](../../README.md#build-from-source) needs no cache. Prepare a new cache on the target host whenever the server JAR, Java build, architecture or relevant JVM options change. Keep the JAR at its final location.

On Linux, run the following from the repository with Python 3.10+ and JDK 25 on `PATH`. The [helper](aot.py) starts a temporary loopback-only server, writes an EULA file and generates a separate world for training. Run it only if you accept the [Minecraft EULA](https://www.minecraft.net/eula). Supply a new output path in a writable directory. Training uses a 3 GiB heap limit. Leave room for the server, its temporary world and both the recording and the final archive.

```sh
python3 benchmarks/memory/aot.py --jar /srv/pillow/pillow.jar \
  --prepare-cache /srv/pillow/pillow.aot
```

The helper checks that the cache contains linked classes and method profiles, verifies strict loading in another JVM and prints a launch command. It removes the temporary training files. Start the server from its normal directory and adjust the heap to fit your host.

```sh
cd /srv/pillow
java -XX:+UseCompactObjectHeaders -Xms512M -Xmx3G \
  -XX:AOTCache=pillow.aot -jar pillow.jar --nogui
```

If you already use [native chunk compression](../docker/README.md#optional-libdeflate-chunk-saves), pass `--libdeflate /absolute/path/to/libdeflate.so.0` during preparation and use the printed command. The training and server JVMs must agree on native access and module options.

For a one-time check, add `-XX:AOTMode=on -Xlog:aot=info` before `-jar` and look for `Using AOT-linked classes: true`. Strict mode stops on an incompatible archive. Omit the strict flag for normal use so the JVM can fall back. Remove `-XX:AOTCache=...` to disable caching.

### Vector API compatibility

On the tested JDK, `--add-modules=jdk.incubator.vector` prevents HotSpot from archiving the full boot layer. A file was created, but its linked class and method profile counts were both zero. The [JDK 25 module bootstrap](https://github.com/openjdk/jdk/blob/jdk-25-ga/src/java.base/share/classes/jdk/internal/module/ModuleBootstrap.java#L462-L480) excludes incubator modules from boot layer archiving. Keep the Vector API and this AOT profile as separate launch choices. The helper adds no module access flags for plugins.

## Measurements

On the Ryzen 9 9900X, the standard JAR with AOT reached `Done` **31% sooner on 24 logical CPUs** and **13% sooner on one CPU**. With all CPUs available, starting the server and generating the first spawn area took 2.09 seconds less. On one CPU, the extra warmup time consumed the startup savings. AOT did little for sustained generation in this test.

[Per-area measurements and hashes](../results/aot_ryzen_9900x.json) cover one PillowMC 26.3 build, commit `1e00d35`, on Temurin 25.0.5.1 for Linux x86-64. We used compact headers, native level-6 libdeflate, no plugins and no players. The server JAR, seed, CPU allowance and save policy were the same across launch profiles.

| CPUs | Launch | Ready (s) | Through spawn save (s) | First area JIT | First chunks/s | Sustained chunks/s | Sustained JIT |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 24 | Standard JAR | 4.24 | 9.29 | 4.33% | 2026.92 | 2306.50 | 1.72% |
| 24 | JAR with AOT | 2.92 | 7.19 | 3.80% | 2022.36 | 2303.41 | 1.76% |
| 24 | Direct classpath | 4.17 | 9.30 | 4.40% | 2020.64 | 2302.35 | 1.83% |
| 24 | Direct classpath with AOT | 2.45 | 6.59 | 4.78% | 2064.77 | 2298.53 | 1.76% |
| 24 | JAR with Vector API | 4.23 | 9.07 | 2.96% | 2002.41 | 2298.00 | 1.88% |
| 1 | Standard JAR | 10.88 | 48.84 | 17.55% | 200.14 | 239.78 | 6.53% |
| 1 | JAR with AOT | 9.47 | 49.42 | 18.29% | 198.87 | 236.11 | 7.12% |
| 1 | Direct classpath | 10.93 | 48.78 | 17.90% | 203.33 | 240.57 | 6.59% |
| 1 | Direct classpath with AOT | 7.58 | 47.56 | 18.26% | 201.58 | 244.15 | 6.27% |
| 1 | JAR with Vector API | 11.63 | 49.72 | 18.76% | 199.90 | 241.01 | 6.63% |

**Ready** is mean elapsed time from process launch to `Done`. **Through spawn save** adds the radius-32 spawn warmup, including its flush. JVM training and one-time library extraction are excluded. Each process used a new world and a shared, already extracted library directory. These are fresh JVM launches on a running host with a warm filesystem cache.

We ran all 24 CPUs with 16 workers and a 6 GiB heap, followed by one CPU with one worker and a 3 GiB heap. Both started at their maximum heap setting. Each profile ran twice, reversing both profile order and area order. On one CPU the first pass used CPU 3 and the second used CPU 9. **First** combines the first measured area of each pass after warmup. **Sustained** combines the next three areas from both passes. Rates divide verified chunks by elapsed seconds, including saves. The independent reader checked 834,640 chunk records from 80 pre-shutdown snapshots.

**JIT** estimates C1 and C2 compiler CPU as a fraction of process CPU using Linux thread counters. Threads absent at either boundary are excluded. The `live_compiler_cpu_s` samples in the raw data describe threads alive at each sample and can decrease as threads exit. Don't subtract them to estimate per-area work. All timings include compilation. Two passes per configuration are insufficient to establish small throughput differences.

### What was cached

| Launch | Linked classes | Method profiles | Cache size | Training and assembly |
| --- | ---: | ---: | ---: | ---: |
| Standard JAR | 4,299 | 15,088 | 145.7 MiB | 12.46 s |
| Direct classpath | 14,303 | 15,119 | 147.5 MiB | 12.57 s |

The standard JAR keeps Spigot's bootstrap and custom class loader. The experimental direct launch gives Java's application class loader the same verified JARs in bootstrap order. This changes class loader identity and skips bootstrap work, so compare each cached launch with its own uncached control. The direct experiment disabled invokedynamic linking during cache assembly because this JDK rejected a large object in the archive heap. The diagnostic option was used only by the assembly JVM. The operator helper uses the standard launcher.

Each cache was trained once without plugins on a separate 1,089-chunk area and reused across CPU settings. The benchmark requires the JVM to report linked classes at run time. The cache size excludes extracted libraries and temporary training files.

### Compatibility

Both cache paths passed [seven plugin workloads](../results/aot_plugins_ryzen_9900x.json) on Linux, including write and readback in separate JVMs. Stock Spigot and the cached launches used the same plugin versions and 15 runtime dependencies. Windows checks against stock covered two terrain seeds, fresh chunks, lighting, packet bytes, custom generation, event counts and decoration-order replay. Unrestricted hybrid population hashes varied on repeated stock runs. Both servers matched under controlled replay. These checks cover the tested plugins and configurations. Keep the direct classpath launcher experimental.

### 512 MiB heap

We ran three fresh copies of the same Vanilla world per profile with the [small Linux heap settings](small-linux.args) on CPUs 3 and 9. The order rotated between rounds. Each measurement used one server process and no players. All nine runs loaded and released all 1,024 targets. The 512 MiB limit applies to the Java heap. Total process memory exceeded it.

| Launch | Ready (s) | Idle PSS | 256 targets | 1,024 targets | After release | Peak RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Standard JAR | 4.98 | 449.21 | 395.35 | 468.30 | 440.78 | 583.47 |
| JAR with AOT | 4.00 | 396.87 | 430.84 | 487.17 | 439.80 | 580.66 |
| Direct classpath with AOT | 3.42 | 373.96 | 425.78 | 483.19 | 459.47 | 576.22 |

[Per-run measurements](../results/aot_small_ryzen_9900x.json) report memory in KiB. The table shows medians in MiB. Proportional set size (PSS) includes each process's share of mapped pages. Peak RSS is the highest sampled resident set size through the release phase, summarized across the three runs. The cached JAR used 18.87 MiB more at 1,024 targets. Its idle PSS ranged from 393 to 541 MiB. Treat AOT as a startup option and size the host for the loaded workload.

## Reproduce the experiment

Use the same Linux host for training and measurement. The benchmark uses fresh directories, pinned CPUs and the [world generation verification procedure](../README.md#measurement). Run only on an idle host with enough free disk space for 20 worlds and their pre-shutdown copies. Compile [VerifyPregen](../../scripts/tools/VerifyPregen.java) against a stock Spigot server extracted with its libraries. Select two physical cores on the host for the single-CPU passes.

```sh
cp="verify:stock/versions/*:stock/libraries/*"
mkdir -p verify
javac -proc:none -cp "$cp" -d verify scripts/tools/VerifyPregen.java
python3 benchmarks/memory/aot.py --work /tmp/pillow-aot-study \
  --jar /srv/pillow/pillow.jar --classpath "$cp" --cores 3 9 \
  --libdeflate /lib/x86_64-linux-gnu/libdeflate.so.0 \
  --plugins /srv/stock/spigot.jar /tmp/pillow-plugin-cache
```

The plugin option uses the [pinned plugin suite](../plugins/README.md). The experiment also supports `--small` for the [saved-world memory fixture](README.md). The small trials use the two CPU IDs supplied to `--cores`. The working directory must contain `fixture/world`, `fixture/result.json`, `assets/eula.txt` and an identical `assets/pillow.jar`. Keep the fixture outside the benchmark output directory.

To run AOT world parity on Windows, use the [stock comparison instructions](../../docs/development.md#test-against-stock-spigot) with `-TestAot`. Use a new workspace. The test trains on a separate seed and requires HotSpot to report linked classes on every candidate launch.
