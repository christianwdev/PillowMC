#!/usr/bin/env python3
"""Linux benchmarks for PillowMC, Spigot, Paper, Fabric with C2ME and Calcite."""
import argparse
from collections import deque
import glob
import json
import os
import re
import shutil
import subprocess
import time
import zlib

SEED = "114862964781274189"
CLK_TCK = os.sysconf(os.sysconf_names["SC_CLK_TCK"]) if hasattr(os, "sysconf") else 100


def find_calcite_bin(directory: str) -> str:
    for p in glob.glob(os.path.join(glob.escape(directory), "**", "calcite"), recursive=True):
        if os.path.isfile(p) and os.access(p, os.X_OK):
            return p
    raise FileNotFoundError(f"calcite binary not found under {directory}")


def new_pregen_dir(requested: str | None, container_path: str) -> str:
    if requested is not None:
        # A native run must never clean a caller-supplied directory.
        path = os.path.abspath(requested)
        os.makedirs(path, mode=0o700, exist_ok=False)
        return path
    shutil.rmtree(container_path, ignore_errors=True)
    os.makedirs(container_path, exist_ok=True)
    return container_path


def pregen_centers(radius: int, windows: int, reverse: bool) -> list[int]:
    """Keep X=Z, with the same region alignment and a buffer between areas."""
    step = max(4096, ((2 * radius + 1024 + 511) // 512) * 512)
    if windows < 1 or radius < 0 or 1_000_000 + (windows - 1) * step + radius > 29_999_984:
        raise ValueError("Invalid pregen window count or radius for the world border")
    centers = [1_000_000 + i * step for i in range(windows)]
    return centers[::-1] if reverse else centers


class PendingChunk(RuntimeError):
    """A target is missing or has not reached FULL on disk yet."""


def verify_pregen(workdir: str, radius: int, chunks: int, inclusive: bool, snapshot: bool,
                  center: int = 1_000_000, *, unordered: bool = False) -> None:
    """Reject incomplete pre-stop saves outside the timed window."""
    first = (center - radius) >> 4
    end = ((center + radius) >> 4) + int(inclusive)
    if chunks != (end - first) ** 2 or not chunks:
        raise RuntimeError(f"Unexpected pregen count: {chunks}, expected {(end - first) ** 2}")
    region = (os.path.join(workdir, "at-completion") if snapshot else
              os.path.join(workdir, "world", "dimensions", "minecraft", "overworld", "region"))
    for rz in range(first >> 5, ((end - 1) >> 5) + 1):
        for rx in range(first >> 5, ((end - 1) >> 5) + 1):
            with open(os.path.join(region, f"r.{rx}.{rz}.mca"), "rb") as f:
                header = f.read(4096)
                for z in range(max(first, rz * 32), min(end, rz * 32 + 32)):
                    for x in range(max(first, rx * 32), min(end, rx * 32 + 32)):
                        slot = 4 * ((z & 31) * 32 + (x & 31))
                        entry = int.from_bytes(header[slot:slot + 4], "big")
                        sector, count = entry >> 8, entry & 255
                        if sector < 2 or not count:
                            raise PendingChunk(f"Missing saved chunk at {x},{z}")
                        f.seek(sector * 4096)
                        length = int.from_bytes(f.read(4), "big")
                        if not 1 < length <= count * 4096 - 4 or f.read(1) != b"\x02":
                            raise RuntimeError(f"Invalid zlib chunk at {x},{z}")
                        data = zlib.decompress(f.read(length - 1))
                        # Root tag order varies by writer. Check the record here and
                        # use the independent NBT reader on the published snapshots.
                        if (not data.startswith(b"\x0a\x00\x00")
                                or b"\x03\x00\x04xPos" + x.to_bytes(4, "big", signed=True) not in data
                                or b"\x03\x00\x04zPos" + z.to_bytes(4, "big", signed=True) not in data):
                            raise RuntimeError(f"Misplaced saved chunk at {x},{z}")
                        status = b"\x08\x00\x06Status\x00\x0eminecraft:full"
                        if not (status in data if unordered else data.startswith(status, 3)):
                            raise PendingChunk(f"Incomplete saved chunk at {x},{z}")


def snapshot_regions(workdir: str, radius: int, center: int = 1_000_000, *, inclusive: bool = True) -> None:
    """Preserve the target region files after timing and before sending stop."""
    region = os.path.join(workdir, "world", "dimensions", "minecraft", "overworld", "region")
    dest = os.path.join(workdir, "at-completion")
    os.makedirs(dest, exist_ok=True)
    first = (center - radius) >> 9
    last = (center + radius - int(not inclusive)) >> 9
    for z in range(first, last + 1):
        for x in range(first, last + 1):
            src = os.path.join(region, f"r.{x}.{z}.mca")
            shutil.copyfile(src, os.path.join(dest, os.path.basename(src)))


def read_proc_cpu_sec(root_pid: int) -> float:
    """Sum utime+stime across root_pid and all descendant processes (handles Calcite's supervisor->server)."""
    try:
        children_map: dict[int, list[int]] = {}
        stats: dict[int, float] = {}
        for entry in os.listdir("/proc"):
            if not entry.isdigit():
                continue
            pid = int(entry)
            try:
                with open(f"/proc/{pid}/stat", "r") as f:
                    raw = f.read()
                after = raw[raw.rfind(")") + 2:].split()
                ppid = int(after[1])
                utime = int(after[11])
                stime = int(after[12])
                children_map.setdefault(ppid, []).append(pid)
                stats[pid] = (utime + stime) / CLK_TCK
            except Exception:
                continue
        total = 0.0
        stack = [root_pid]
        seen = set()
        while stack:
            cur = stack.pop()
            if cur in seen:
                continue
            seen.add(cur)
            total += stats.get(cur, 0.0)
            stack.extend(children_map.get(cur, []))
        return total
    except Exception:
        return 0.0


def compiler_ticks(pid: int) -> dict[int, int]:
    """Best-effort HotSpot compiler thread snapshots. Linux truncates comm to 15 bytes."""
    ticks = {}
    for path in glob.glob(f"/proc/{pid}/task/*/stat"):
        try:
            with open(path) as f:
                stat = f.read()
            name = stat[stat.index("(") + 1:stat.rindex(")")]
            if name.startswith(("C1 Compiler", "C2 Compiler")):
                fields = stat[stat.rindex(")") + 2:].split()
                ticks[int(stat.split(" ", 1)[0])] = int(fields[11]) + int(fields[12])
        except (OSError, ValueError, IndexError):
            continue  # Threads can exit during enumeration.
    return ticks


def wait_child_rusage(proc: subprocess.Popen):
    _, status, rusage = os.wait4(proc.pid, 0)
    exit_code = os.waitstatus_to_exitcode(status)
    cpu_sec = rusage.ru_utime + rusage.ru_stime
    peak_rss_mb = rusage.ru_maxrss / 1024.0
    return exit_code, cpu_sec, peak_rss_mb


def write_spigot_configs(workdir: str, seed: str):
    with open(os.path.join(workdir, "eula.txt"), "w") as f:
        f.write("eula=true\n")
    with open(os.path.join(workdir, "server.properties"), "w") as f:
        f.write(f"""enable-jmx-monitoring=false
level-seed={seed}
gamemode=survival
enable-command-block=false
enable-query=false
generator-settings={{}}
enforce-secure-profile=false
level-name=world
motd=Linux Worldgen Benchmark
pvp=true
generate-structures=true
max-chained-neighbor-updates=1000000
difficulty=easy
network-compression-threshold=256
max-tick-time=-1
require-resource-pack=false
use-native-transport=true
max-players=20
online-mode=false
enable-status=true
allow-flight=false
view-distance=6
server-ip=127.0.0.1
allow-nether=false
server-port=0
enable-rcon=false
sync-chunk-writes=false
op-permission-level=4
prevent-proxy-connections=false
hide-online-players=false
entity-broadcast-range-percentage=100
simulation-distance=6
player-idle-timeout=0
debug=false
force-gamemode=false
rate-limit=0
hardcore=false
white-list=false
broadcast-console-to-ops=true
spawn-npcs=true
spawn-animals=true
function-permission-level=2
initial-enabled-packs=vanilla
level-type=minecraft\\:normal
spawn-monsters=true
enforce-whitelist=false
spawn-protection=0
max-world-size=29999984
""")
    with open(os.path.join(workdir, "bukkit.yml"), "w") as f:
        f.write("""settings:
  allow-end: false
  warn-on-overload: false
  permissions-file: permissions.yml
  update-folder: update
  plugin-profiling: false
  connection-throttle: -1
  query-plugins: false
  deprecated-verbose: default
  shutdown-message: Server closed
""")
    with open(os.path.join(workdir, "spigot.yml"), "w") as f:
        f.write("""settings:
  timeout-time: 300
  restart-on-crash: false
""")


def summarize_windows(windows: list[dict]) -> dict:
    """Aggregate work and elapsed time before rounding, even for unequal windows."""
    chunks = sum(w["chunks"] for w in windows)
    wall = sum(w["wall_s"] for w in windows)
    cpu = sum(w["bench_cpu_s"] for w in windows)
    result = {
        "chunks": chunks, "wall_s": round(wall, 3), "cps": round(chunks / wall, 2),
        "bench_cpu_s": round(cpu, 2), "parallelism": round(cpu / wall, 2),
        "cpu_ms_per_chunk": round(cpu * 1000 / chunks, 2),
    }
    if "compiler_cpu_s" in windows[0]:
        values = [w["compiler_cpu_s"] for w in windows]
        jit = None if None in values else sum(values)
        result["compiler_cpu_s"] = None if jit is None else round(jit, 2)
        result["compiler_cpu_pct"] = None if jit is None or not cpu else round(100 * jit / cpu, 2)
    return result


def run_pregen_process(cmd: list[str], workdir: str, *, pillow: bool, warmup: int,
                       radius: int, centers: list[int], snapshot: bool, chunky: bool = False,
                       observe=None) -> dict:
    """Time the server command through save acknowledgement on every engine."""
    java = pillow or chunky
    ready = re.compile(r"Done \(" if java else r"Done \(|Listening on|Server ready|ready for")
    done = re.compile((r"\[PillowMC\] " if pillow else "") + r"Pregen \S+ done:\s*(\d+)\s+chunks")
    if chunky:
        done = re.compile(r"\[Chunky\] Task finished for minecraft:overworld\. Processed: ([\d,]+) chunks \(100\.00%\)")
    saved = re.compile(r"\bSaved the game\s*$")
    failure = re.compile(r"[/ ](?:ERROR|SEVERE)\]|Saving failed|Unknown command|Unknown or incomplete command"
                         r"|\[PillowMC\] Pregen .* (?:failed|error:)")
    tail = deque(maxlen=40)
    windows = []

    if observe:
        launch = time.monotonic()
    proc = subprocess.Popen(cmd, cwd=workdir, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True, bufsize=1)
    assert proc.stdin is not None and proc.stdout is not None

    def expect(pattern):
        for line in proc.stdout:
            tail.append(line.rstrip())
            if failure.search(line):
                raise RuntimeError("Pregen failed:\n" + "\n".join(tail))
            match = pattern.search(line)
            if match:
                return match
        raise RuntimeError(f"Server exited waiting for {pattern.pattern}:\n" + "\n".join(tail))

    def generate(center, blocks):
        if chunky:
            command = f"chunky center {center} {center}\nchunky radius {blocks}\nchunky start"
        elif pillow:
            command = f"pillow pregen {center} {center} {blocks}"
        else:
            command = f"pregen center {center} {center}\npregen radius {blocks}\npregen start"
        print(command, file=proc.stdin, flush=True)
        match = expect(done)
        print("save-all flush", file=proc.stdin, flush=True)
        expect(saved)
        return int(match.group(1).replace(",", ""))

    shutdown_error = None
    try:
        expect(ready)
        if observe:
            observe("ready", proc.pid, time.monotonic() - launch)
        if warmup:
            if observe:
                warm_start = time.monotonic()
            generate(0, warmup)
            if observe:
                observe("warmup", proc.pid, time.monotonic() - warm_start)
        for center in centers:
            jit_before = compiler_ticks(proc.pid) if java else {}
            cpu_before = read_proc_cpu_sec(proc.pid)
            start = time.monotonic()
            chunks = generate(center, radius)
            # Only the successful snapshot and readback are untimed. A stale
            # save keeps the original clock running through the next flush.
            for retry in range(4):
                wall = time.monotonic() - start
                cpu_after = read_proc_cpu_sec(proc.pid)
                jit_after = compiler_ticks(proc.pid) if java else {}
                try:
                    if snapshot:
                        snapshot_regions(workdir, radius, center, inclusive=java)
                    verify_pregen(workdir, radius, chunks, java, snapshot, center, unordered=chunky)
                    break
                except (PendingChunk, FileNotFoundError) as exc:
                    if retry == 3:
                        raise
                    print(f"Retrying incomplete flush at {center}: {exc}", flush=True)
                    print("save-all flush", file=proc.stdin, flush=True)
                    expect(saved)
            window = {"chunks": chunks, "wall_s": wall, "bench_cpu_s": cpu_after - cpu_before,
                      "flush_retries": retry}
            if java:
                common = jit_before.keys() & jit_after.keys()
                ticks = sum(max(0, jit_after[t] - jit_before[t]) for t in common)
                window["compiler_cpu_s"] = ticks / CLK_TCK if common else None
            windows.append(window)
            if observe:
                observe(f"area{len(windows)}", proc.pid, wall)
            if len(centers) > 1:
                print(f"Verified window {len(windows)}/{len(centers)} at {center},{center}: "
                      f"{chunks} FULL, {chunks / wall:.2f} chunks/s", flush=True)
    finally:
        try:
            print("stop", file=proc.stdin, flush=True)
        except BrokenPipeError:
            pass
        for line in proc.stdout:
            tail.append(line.rstrip())
            if failure.search(line):
                shutdown_error = line.strip()
        exit_code, total_cpu, peak_rss = wait_child_rusage(proc)
        proc.returncode = exit_code
        proc.stdout.close()
        proc.stdin.close()
    if exit_code or shutdown_error:
        raise RuntimeError(f"Server shutdown failed (rc={exit_code}, error={shutdown_error}):\n" + "\n".join(tail))

    # Preserve the original single-area result for existing consumers.
    result = summarize_windows(windows[:1])
    result.update(total_cpu_s=round(total_cpu, 2), peak_rss_mb=round(peak_rss, 1))
    if len(windows) > 1:
        result["windows"] = [dict(center=[c, c], flush_retries=w["flush_retries"], **summarize_windows([w]))
                             for c, w in zip(centers, windows)]
        result["sustained"] = summarize_windows(windows[1:])
    return result


def run_calcite(threads: int, warmup_blk: int, measured_blk: int, seed: str,
                workdir: str | None = None, calcite_dir: str = "/opt/calcite",
                snapshot: bool = False, *, centers: list[int]) -> dict:
    calcite_dir = os.path.abspath(calcite_dir)
    calcite_bin = find_calcite_bin(calcite_dir)
    workdir = new_pregen_dir(workdir, "/work/calcite_run")
    cache = os.path.join(calcite_dir, "cache")
    if os.path.isdir(cache):
        shutil.copytree(cache, os.path.join(workdir, "cache"))

    with open(os.path.join(workdir, "eula.txt"), "w") as f:
        f.write("eula=true\n")
    with open(os.path.join(workdir, "server.properties"), "w") as f:
        f.write(f"""online-mode=false
server-ip=127.0.0.1
server-port=25641
level-seed={seed}
view-distance=10
simulation-distance=10
motd=Calcite Linux worldgen benchmark
sync-chunk-writes=false
""")
    with open(os.path.join(workdir, "calcite.properties"), "w") as f:
        f.write(f"""console-dashboard=off
record-inputs=false
chunk-workers={threads}
""")

    stage_file = os.path.join(workdir, "stage-times.txt")
    result = run_pregen_process([calcite_bin, "--stage-times", stage_file], workdir, pillow=False,
                                warmup=warmup_blk, radius=measured_blk, centers=centers, snapshot=snapshot)
    stage_times = ""
    if os.path.exists(stage_file):
        with open(stage_file) as sf:
            stage_times = sf.read().strip()

    return {"engine": "calcite-26.3-linux", "mode": "pregen-disk", "threads": threads,
            **result, "stage_times": stage_times}


def run_chunkbench(
    server_jar: str,
    engine_name: str,
    threads: int,
    warmup_chunks: int,
    radius_chunks: int,
    heap_gb: int,
    vector: bool,
    seed: str,
) -> dict:
    workdir = "/work/cb_run"
    shutil.rmtree(workdir, ignore_errors=True)
    os.makedirs(os.path.join(workdir, "plugins"), exist_ok=True)
    write_spigot_configs(workdir, seed)
    shutil.copy("/opt/plugins/chunk-bench-plugin.jar", os.path.join(workdir, "plugins", "ChunkBench.jar"))

    out_json = os.path.join(workdir, "bench_out.json")
    cmd = [
        "java",
        f"-Xms{heap_gb}G",
        f"-Xmx{heap_gb}G",
        "-XX:+UseCompactObjectHeaders",
    ]
    if vector:
        cmd.append("--add-modules=jdk.incubator.vector")
    if threads > 0:
        cmd.append(f"-Dmax.bg.threads={threads}")
    cmd.extend([
        "-Dbench.mode=worldgen",
        f"-Dbench.label={engine_name}",
        f"-Dbench.wgRadius={radius_chunks}",
        f"-Dbench.wgWarmupRadius={warmup_chunks}",
        f"-Dbench.out={out_json}",
        "-jar", server_jar, "--nogui",
    ])

    proc = subprocess.Popen(
        cmd,
        cwd=workdir,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    tail = []
    assert proc.stdout is not None
    for line in proc.stdout:
        tail.append(line.rstrip("\r\n"))
        if len(tail) > 40:
            tail.pop(0)

    exit_code, total_cpu_sec, peak_rss_mb = wait_child_rusage(proc)
    if exit_code != 0 or not os.path.exists(out_json):
        raise RuntimeError(f"ChunkBench failed (rc={exit_code}):\n" + "\n".join(tail))

    with open(out_json) as f:
        data = json.load(f)

    chunks = int(data["chunks"])
    if chunks != (2 * radius_chunks + 1) ** 2 or data["preloaded"] != 0:
        raise RuntimeError(f"Invalid fresh generation result: {data}")
    wall_s = float(data["wall_sec"])
    cps = float(data["chunks_per_sec"])
    bench_cpu_s = float(data["cpu_sec"])
    proc_cpu_s = float(data.get("process_cpu_sec", 0.0))
    return {
        "engine": engine_name,
        "mode": "chunkbench-mem",
        "threads": threads,
        "warmup_chunks": warmup_chunks,
        "chunks": chunks,
        "wall_s": round(wall_s, 3),
        "cps": round(cps, 2),
        "bench_cpu_s": round(bench_cpu_s, 2),
        "parallelism": round(float(data.get("parallelism", bench_cpu_s / wall_s)), 2),
        "process_cpu_s": round(proc_cpu_s, 2),
        "process_parallelism": round(float(data.get("process_parallelism", proc_cpu_s / wall_s if wall_s else 0.0)), 2),
        "cpu_ms_per_chunk": round((bench_cpu_s * 1000.0) / chunks, 2) if chunks else 0,
        "process_cpu_ms_per_chunk": round((proc_cpu_s * 1000.0) / chunks, 2) if chunks else 0,
        "alloc_mb": round(float(data.get("alloc_mb", 0)), 1),
        "alloc_kb_per_chunk": round(float(data.get("alloc_kb_per_chunk", 0)), 1),
        "gc_count": int(data.get("gc_count", 0)),
        "gc_ms": int(data.get("gc_ms", 0)),
        "total_cpu_s": round(total_cpu_sec, 2),
        "peak_rss_mb": round(peak_rss_mb, 1),
    }


def run_chunky(
    server_jar: str,
    engine_name: str,
    threads: int,
    warmup_blk: int,
    measured_blk: int,
    heap_gb: int,
    vector: bool,
    seed: str,
) -> dict:
    workdir = "/work/chunky_run"
    shutil.rmtree(workdir, ignore_errors=True)
    os.makedirs(os.path.join(workdir, "plugins", "Chunky"), exist_ok=True)
    write_spigot_configs(workdir, seed)
    shutil.copy("/opt/plugins/Chunky-Bukkit-1.5.3.jar", os.path.join(workdir, "plugins", "Chunky-Bukkit-1.5.3.jar"))
    with open(os.path.join(workdir, "plugins", "Chunky", "config.yml"), "w") as f:
        f.write("""version: 1
language: en
continue-on-restart: false
force-load-existing-chunks: true
silent: false
update-interval: 1
""")

    cmd = [
        "java",
        f"-Xms{heap_gb}G",
        f"-Xmx{heap_gb}G",
        "-XX:+UseCompactObjectHeaders",
    ]
    if vector:
        cmd.append("--add-modules=jdk.incubator.vector")
    if threads > 0:
        cmd.append(f"-Dmax.bg.threads={threads}")
    cmd.extend(["-jar", server_jar, "--nogui"])

    proc = subprocess.Popen(
        cmd,
        cwd=workdir,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )

    done_re = re.compile(r"Done \(")
    fin_re = re.compile(r"Task finished for .*?Processed:\s*([\d,]+)\s+chunks", re.IGNORECASE)
    state = "boot"
    measured_start = 0.0
    measured_wall = 0.0
    measured_chunks = 0
    cpu_before = 0.0
    cpu_after = 0.0
    tail = []

    assert proc.stdout is not None and proc.stdin is not None
    for line in proc.stdout:
        line_s = line.rstrip("\r\n")
        tail.append(line_s)
        if len(tail) > 40:
            tail.pop(0)

        if state == "boot" and done_re.search(line_s):
            state = "warmup"
            proc.stdin.write(f"chunky world world\nchunky center 0 0\nchunky radius {warmup_blk}\nchunky start\n")
            proc.stdin.flush()
        elif state == "warmup" and fin_re.search(line_s):
            state = "measured"
            cpu_before = read_proc_cpu_sec(proc.pid)
            measured_start = time.monotonic()
            proc.stdin.write(
                f"chunky center 1000000 1000000\nchunky radius {measured_blk}\nchunky start\n"
            )
            proc.stdin.flush()
        elif state == "measured":
            m = fin_re.search(line_s)
            if m:
                measured_wall = time.monotonic() - measured_start
                cpu_after = read_proc_cpu_sec(proc.pid)
                measured_chunks = int(m.group(1).replace(",", ""))
                state = "stopping"
                proc.stdin.write("stop\n")
                proc.stdin.flush()

    exit_code, total_cpu_sec, peak_rss_mb = wait_child_rusage(proc)
    if state != "stopping" or measured_chunks == 0:
        raise RuntimeError(f"Chunky failed (state={state}, rc={exit_code}):\n" + "\n".join(tail))

    bench_cpu_s = max(0.0, cpu_after - cpu_before)
    cps = measured_chunks / measured_wall
    return {
        "engine": engine_name,
        "mode": "chunky-disk",
        "threads": threads,
        "chunks": measured_chunks,
        "wall_s": round(measured_wall, 3),
        "cps": round(cps, 2),
        "bench_cpu_s": round(bench_cpu_s, 2),
        "parallelism": round(bench_cpu_s / measured_wall, 2) if measured_wall > 0 else 0,
        "cpu_ms_per_chunk": round((bench_cpu_s * 1000.0) / measured_chunks, 2),
        "total_cpu_s": round(total_cpu_sec, 2),
        "peak_rss_mb": round(peak_rss_mb, 1),
    }


def run_pillow_pregen(
    server_jar: str,
    engine_name: str,
    threads: int,
    warmup_blk: int,
    measured_blk: int,
    heap_gb: int,
    vector: bool,
    seed: str,
    workdir: str | None = None,
    snapshot: bool = False,
    *, centers: list[int],
) -> dict:
    server_jar = os.path.abspath(server_jar)
    if not os.path.isfile(server_jar):
        raise FileNotFoundError(server_jar)
    workdir = new_pregen_dir(workdir, "/work/pillow_pregen_run")
    write_spigot_configs(workdir, seed)

    cmd = [
        "java",
        f"-Xms{heap_gb}G",
        f"-Xmx{heap_gb}G",
        "-XX:+UseCompactObjectHeaders",
    ]
    if vector:
        cmd.append("--add-modules=jdk.incubator.vector")
    if threads > 0:
        cmd.append(f"-Dmax.bg.threads={threads}")
    cmd.extend(["-jar", server_jar, "--nogui"])

    result = run_pregen_process(cmd, workdir, pillow=True, warmup=warmup_blk,
                                radius=measured_blk, centers=centers, snapshot=snapshot)
    return {"engine": engine_name, "mode": "pillow-pregen-disk", "threads": threads, **result}


def run_chunky_pregen(engine: str, assets: str, workdir: str, seed: str, threads: int,
                      heap_gb: int, vector: bool, warmup: int, radius: int, centers: list[int]) -> dict:
    """Run Chunky on a clean Paper or Fabric server using local, version-pinned jars."""
    from pathlib import Path

    jars = Path(assets).resolve()
    root = Path(workdir).resolve()
    root.mkdir(parents=True, exist_ok=False)
    write_spigot_configs(str(root), seed)
    (root / "config").mkdir()
    if engine == "paper":
        server = jars / "paper.jar"
        (root / "plugins").mkdir()
        shutil.copyfile(jars / "chunky-paper.jar", root / "plugins/Chunky.jar")
        (root / "cache").mkdir()
        shutil.copyfile(jars / "vanilla.jar", root / "cache/mojang_26.3.jar")
        if threads:
            (root / "config/paper-global.yml").write_text(
                f"_version: 31\nchunk-system:\n  worker-threads: {threads}\n")
    else:
        server = jars / "fabric.jar"
        (root / "mods").mkdir()
        for name in ("c2me.jar", "fabric-api.jar", "chunky-fabric.jar"):
            shutil.copyfile(jars / name, root / "mods" / name)
        shutil.copyfile(jars / "vanilla.jar", root / "server.jar")
        if threads:
            (root / "config/c2me.toml").write_text(f"version = 3\nglobalExecutorParallelism = {threads}\n")

    cmd = ["java", f"-Xms{heap_gb}G", f"-Xmx{heap_gb}G", "-XX:+UseCompactObjectHeaders"]
    if vector:
        cmd.append("--add-modules=jdk.incubator.vector")
    cmd.extend(["-jar", str(server), "--nogui"])
    result = run_pregen_process(cmd, str(root), pillow=False, chunky=True, warmup=warmup,
                                radius=radius, centers=centers, snapshot=True)
    return {"engine": engine, "mode": "chunky-pregen-disk", "threads": threads, **result}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--target", required=True, choices=[
        "calcite", "pillow-cb", "pillow-pregen", "pillow-chunky", "stock-cb", "paper-pregen", "c2me-pregen"
    ])
    ap.add_argument("--threads", type=int, default=22)
    ap.add_argument("--radius-chunks", type=int, default=64)
    ap.add_argument("--warmup-chunks", type=int, default=32)
    ap.add_argument("--heap-gb", type=int, default=8)
    ap.add_argument("--no-vector", "--no-avx2", dest="vector", action="store_false",
                    help="Omit the Java Vector API module (default: enable JVM-selected SIMD width)")
    ap.add_argument("--seed", default=SEED)
    ap.add_argument("--pregen-dir", help="Fresh directory to create and retain for this pregen run")
    ap.add_argument("--windows", type=int, default=1, help="Fresh pregen areas measured in one server process")
    ap.add_argument("--reverse-windows", action="store_true", help="Visit the same areas in reverse order")
    ap.add_argument("--snapshot", action="store_true", help="Copy measured region files after each save flush, before stop")
    ap.add_argument("--pillow-jar", help="PillowMC jar for --target pillow-pregen")
    ap.add_argument("--calcite-dir", help="Unpacked Calcite distribution for --target calcite")
    ap.add_argument("--chunky-assets", help="Directory of Paper or C2ME and Chunky jars for the disk test")
    args = ap.parse_args()
    chunky = args.target in ("paper-pregen", "c2me-pregen")
    disk = chunky or args.target in ("calcite", "pillow-pregen")
    if chunky and not (args.chunky_assets and args.pregen_dir and args.snapshot):
        ap.error("Chunky disk targets require --chunky-assets, --pregen-dir and --snapshot")
    if args.chunky_assets and not chunky:
        ap.error("--chunky-assets requires paper-pregen or c2me-pregen")
    if disk:
        try:
            centers = pregen_centers(args.radius_chunks * 16, args.windows, args.reverse_windows)
        except ValueError as error:
            ap.error(str(error))
        if args.warmup_chunks < 0 or (args.warmup_chunks + args.radius_chunks) * 16 + 512 >= min(centers):
            ap.error("Warmup must be nonnegative and separate from the measured areas")
    elif args.windows != 1 or args.reverse_windows:
        ap.error("Window options require a pregen target")
    if args.snapshot and args.pregen_dir is None:
        ap.error("--snapshot requires --pregen-dir")
    if args.pregen_dir is not None and not disk:
        ap.error("--pregen-dir requires a pregen target")
    if args.pillow_jar and args.target != "pillow-pregen":
        ap.error("--pillow-jar requires --target pillow-pregen")
    if args.calcite_dir and args.target != "calcite":
        ap.error("--calcite-dir requires --target calcite")
    if (args.pillow_jar or args.calcite_dir) and args.pregen_dir is None:
        ap.error("supply a fresh --pregen-dir when using a custom build")

    if chunky:
        res = run_chunky_pregen(args.target.removesuffix("-pregen"), args.chunky_assets,
                                args.pregen_dir, args.seed, args.threads, args.heap_gb, args.vector,
                                args.warmup_chunks * 16, args.radius_chunks * 16, centers)
    elif args.target == "calcite":
        res = run_calcite(args.threads, args.warmup_chunks * 16, args.radius_chunks * 16, args.seed,
                          args.pregen_dir, args.calcite_dir or "/opt/calcite", args.snapshot, centers=centers)
    elif args.target == "pillow-cb":
        res = run_chunkbench(
            "/opt/servers/spigot-pillow.jar",
            "pillowmc-vector" if args.vector else "pillowmc-default",
            args.threads,
            args.warmup_chunks,
            args.radius_chunks,
            args.heap_gb,
            args.vector,
            args.seed,
        )
    elif args.target == "pillow-pregen":
        res = run_pillow_pregen(
            args.pillow_jar or "/opt/servers/spigot-pillow.jar",
            "pillowmc-pregen-vector" if args.vector else "pillowmc-pregen-default",
            args.threads,
            args.warmup_chunks * 16,
            args.radius_chunks * 16,
            args.heap_gb,
            args.vector,
            args.seed,
            args.pregen_dir,
            args.snapshot,
            centers=centers,
        )
    elif args.target == "pillow-chunky":
        res = run_chunky(
            "/opt/servers/spigot-pillow.jar",
            "pillowmc-chunky",
            args.threads,
            args.warmup_chunks * 16,
            args.radius_chunks * 16,
            args.heap_gb,
            args.vector,
            args.seed,
        )
    elif args.target == "stock-cb":
        res = run_chunkbench(
            "/opt/servers/spigot-stock.jar",
            "stock-spigot-26.3",
            args.threads,
            args.warmup_chunks,
            args.radius_chunks,
            args.heap_gb,
            False,
            args.seed,
        )
    print("BENCH_JSON:" + json.dumps(res), flush=True)


if __name__ == "__main__":
    main()
