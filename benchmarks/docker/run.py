#!/usr/bin/env python3
"""Unified Linux benchmark runner for Calcite 26.3, PillowMC, and Stock Spigot 26.3."""
import argparse
import glob
import json
import os
import re
import shutil
import subprocess
import time

SEED = "114862964781274189"
CLK_TCK = os.sysconf(os.sysconf_names["SC_CLK_TCK"])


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


def snapshot_regions(workdir: str, radius: int) -> None:
    """Preserve the target region files after timing and before sending stop."""
    region = os.path.join(workdir, "world", "dimensions", "minecraft", "overworld", "region")
    dest = os.path.join(workdir, "at-completion")
    os.mkdir(dest)
    first = (1_000_000 - radius) >> 9
    last = (1_000_000 + radius) >> 9
    for z in range(first, last + 1):
        for x in range(first, last + 1):
            src = os.path.join(region, f"r.{x}.{z}.mca")
            if os.path.isfile(src):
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


def run_calcite(threads: int, warmup_blk: int, measured_blk: int, seed: str,
                workdir: str | None = None, calcite_dir: str = "/opt/calcite",
                snapshot: bool = False) -> dict:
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
""")
    with open(os.path.join(workdir, "calcite.properties"), "w") as f:
        f.write(f"""console-dashboard=off
record-inputs=false
chunk-workers={threads}
""")

    stage_file = os.path.join(workdir, "stage-times.txt")
    proc = subprocess.Popen(
        [calcite_bin, "--stage-times", stage_file],
        cwd=workdir,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )

    ready_re = re.compile(r"Done \(|Listening on|Server ready|ready for")
    done_re = re.compile(r"Pregen \S+ done:\s*(\d+)\s+chunks")

    state = "boot"
    measured_start = 0.0
    measured_wall = 0.0
    measured_chunks = 0
    cpu_before = 0.0
    cpu_after = 0.0
    tail = []

    assert proc.stdout is not None and proc.stdin is not None
    snapshot_error = None
    for line in proc.stdout:
        line_s = line.rstrip("\r\n")
        tail.append(line_s)
        if len(tail) > 40:
            tail.pop(0)

        if state == "boot" and ready_re.search(line_s):
            state = "warmup"
            proc.stdin.write(f"pregen center 0 0\npregen radius {warmup_blk}\npregen start\n")
            proc.stdin.flush()
        elif state == "warmup" and done_re.search(line_s):
            state = "measured"
            cpu_before = read_proc_cpu_sec(proc.pid)
            measured_start = time.monotonic()
            proc.stdin.write(f"pregen center 1000000 1000000\npregen radius {measured_blk}\npregen start\n")
            proc.stdin.flush()
        elif state == "measured":
            m = done_re.search(line_s)
            if m:
                measured_wall = time.monotonic() - measured_start
                cpu_after = read_proc_cpu_sec(proc.pid)
                measured_chunks = int(m.group(1))
                state = "stopping"
                if snapshot:
                    try:
                        snapshot_regions(workdir, measured_blk)
                    except OSError as error:
                        snapshot_error = error
                proc.stdin.write("stop\n")
                proc.stdin.flush()

    exit_code, total_cpu_sec, peak_rss_mb = wait_child_rusage(proc)
    if snapshot_error:
        raise snapshot_error
    if exit_code != 0 or state != "stopping" or measured_chunks == 0:
        raise RuntimeError(f"Calcite failed (state={state}, rc={exit_code}):\n" + "\n".join(tail))

    stage_times = ""
    if os.path.exists(stage_file):
        with open(stage_file) as sf:
            stage_times = sf.read().strip()

    bench_cpu_s = max(0.0, cpu_after - cpu_before)
    cps = measured_chunks / measured_wall
    return {
        "engine": "calcite-26.3-linux",
        "mode": "pregen-disk",
        "threads": threads,
        "chunks": measured_chunks,
        "wall_s": round(measured_wall, 3),
        "cps": round(cps, 2),
        "bench_cpu_s": round(bench_cpu_s, 2),
        "parallelism": round(bench_cpu_s / measured_wall, 2) if measured_wall > 0 else 0,
        "cpu_ms_per_chunk": round((bench_cpu_s * 1000.0) / measured_chunks, 2),
        "total_cpu_s": round(total_cpu_sec, 2),
        "peak_rss_mb": round(peak_rss_mb, 1),
        "stage_times": stage_times,
    }


def run_chunkbench(
    server_jar: str,
    engine_name: str,
    threads: int,
    warmup_chunks: int,
    radius_chunks: int,
    heap_gb: int,
    avx2: bool,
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
    if avx2:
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
    avx2: bool,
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
    if avx2:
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
    avx2: bool,
    seed: str,
    workdir: str | None = None,
    snapshot: bool = False,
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
    if avx2:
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

    ready_re = re.compile(r"Done \(")
    done_re = re.compile(r"\[PillowMC\] Pregen \S+ done:\s*(\d+)\s+chunks")
    state = "boot"
    measured_start = 0.0
    measured_wall = 0.0
    measured_chunks = 0
    cpu_before = 0.0
    cpu_after = 0.0
    tail = []
    failed = False
    jit_before = {}
    jit_after = {}
    snapshot_error = None

    assert proc.stdout is not None and proc.stdin is not None
    for line in proc.stdout:
        line_s = line.rstrip("\r\n")
        tail.append(line_s)
        if len(tail) > 40:
            tail.pop(0)

        if not failed and ("/ERROR]" in line_s or "/SEVERE]" in line_s or
                           re.search(r"\[PillowMC\] Pregen .* (failed|error:)", line_s)):
            failed = True
            if state != "stopping":
                try:
                    proc.stdin.write("stop\n")
                    proc.stdin.flush()
                except BrokenPipeError:
                    pass  # wait_child_rusage still needs to reap the process.
        if failed:
            continue
        if state == "boot" and ready_re.search(line_s):
            if warmup_blk > 0:
                state = "warmup"
                proc.stdin.write(f"pillow pregen 0 0 {warmup_blk}\n")
                proc.stdin.flush()
            else:
                state = "measured"
                jit_before = compiler_ticks(proc.pid)
                cpu_before = read_proc_cpu_sec(proc.pid)
                measured_start = time.monotonic()
                proc.stdin.write(f"pillow pregen 1000000 1000000 {measured_blk}\n")
                proc.stdin.flush()
        elif state == "warmup" and done_re.search(line_s):
            state = "measured"
            jit_before = compiler_ticks(proc.pid)
            cpu_before = read_proc_cpu_sec(proc.pid)
            measured_start = time.monotonic()
            proc.stdin.write(f"pillow pregen 1000000 1000000 {measured_blk}\n")
            proc.stdin.flush()
        elif state == "measured":
            m = done_re.search(line_s)
            if m:
                measured_wall = time.monotonic() - measured_start
                cpu_after = read_proc_cpu_sec(proc.pid)
                jit_after = compiler_ticks(proc.pid)
                measured_chunks = int(m.group(1))
                state = "stopping"
                if snapshot:
                    try:
                        snapshot_regions(workdir, measured_blk)
                    except OSError as error:
                        snapshot_error = error
                proc.stdin.write("stop\n")
                proc.stdin.flush()

    exit_code, total_cpu_sec, peak_rss_mb = wait_child_rusage(proc)
    if snapshot_error:
        raise snapshot_error
    expected = (2 * (measured_blk // 16) + 1) ** 2
    if failed or exit_code != 0 or state != "stopping" or measured_chunks != expected:
        raise RuntimeError(f"PillowMC pregen failed (state={state}, rc={exit_code}):\n" + "\n".join(tail))

    bench_cpu_s = max(0.0, cpu_after - cpu_before)
    cps = measured_chunks / measured_wall
    # Only count compiler threads visible in both snapshots. This is part of
    # bench_cpu_s, and can undercount if a compiler thread starts or exits.
    common = jit_before.keys() & jit_after.keys()
    jit_ticks = sum(max(0, jit_after[tid] - jit_before[tid]) for tid in common)
    return {
        "engine": engine_name,
        "mode": "pillow-pregen-disk",
        "compiler_cpu_s": round(jit_ticks / CLK_TCK, 2) if common else None,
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


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--target", required=True, choices=[
        "calcite", "pillow-cb", "pillow-pregen", "pillow-chunky", "stock-cb"
    ])
    ap.add_argument("--threads", type=int, default=22)
    ap.add_argument("--radius-chunks", type=int, default=64)
    ap.add_argument("--warmup-chunks", type=int, default=32)
    ap.add_argument("--heap-gb", type=int, default=8)
    ap.add_argument("--no-avx2", action="store_true")
    ap.add_argument("--seed", default=SEED)
    ap.add_argument("--pregen-dir", help="Fresh directory to create and retain for this pregen run")
    ap.add_argument("--snapshot", action="store_true", help="Copy measured region files at command completion, before stop")
    ap.add_argument("--pillow-jar", help="PillowMC jar for --target pillow-pregen")
    ap.add_argument("--calcite-dir", help="Unpacked Calcite distribution for --target calcite")
    args = ap.parse_args()
    if args.snapshot and args.pregen_dir is None:
        ap.error("--snapshot requires --pregen-dir")
    if args.pregen_dir is not None and args.target not in ("pillow-pregen", "calcite"):
        ap.error("--pregen-dir requires a pregen target")
    if args.pillow_jar and args.target != "pillow-pregen":
        ap.error("--pillow-jar requires --target pillow-pregen")
    if args.calcite_dir and args.target != "calcite":
        ap.error("--calcite-dir requires --target calcite")
    if (args.pillow_jar or args.calcite_dir) and args.pregen_dir is None:
        ap.error("supply a fresh --pregen-dir when using a custom build")

    if args.target == "calcite":
        res = run_calcite(args.threads, args.warmup_chunks * 16, args.radius_chunks * 16, args.seed,
                          args.pregen_dir, args.calcite_dir or "/opt/calcite", args.snapshot)
    elif args.target == "pillow-cb":
        res = run_chunkbench(
            "/opt/servers/spigot-pillow.jar",
            "pillowmc-avx2" if not args.no_avx2 else "pillowmc-default",
            args.threads,
            args.warmup_chunks,
            args.radius_chunks,
            args.heap_gb,
            not args.no_avx2,
            args.seed,
        )
    elif args.target == "pillow-pregen":
        res = run_pillow_pregen(
            args.pillow_jar or "/opt/servers/spigot-pillow.jar",
            "pillowmc-pregen-avx2" if not args.no_avx2 else "pillowmc-pregen-default",
            args.threads,
            args.warmup_chunks * 16,
            args.radius_chunks * 16,
            args.heap_gb,
            not args.no_avx2,
            args.seed,
            args.pregen_dir,
            args.snapshot,
        )
    elif args.target == "pillow-chunky":
        res = run_chunky(
            "/opt/servers/spigot-pillow.jar",
            "pillowmc-chunky",
            args.threads,
            args.warmup_chunks * 16,
            args.radius_chunks * 16,
            args.heap_gb,
            not args.no_avx2,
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
