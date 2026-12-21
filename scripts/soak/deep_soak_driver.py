#!/usr/bin/env python3
"""
PillowMC Deep Multi-Subsystem Soak & Reboot Integrity Driver (Linux).

Exercises Waves 1-16 on normal non-flat terrain with structures ON across Overworld,
Nether, and The End, monitors /proc RSS/HWM/FD/Threads + JVM GC pauses + Netty paranoid
leak detection, then runs:
  1. RegionIntegrityScanner on the raw soaked .mca files (zero corrupt chunks)
  2. PillowMC reboot verification (exact 192 hopper items, PDC sentinels, biome/heightmap digests)
  3. Stock Spigot world-compatibility round-trip verification (identical verify plugin)
"""
import argparse
import hashlib
import json
import math
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import zipfile
from pathlib import Path

PROTOCOL_BY_VERSION = {
    "26.4.1": 779,
    "26.4": 778,
    "26.3": 777,
    "26.2": 776,
    "26.1.2": 775,
    "1.21.11": 774,
}

ANSI_RE = re.compile(r"\x1b\[[0-9;]*[a-zA-Z]|§[0-9a-fk-or]", re.IGNORECASE)

FATAL_PATTERNS = [
    re.compile(r"\bLEAK:", re.IGNORECASE),
    re.compile(r"ResourceLeakDetector", re.IGNORECASE),
    re.compile(r"OutOfMemoryError"),
    re.compile(r"The server has stopped responding"),
    re.compile(r"CrashReport"),
    re.compile(r"DEEP_SOAK_FATAL_INIT"),
    re.compile(r"DEEP_SOAK_ERROR"),
    re.compile(r"DEEP_SOAK_VERIFY_FAILED"),
    re.compile(r"DEEP_SOAK_ASYNC_CHUNK_FAIL"),
    re.compile(r"DEEP_SOAK_TEARDOWN_ERR"),
    re.compile(r"AssertionError"),
    re.compile(r"Corrupt zlib/libdeflate"),
    re.compile(r"HOPPER ITEM CONSERVATION FAILED"),
    re.compile(r"REBOOT HOPPER CONSERVATION FAILED"),
]

# Catch I/O, storage, channel, unhandled exceptions, ERROR/SEVERE log lines, and Watchdog failures
EXCEPTION_LINE_RE = re.compile(
    r"(?:Exception in thread|Encountered an unexpected exception|java\.(?:lang|io|nio\.(?:file|channels))\.[A-Za-z]+Exception"
    r"|Unhandled exception|Watchdog|Failed to store chunk|Failed to read chunk|Failed to save chunk"
    r"|Batched chunk save failed|Unable to sync region header|Unable to remove obsolete external chunk"
    r"|Failed to restore region header|\[Server thread/ERROR\]|SEVERE\]:)"
)


def exact_version_re(version: str) -> re.Pattern:
    return re.compile(rf"Starting minecraft server version {re.escape(version)}(?:\s|$)")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def strip_ansi(s: str) -> str:
    return ANSI_RE.sub("", s)


def pick_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def extract_libraries(bootstrap_jar: Path, dest_root: Path) -> str:
    fp = sha256_file(bootstrap_jar)[:16]
    dest_dir = dest_root / f"libs-{fp}"
    libs_root = dest_dir / "META-INF" / "libraries"
    if not libs_root.exists():
        dest_dir.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(bootstrap_jar, "r") as zf:
            for member in zf.namelist():
                if member.startswith("META-INF/libraries/") and member.endswith(".jar"):
                    zf.extract(member, dest_dir)
    jars = sorted(str(p) for p in libs_root.rglob("*.jar"))
    if not jars:
        raise RuntimeError(f"No library JARs extracted from {bootstrap_jar}")
    return os.pathsep.join(jars)


def compile_plugin(jdk: Path, lib_cp: str, plugin_src: Path, work_dir: Path, mc_version: str) -> Path:
    classes_dir = work_dir / "plugin-classes"
    if classes_dir.exists():
        shutil.rmtree(classes_dir)
    classes_dir.mkdir(parents=True, exist_ok=True)
    javac = str(jdk / "bin" / "javac")
    jar_bin = str(jdk / "bin" / "jar")

    res = subprocess.run(
        [javac, "-proc:none", "-encoding", "UTF-8", "-cp", lib_cp, "-d", str(classes_dir), str(plugin_src)],
        capture_output=True,
        text=True,
        timeout=90,
    )
    if res.returncode != 0:
        raise RuntimeError(f"Failed to compile {plugin_src}:\n{res.stdout}\n{res.stderr}")

    api_ver = "1.21" if mc_version.startswith("1.21") else "26.1"
    (classes_dir / "plugin.yml").write_text(
        f"name: DeepSoak\nversion: 1.0\napi-version: '{api_ver}'\nmain: dev.pillowmc.soak.DeepSoakPlugin\n",
        encoding="utf-8",
    )
    plugin_jar = work_dir / "DeepSoak.jar"
    res2 = subprocess.run(
        [jar_bin, "cf", str(plugin_jar), "-C", str(classes_dir), "."],
        capture_output=True,
        text=True,
        timeout=60,
    )
    if res2.returncode != 0:
        raise RuntimeError(f"Failed to jar {plugin_jar}:\n{res2.stdout}\n{res2.stderr}")
    return plugin_jar


def compile_scanner(jdk: Path, lib_cp: str, scanner_src: Path, work_dir: Path) -> str:
    classes_dir = work_dir / "scanner-classes"
    if classes_dir.exists():
        shutil.rmtree(classes_dir)
    classes_dir.mkdir(parents=True, exist_ok=True)
    javac = str(jdk / "bin" / "javac")
    res = subprocess.run(
        [javac, "-proc:none", "-encoding", "UTF-8", "-cp", lib_cp, "-d", str(classes_dir), str(scanner_src)],
        capture_output=True,
        text=True,
        timeout=90,
    )
    if res.returncode != 0:
        raise RuntimeError(f"Failed to compile {scanner_src}:\n{res.stdout}\n{res.stderr}")
    return f"{classes_dir}{os.pathsep}{lib_cp}"


def write_server_config(server_dir: Path, port: int, low_heap: bool) -> None:
    server_dir.mkdir(parents=True, exist_ok=True)
    (server_dir / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    vd = 6 if low_heap else 10
    sd = 4 if low_heap else 8
    props = [
        f"server-port={port}",
        "server-ip=127.0.0.1",
        "online-mode=false",
        "level-name=world",
        "level-type=minecraft\\:normal",
        "level-seed=4815162342",
        "generate-structures=true",
        "allow-nether=true",
        "allow-flight=true",
        "difficulty=normal",
        "spawn-protection=0",
        "network-compression-threshold=256",
        f"view-distance={vd}",
        f"simulation-distance={sd}",
        "max-tick-time=60000",
        "enable-query=false",
        "enable-rcon=false",
        "snooper-enabled=false",
        "",
    ]
    (server_dir / "server.properties").write_text("\n".join(props), encoding="utf-8")
    (server_dir / "bukkit.yml").write_text(
        "settings:\n  allow-end: true\n  warn-on-overload: true\n", encoding="utf-8"
    )
    (server_dir / "spigot.yml").write_text(
        "settings:\n  restart-on-crash: false\n  timeout-time: 60\n", encoding="utf-8"
    )


def resolve_server_pid(root_pid: int) -> int:
    """Follow child processes (e.g., JDK 21 bootstrap launcher -> server JVM) to the active leaf java PID."""
    cur = root_pid
    visited = {cur}
    while True:
        children = []
        try:
            task_dir = Path(f"/proc/{cur}/task")
            for tid in task_dir.iterdir():
                cfile = tid / "children"
                if cfile.exists():
                    for tok in cfile.read_text(encoding="utf-8", errors="replace").split():
                        cpid = int(tok)
                        if cpid not in visited:
                            children.append(cpid)
        except Exception:
            break
        if not children:
            break
        # Pick the child with largest VmRSS (the actual server JVM, not a transient helper)
        best = None
        best_rss = -1
        for cpid in children:
            visited.add(cpid)
            try:
                status = Path(f"/proc/{cpid}/status").read_text(encoding="utf-8", errors="replace")
                rss = 0
                for ln in status.splitlines():
                    if ln.startswith("VmRSS:"):
                        rss = int(ln.split()[1])
                        break
                if rss > best_rss:
                    best_rss = rss
                    best = cpid
            except Exception:
                pass
        if best is None:
            break
        cur = best
    return cur


def read_proc_metrics(pid: int) -> dict | None:
    target = resolve_server_pid(pid)
    out = {"pid": target, "rss_mb": 0.0, "hwm_mb": 0.0, "threads": 0, "fds": 0, "cpu_sec": 0.0}
    try:
        status = Path(f"/proc/{target}/status").read_text(encoding="utf-8", errors="replace")
        for line in status.splitlines():
            if line.startswith("VmRSS:"):
                out["rss_mb"] = round(int(line.split()[1]) / 1024.0, 2)
            elif line.startswith("VmHWM:"):
                out["hwm_mb"] = round(int(line.split()[1]) / 1024.0, 2)
            elif line.startswith("Threads:"):
                out["threads"] = int(line.split()[1])
        out["fds"] = len(os.listdir(f"/proc/{target}/fd"))
        stat = Path(f"/proc/{target}/stat").read_text(encoding="utf-8", errors="replace")
        rparen = stat.rfind(")")
        fields = stat[rparen + 2 :].split()
        utime = int(fields[11])
        stime = int(fields[12])
        clk = os.sysconf(os.sysconf_names["SC_CLK_TCK"])
        out["cpu_sec"] = round((utime + stime) / clk, 2)
    except Exception:
        return None
    if out["rss_mb"] <= 0.0 or out["hwm_mb"] <= 0.0 or out["fds"] <= 0 or out["threads"] <= 0:
        return None
    return out


def capture_diagnostics(jdk: Path, pid: int, out_path: Path) -> None:
    target = resolve_server_pid(pid)
    jcmd = str(jdk / "bin" / "jcmd")
    chunks = []
    for cmd_args in (["GC.class_histogram"], ["Thread.print"]):
        try:
            r = subprocess.run([jcmd, str(target), *cmd_args], capture_output=True, text=True, timeout=20)
            lines = r.stdout.splitlines()
            if cmd_args[0] == "GC.class_histogram":
                lines = lines[:60]
            chunks.append(f"=== jcmd {cmd_args[0]} ===\n" + "\n".join(lines))
        except Exception as e:
            chunks.append(f"=== jcmd {cmd_args[0]} failed: {e} ===")
    out_path.write_text("\n\n".join(chunks) + "\n", encoding="utf-8")


def parse_gc_log(soak_dir: Path) -> dict:
    # Pick the largest gc-*.log (so Auto-AOT child JVMs never overwrite the main server GC log!)
    candidates = sorted(soak_dir.glob("gc*.log"), key=lambda p: p.stat().st_size if p.exists() else 0, reverse=True)
    if not candidates or not candidates[0].exists():
        return {"present": False, "young_count": 0, "mixed_count": 0, "full_count": 0, "p95_ms": 0.0, "max_ms": 0.0}
    gc_log_path = candidates[0]
    pauses = []
    young = 0
    mixed = 0
    full = 0
    # Example G1 line: [..][info][gc] GC(12) Pause Young (Normal) (G1 Evacuation Pause) 512M->180M(1024M) 14.321ms
    # Example Pause Full: GC(45) Pause Full (...) ... 182.4ms
    pause_re = re.compile(r"GC\(\d+\)\s+Pause\s+(Young|Full|Remark|Cleanup)(.*?)\s+([0-9.]+)ms\s*$")
    for line in gc_log_path.read_text(encoding="utf-8", errors="replace").splitlines():
        m = pause_re.search(line)
        if not m:
            continue
        kind, detail, ms_str = m.group(1), m.group(2), m.group(3)
        ms = float(ms_str)
        pauses.append(ms)
        if kind == "Full":
            full += 1
        elif kind == "Young":
            if "Mixed" in detail:
                mixed += 1
            else:
                young += 1
    pauses.sort()
    def pct(p: float) -> float:
        if not pauses:
            return 0.0
        idx = min(len(pauses) - 1, int(math.ceil(p * len(pauses))) - 1)
        return round(pauses[idx], 2)

    return {
        "present": True,
        "total_pauses": len(pauses),
        "young_count": young,
        "mixed_count": mixed,
        "full_count": full,
        "p50_ms": pct(0.50),
        "p95_ms": pct(0.95),
        "p99_ms": pct(0.99),
        "max_ms": round(pauses[-1], 2) if pauses else 0.0,
    }


def ols_slope(xs: list[float], ys: list[float]) -> float:
    n = len(xs)
    if n < 2:
        return 0.0
    mx = sum(xs) / n
    my = sum(ys) / n
    num = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
    den = sum((x - mx) ** 2 for x in xs)
    return 0.0 if den == 0.0 else num / den


def analyze_metrics(samples: list[dict], duration_sec: int, low_heap: bool, failed_samples: int = 0) -> dict:
    min_required = max(3, int(duration_sec / 25))
    if len(samples) < min_required:
        return {
            "ok": False,
            "reason": f"Insufficient valid /proc samples ({len(samples)} < {min_required}, failed={failed_samples})",
            "samples": len(samples),
            "failed_samples": failed_samples,
        }
    warmup_cutoff = max(30.0, duration_sec * 0.25)
    post = [s for s in samples if s["elapsed_sec"] >= warmup_cutoff]
    if len(post) < 3:
        post = samples[len(samples) // 3 :]

    t_min = [s["elapsed_sec"] / 60.0 for s in post]
    rss = [s["rss_mb"] for s in post]
    fds = [s["fds"] for s in post]
    threads = [s["threads"] for s in post]

    rss_slope = round(ols_slope(t_min, rss), 3)
    rss_start = rss[0]
    rss_end = rss[-1]
    rss_peak = max(s["hwm_mb"] for s in samples)
    rss_net = round(rss_end - rss_start, 2)
    fd_delta = max(fds) - min(fds)
    thread_delta = max(threads) - min(threads)

    # Slope threshold tightens on longer runs; allow bounded warm-up stabilization on short smoke runs
    max_slope = 12.0 if duration_sec < 300 else (5.0 if duration_sec < 1200 else 3.0)
    if low_heap:
        max_slope = min(max_slope, 4.0)

    # RegionFileStorage caches up to 256 .mca FDs per storage (64 when maxMemory <= 1 GiB)
    # across 3 dimensions x 3 storages (region, entities, poi) = 9 caches -> legitimate ceiling ~2500 (750 low-heap).
    fd_ceiling = 900 if low_heap else 2800
    fd_slope = round(ols_slope(t_min, [float(v) for v in fds]), 2)

    issues = []
    if failed_samples > max(1, len(samples) // 5):
        issues.append(f"Excessive failed /proc samples: failed={failed_samples} valid={len(samples)}")
    last_elapsed = samples[-1]["elapsed_sec"]
    if duration_sec >= 60 and last_elapsed < max(30.0, duration_sec - 45.0):
        issues.append(f"Telemetry coverage ended early: last_sample={last_elapsed}s < {duration_sec - 45}s")
    if rss_slope > max_slope and rss_net > 256.0:
        issues.append(f"RSS upward drift: slope={rss_slope} MiB/min net=+{rss_net} MiB")
    if max(fds) > fd_ceiling:
        issues.append(f"FD ceiling exceeded: max={max(fds)} > {fd_ceiling}")
    if duration_sec >= 600 and fd_slope > 20.0 and fd_delta > 400:
        issues.append(f"Post-warmup FD leak: slope={fd_slope}/min delta={fd_delta} (min={min(fds)}, max={max(fds)})")
    if thread_delta > 32:
        issues.append(f"Thread growth delta={thread_delta} (min={min(threads)}, max={max(threads)})")

    return {
        "ok": len(issues) == 0,
        "issues": issues,
        "samples": len(samples),
        "failed_samples": failed_samples,
        "last_sample_sec": last_elapsed,
        "post_warmup_samples": len(post),
        "rss_post_start_mb": rss_start,
        "rss_post_end_mb": rss_end,
        "rss_peak_hwm_mb": rss_peak,
        "rss_slope_mb_per_min": rss_slope,
        "rss_net_growth_mb": rss_net,
        "fd_min": min(fds),
        "fd_max": max(fds),
        "fd_slope_per_min": fd_slope,
        "thread_min": min(threads),
        "thread_max": max(threads),
    }


def detect_java_major(jdk: Path) -> int:
    r = subprocess.run([str(jdk / "bin" / "java"), "-version"], capture_output=True, text=True, timeout=20)
    txt = r.stdout + "\n" + r.stderr
    m = re.search(r'version "(\d+)', txt)
    if not m:
        raise RuntimeError(f"Could not detect Java major from {jdk}: {txt}")
    return int(m.group(1))


def run_soak_phase(args, work_dir: Path, plugin_jar: Path, jdk: Path, java_major: int) -> dict:
    soak_dir = work_dir / "soak"
    if soak_dir.exists():
        shutil.rmtree(soak_dir)
    port = pick_free_port()
    write_server_config(soak_dir, port, args.low_heap)
    (soak_dir / "plugins").mkdir(parents=True, exist_ok=True)
    shutil.copy2(plugin_jar, soak_dir / "plugins" / "DeepSoak.jar")

    state_file = soak_dir / "soak-state.properties"
    gc_log_pattern = str(soak_dir / "gc-%p.log")
    server_log = soak_dir / "server.log"
    metrics_path = work_dir / "metrics.jsonl"

    xms = 256 if args.low_heap else min(512, args.heap_mb)
    xmx = 512 if args.low_heap else args.heap_mb
    proto = PROTOCOL_BY_VERSION[args.version]
    expect_native_aes = "true" if not args.version.startswith("1.21") else "false"

    cmd = [
        str(jdk / "bin" / "java"),
        f"-Xms{xms}M",
        f"-Xmx{xmx}M",
    ]
    if java_major >= 25:
        cmd.append("-XX:+UseCompactObjectHeaders")
    cmd.extend([
        "-Dio.netty.leakDetection.level=paranoid",
        f"-Xlog:gc*:file={gc_log_pattern}:time,uptime,level,tags",
        "-Dpillow.soak.mode=soak",
        f"-Dpillow.soak.durationSec={args.duration}",
        f"-Dpillow.soak.bots={args.bots}",
        f"-Dpillow.soak.protocol={proto}",
        f"-Dpillow.soak.expectNativeAes={expect_native_aes}",
        f"-Dpillow.soak.lowHeap={'true' if args.low_heap else 'false'}",
        f"-Dpillow.soak.stateFile={state_file}",
        "-jar",
        str(Path(args.pillow_jar).resolve()),
        "--nogui",
    ])

    print(f"[SOAK] Starting PillowMC {args.version} (duration={args.duration}s heap={xmx}M bots={args.bots} port={port})", flush=True)
    proc = subprocess.Popen(
        cmd,
        cwd=str(soak_dir),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )

    ver_rx = exact_version_re(args.version)
    state = {
        "booted": False,
        "version_ok": False,
        "started": False,
        "complete": False,
        "complete_line": "",
        "last_telemetry": "",
        "fatal_lines": [],
        "exception_lines": [],
        "ready_banner": False,
        "start_ts": time.monotonic(),
    }

    log_fp = server_log.open("w", encoding="utf-8")

    def reader_thread():
        for raw in proc.stdout:
            log_fp.write(raw)
            log_fp.flush()
            line = strip_ansi(raw).rstrip()
            if ver_rx.search(line):
                state["version_ok"] = True
            if "[PillowMC] Ready on Java" in line:
                state["ready_banner"] = True
            if not state["booted"] and "Done (" in line:
                state["booted"] = True
                print(f"[SOAK] Booted: {line}", flush=True)
            if "DEEP_SOAK_STARTED" in line:
                state["started"] = True
                state["start_ts"] = time.monotonic()
                print(f"[SOAK] {line}", flush=True)
            if "DEEP_SOAK_TELEMETRY" in line:
                state["last_telemetry"] = line
                print(f"[SOAK] {line}", flush=True)
            if "DEEP_SOAK_COMPLETE" in line:
                state["complete"] = True
                state["complete_line"] = line
                print(f"[SOAK] {line}", flush=True)
            for pat in FATAL_PATTERNS:
                if pat.search(line):
                    state["fatal_lines"].append(line)
                    break
            if EXCEPTION_LINE_RE.search(line):
                state["exception_lines"].append(line)

    t_reader = threading.Thread(target=reader_thread, daemon=True)
    t_reader.start()

    samples = []
    failed_samples = 0
    next_sample = time.monotonic() + 10.0
    next_cmd = time.monotonic() + 45.0
    hard_deadline = time.monotonic() + args.duration + 300.0
    aborted = False

    with metrics_path.open("w", encoding="utf-8") as mf:
        while proc.poll() is None:
            now = time.monotonic()
            if state["fatal_lines"]:
                print(f"[SOAK] FATAL detected: {state['fatal_lines'][0]}", flush=True)
                capture_diagnostics(jdk, proc.pid, work_dir / "diag_failure.txt")
                try:
                    proc.stdin.write("stop\n")
                    proc.stdin.flush()
                except Exception:
                    pass
                aborted = True
                break
            if now > hard_deadline:
                print("[SOAK] Hard timeout exceeded! Capturing diagnostics & stopping.", flush=True)
                capture_diagnostics(jdk, proc.pid, work_dir / "diag_timeout.txt")
                try:
                    proc.stdin.write("stop\n")
                    proc.stdin.flush()
                except Exception:
                    pass
                aborted = True
                break
            if state["started"] and not state["complete"] and now >= next_sample:
                next_sample = now + 15.0
                pm = read_proc_metrics(proc.pid)
                if pm is not None:
                    pm["elapsed_sec"] = round(now - state["start_ts"], 1)
                    samples.append(pm)
                    mf.write(json.dumps(pm) + "\n")
                    mf.flush()
                else:
                    failed_samples += 1
            if state["started"] and now >= next_cmd and not state["complete"]:
                next_cmd = now + 60.0
                try:
                    proc.stdin.write("pillow memory\npillow status\n")
                    proc.stdin.flush()
                except Exception:
                    pass
            time.sleep(0.5)

    try:
        proc.wait(timeout=60)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=10)
    t_reader.join(timeout=10)
    log_fp.close()

    gc_stats = parse_gc_log(soak_dir)
    mem_stats = analyze_metrics(samples, args.duration, args.low_heap, failed_samples=failed_samples)

    # Check GC health (require valid GC log with parsed pause events!)
    gc_ok = True
    gc_issues = []
    if not gc_stats.get("present") or gc_stats.get("total_pauses", 0) <= 0:
        gc_ok = False
        gc_issues.append("Missing or unparseable GC log (0 parsed pauses)")
    max_full_gc = 8 if args.low_heap else 2
    if gc_stats.get("full_count", 0) > max_full_gc:
        gc_ok = False
        gc_issues.append(f"Full GC storm: full_count={gc_stats['full_count']} > {max_full_gc}")
    if gc_stats.get("p95_ms", 0.0) > (250.0 if args.low_heap else 150.0):
        gc_ok = False
        gc_issues.append(f"High P95 GC pause: {gc_stats['p95_ms']}ms")

    ok = (
        not aborted
        and proc.returncode == 0
        and state["version_ok"]
        and state["ready_banner"]
        and state["started"]
        and state["complete"]
        and len(state["fatal_lines"]) == 0
        and len(state["exception_lines"]) == 0
        and state_file.exists()
        and mem_stats["ok"]
        and gc_ok
    )

    return {
        "ok": ok,
        "exit_code": proc.returncode,
        "aborted": aborted,
        "version_ok": state["version_ok"],
        "ready_banner": state["ready_banner"],
        "started": state["started"],
        "complete": state["complete"],
        "complete_line": state["complete_line"],
        "last_telemetry": state["last_telemetry"],
        "fatal_lines": state["fatal_lines"][:10],
        "exception_lines": state["exception_lines"][:10],
        "gc": {**gc_stats, "ok": gc_ok, "issues": gc_issues},
        "memory": mem_stats,
        "soak_dir": str(soak_dir),
        "state_file": str(state_file),
    }


def run_region_scanner(jdk: Path, scanner_cp: str, soak_dir: Path, work_dir: Path) -> dict:
    print("[SCAN] Running RegionIntegrityScanner on soaked world...", flush=True)
    cmd = [
        str(jdk / "bin" / "java"),
        "-Xmx1024M",
        "-cp",
        scanner_cp,
        "RegionIntegrityScanner",
        "--world",
        str(soak_dir / "world"),
        "--no-zero-mca",
        "--require-dimension",
        "overworld",
        "--require-dimension",
        "nether",
        "--require-chunk",
        "overworld:20,20",
        "--require-chunk",
        "overworld:21,20",
        "--require-chunk",
        "overworld:60,60",
        "--require-chunk",
        "overworld:-60,-60",
        "--require-chunk",
        "nether:20,-20",
        "--min-chunks",
        "25",
    ]
    res = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    log_path = work_dir / "region-scan.log"
    log_path.write_text(res.stdout + "\n" + res.stderr, encoding="utf-8")
    m = re.search(
        r"REGION_INTEGRITY_OK mcaFiles=(\d+) terrainChunks=(\d+) entityChunks=(\d+) poiChunks=(\d+)",
        res.stdout + "\n" + res.stderr,
    )
    ok = res.returncode == 0 and m is not None
    mca_files = int(m.group(1)) if m else 0
    terrain_chunks = int(m.group(2)) if m else 0
    entity_chunks = int(m.group(3)) if m else 0
    poi_chunks = int(m.group(4)) if m else 0

    # Also scan The End (DIM1 or 26.3+ dimensions/minecraft/the_end)
    end_candidates = [
        soak_dir / "world_the_end" / "dimensions" / "minecraft" / "the_end",
        soak_dir / "world_the_end" / "DIM1",
        soak_dir / "world" / "dimensions" / "minecraft" / "the_end",
        soak_dir / "world" / "DIM1",
    ]
    end_dir = next((p for p in end_candidates if p.is_dir() and (p / "region").is_dir()), None)
    end_ok = False
    end_terrain = 0
    if end_dir is not None:
        end_cmd = [
            str(jdk / "bin" / "java"),
            "-Xmx1024M",
            "-cp",
            scanner_cp,
            "RegionIntegrityScanner",
            "--world",
            str(end_dir),
            "--no-zero-mca",
            "--require-chunk",
            "overworld:20,20",
            "--min-chunks",
            "5",
        ]
        res_end = subprocess.run(end_cmd, capture_output=True, text=True, timeout=300)
        (work_dir / "region-scan-end.log").write_text(res_end.stdout + "\n" + res_end.stderr, encoding="utf-8")
        me = re.search(
            r"REGION_INTEGRITY_OK mcaFiles=(\d+) terrainChunks=(\d+) entityChunks=(\d+) poiChunks=(\d+)",
            res_end.stdout + "\n" + res_end.stderr,
        )
        end_ok = res_end.returncode == 0 and me is not None
        if me:
            mca_files += int(me.group(1))
            end_terrain = int(me.group(2))
            terrain_chunks += end_terrain
            entity_chunks += int(me.group(3))
            poi_chunks += int(me.group(4))
    ok = ok and end_ok
    print(
        f"[SCAN] {'PASS' if ok else 'FAIL'}: mca={mca_files} terrain={terrain_chunks} (end={end_terrain}) entities={entity_chunks} poi={poi_chunks}",
        flush=True,
    )
    return {
        "ok": ok,
        "exit_code": res.returncode,
        "mca_files": mca_files,
        "terrain_chunks": terrain_chunks,
        "end_terrain_chunks": end_terrain,
        "entity_chunks": entity_chunks,
        "poi_chunks": poi_chunks,
        "end_ok": end_ok,
        "log": str(log_path),
    }


def run_verify_boot(label: str, mc_version: str, jar_path: Path, expected_engine: str, jdk: Path, java_major: int,
                    soak_dir: Path, plugin_jar: Path, work_dir: Path, low_heap: bool) -> dict:
    vdir = work_dir / f"verify-{label}"
    if vdir.exists():
        shutil.rmtree(vdir)
    port = pick_free_port()
    write_server_config(vdir, port, low_heap)
    for wname in ("world", "world_nether", "world_the_end"):
        src = soak_dir / wname
        if src.exists():
            shutil.copytree(src, vdir / wname)
    (vdir / "plugins").mkdir(parents=True, exist_ok=True)
    shutil.copy2(plugin_jar, vdir / "plugins" / "DeepSoak.jar")
    state_file = soak_dir / "soak-state.properties"

    xms = 256 if low_heap else 512
    xmx = 512 if low_heap else 2048
    cmd = [
        str(jdk / "bin" / "java"),
        f"-Xms{xms}M",
        f"-Xmx{xmx}M",
    ]
    if java_major >= 25:
        cmd.append("-XX:+UseCompactObjectHeaders")
    cmd.extend([
        "-Dio.netty.leakDetection.level=paranoid",
        "-Dpillow.soak.mode=verify",
        f"-Dpillow.soak.stateFile={state_file}",
        "-jar",
        str(jar_path.resolve()),
        "--nogui",
    ])
    print(f"[VERIFY:{label}] Booting {expected_engine} ({jar_path.name}, -Xmx{xmx}M) to verify soaked world...", flush=True)
    res = subprocess.run(cmd, cwd=str(vdir), capture_output=True, text=True, timeout=240)
    full = strip_ansi(res.stdout + "\n" + res.stderr)
    log_path = work_dir / f"verify-{label}.log"
    log_path.write_text(full, encoding="utf-8")

    saw_ok = "DEEP_SOAK_VERIFY_OK hopperItems=192 pdcSentinels=5 digestsVerified=4" in full
    version_ok = exact_version_re(mc_version).search(full) is not None
    fatal = [ln for ln in full.splitlines() if any(p.search(ln) for p in FATAL_PATTERNS)]
    excs = [ln for ln in full.splitlines() if EXCEPTION_LINE_RE.search(ln)]
    if expected_engine == "pillow":
        engine_ok = "[PillowMC] Ready on Java" in full
    else:
        engine_ok = ("[PillowMC]" not in full) and bool(
            re.search(r"This server is running (?:Spigot version\b|CraftBukkit version [^\r\n]*-Spigot-)", full)
        )
    ok = res.returncode == 0 and saw_ok and version_ok and engine_ok and not fatal and not excs
    print(f"[VERIFY:{label}] {'PASS' if ok else 'FAIL'} (exit={res.returncode} saw_ok={saw_ok} ver_ok={version_ok} engine_ok={engine_ok} fatal={len(fatal)} excs={len(excs)})", flush=True)
    return {
        "ok": ok,
        "exit_code": res.returncode,
        "saw_ok": saw_ok,
        "version_ok": version_ok,
        "engine_ok": engine_ok,
        "fatal_lines": fatal[:10],
        "exception_lines": excs[:10],
        "log": str(log_path),
    }


def run_aot_cold_warm_check(jdk: Path, java_major: int, mc_version: str, pillow_jar: Path, work_dir: Path) -> dict:
    if java_major < 25:
        return {"ok": True, "skipped": True, "reason": "JDK < 25"}
    aot_dir = work_dir / "aot-check"
    if aot_dir.exists():
        shutil.rmtree(aot_dir)
    port = pick_free_port()
    write_server_config(aot_dir, port, low_heap=False)
    ver_rx = exact_version_re(mc_version)

    results = {}
    cold_cache_bytes = 0
    for phase in ("cold_train", "warm_aot"):
        t0 = time.monotonic()
        # Exercise PillowMC's real zero-config Auto-AOT pipeline (boot 1 trains bundler/pillow-*.aot;
        # boot 2 loads it automatically and logs "Using AOT-linked classes: true" + "AOT=on").
        cmd = [
            str(jdk / "bin" / "java"),
            "-Xms512M",
            "-Xmx2048M",
            "-XX:+UseCompactObjectHeaders",
            "-Xlog:aot=info",
            "-jar",
            str(pillow_jar.resolve()),
            "--nogui",
        ]
        proc = subprocess.Popen(
            cmd, cwd=str(aot_dir), stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True
        )
        lines = []
        stopped = [False]

        def _read():
            for raw in proc.stdout:
                ln = strip_ansi(raw).rstrip()
                lines.append(ln)
                if not stopped[0] and "Done (" in ln:
                    stopped[0] = True
                    try:
                        proc.stdin.write("pillow doctor\nsave-all flush\nstop\n")
                        proc.stdin.flush()
                    except Exception:
                        pass

        t = threading.Thread(target=_read, daemon=True)
        t.start()
        timed_out = False
        try:
            proc.wait(timeout=180)
        except subprocess.TimeoutExpired:
            timed_out = True
            proc.kill()
            proc.wait(timeout=15)
        t.join(timeout=10)
        elapsed = round(time.monotonic() - t0, 2)
        full = "\n".join(lines)
        (aot_dir / f"{phase}.log").write_text(full, encoding="utf-8")
        if phase == "cold_train":
            aot_caches = sorted((aot_dir / "bundler").glob("pillow-*.aot")) if (aot_dir / "bundler").is_dir() else []
            cold_cache_bytes = aot_caches[0].stat().st_size if aot_caches else 0
            aot_used = False
            phase_aot_ok = cold_cache_bytes > 1_048_576
        else:
            aot_used = ("Using AOT-linked classes: true" in full) and ("AOT=on" in full)
            phase_aot_ok = aot_used
        ok = (
            not timed_out
            and proc.returncode == 0
            and ver_rx.search(full) is not None
            and "[PillowMC] Ready on Java" in full
            and "Done (" in full
            and phase_aot_ok
        )
        results[phase] = {
            "ok": ok,
            "elapsed_sec": elapsed,
            "exit_code": proc.returncode,
            "aot_used": aot_used,
            "timed_out": timed_out,
        }
        if phase == "cold_train":
            results[phase]["cache_bytes"] = cold_cache_bytes
        print(f"[AOT:{phase}] {'PASS' if ok else 'FAIL'} elapsed={elapsed}s aot_used={aot_used} cache_bytes={cold_cache_bytes}", flush=True)

    return {
        "ok": results["cold_train"]["ok"] and results["warm_aot"]["ok"] and cold_cache_bytes > 1_048_576,
        "cache_bytes": cold_cache_bytes,
        **results,
    }


def resolve_run_targets(args) -> list[dict]:
    """Resolve one or more (version, pillow_jar, stock_jar, jdk) targets for single or repeating multi-version runs."""
    if args.versions:
        versions = [v.strip() for v in args.versions.split(",") if v.strip()]
        if not versions:
            raise ValueError("--versions must contain at least one Minecraft version")
        unknown = [v for v in versions if v not in PROTOCOL_BY_VERSION]
        if unknown:
            raise ValueError(f"Unsupported version(s) in --versions: {', '.join(unknown)}")
        if not args.jars_dir:
            raise ValueError("--jars-dir is required when using --versions")
        jars_dir = Path(args.jars_dir).resolve()
        stock_dir = Path(args.stock_jars_dir).resolve() if args.stock_jars_dir else None
        targets = []
        for ver in versions:
            p_jar = jars_dir / f"pillow-{ver}.jar"
            if not p_jar.is_file():
                raise FileNotFoundError(f"Missing PillowMC JAR for {ver}: {p_jar}")
            s_jar = None
            if stock_dir is not None:
                cand = stock_dir / f"stock-{ver}.jar"
                if cand.is_file():
                    s_jar = str(cand)
            if ver == "1.21.11":
                jdk_path = args.jdk21 or args.jdk
            else:
                jdk_path = args.jdk25 or args.jdk
            if not jdk_path:
                raise ValueError(f"Missing JDK path for {ver} (pass --jdk or --jdk25/--jdk21)")
            targets.append({
                "version": ver,
                "pillow_jar": str(p_jar),
                "stock_jar": s_jar,
                "jdk": jdk_path,
            })
        return targets

    if not args.version or not args.pillow_jar or not args.jdk:
        raise ValueError("Single-version mode requires --version, --pillow-jar, and --jdk (or use --versions + --jars-dir)")
    return [{
        "version": args.version,
        "pillow_jar": args.pillow_jar,
        "stock_jar": args.stock_jar,
        "jdk": args.jdk,
    }]


def execute_single_run(base_args, target: dict, run_work_dir: Path) -> dict:
    """Execute one complete soak + region scan + reboot + stock reload + optional AOT run."""
    run_args = argparse.Namespace(**vars(base_args))
    run_args.version = target["version"]
    run_args.pillow_jar = target["pillow_jar"]
    run_args.stock_jar = target["stock_jar"]
    run_args.jdk = target["jdk"]
    run_args.work_dir = str(run_work_dir)

    work_dir = run_work_dir.resolve()
    work_dir.mkdir(parents=True, exist_ok=True)
    jdk = Path(run_args.jdk).resolve()
    java_major = detect_java_major(jdk)

    # Extract libraries from Stock JAR when provided (proves verify plugin has zero Pillow-only compile deps!)
    lib_source = Path(run_args.stock_jar).resolve() if run_args.stock_jar else Path(run_args.pillow_jar).resolve()
    lib_cp = extract_libraries(lib_source, work_dir / "libs")
    plugin_jar = compile_plugin(jdk, lib_cp, Path(run_args.plugin_src).resolve(), work_dir, run_args.version)
    scanner_cp = compile_scanner(jdk, lib_cp, Path(run_args.scanner_src).resolve(), work_dir)

    report = {
        "version": run_args.version,
        "duration_sec": run_args.duration,
        "heap_mb": 512 if run_args.low_heap else run_args.heap_mb,
        "low_heap": run_args.low_heap,
        "bots": run_args.bots,
        "java_major": java_major,
        "pillow_jar": str(Path(run_args.pillow_jar).resolve()),
        "stock_jar": str(Path(run_args.stock_jar).resolve()) if run_args.stock_jar else None,
        "started_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
    }

    soak_res = run_soak_phase(run_args, work_dir, plugin_jar, jdk, java_major)
    report["soak"] = soak_res

    overall_ok = soak_res["ok"]

    if Path(soak_res["soak_dir"]).exists():
        scan_res = run_region_scanner(jdk, scanner_cp, Path(soak_res["soak_dir"]), work_dir)
        report["region_scan"] = scan_res
        overall_ok = overall_ok and scan_res["ok"]

    if soak_res["complete"] and Path(soak_res["state_file"]).exists():
        reboot_res = run_verify_boot(
            "pillow", run_args.version, Path(run_args.pillow_jar), "pillow", jdk, java_major,
            Path(soak_res["soak_dir"]), plugin_jar, work_dir, run_args.low_heap
        )
        report["reboot_pillow"] = reboot_res
        overall_ok = overall_ok and reboot_res["ok"]
        if not run_args.keep_world_copies and reboot_res["ok"]:
            shutil.rmtree(work_dir / "verify-pillow", ignore_errors=True)

        if run_args.stock_jar:
            stock_res = run_verify_boot(
                "stock", run_args.version, Path(run_args.stock_jar), "stock", jdk, java_major,
                Path(soak_res["soak_dir"]), plugin_jar, work_dir, run_args.low_heap
            )
            report["roundtrip_stock"] = stock_res
            overall_ok = overall_ok and stock_res["ok"]
            if not run_args.keep_world_copies and stock_res["ok"]:
                shutil.rmtree(work_dir / "verify-stock", ignore_errors=True)

    if run_args.aot_check:
        aot_res = run_aot_cold_warm_check(jdk, java_major, run_args.version, Path(run_args.pillow_jar), work_dir)
        report["aot_check"] = aot_res
        overall_ok = overall_ok and aot_res["ok"]

    report["overall_ok"] = overall_ok
    report["finished_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())

    out_json = work_dir / "deep-soak-report.json"
    out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    print("\n================ DEEP SOAK SUMMARY ================", flush=True)
    print(f"Version       : {run_args.version} (heap={report['heap_mb']}M low_heap={run_args.low_heap} bots={run_args.bots})", flush=True)
    print(f"Overall       : {'PASS' if overall_ok else 'FAIL'}", flush=True)
    print(f"Soak          : {'PASS' if soak_res['ok'] else 'FAIL'} | {soak_res.get('complete_line', '')}", flush=True)
    print(f"Memory        : {json.dumps(soak_res['memory'])}", flush=True)
    print(f"GC            : {json.dumps(soak_res['gc'])}", flush=True)
    if "region_scan" in report:
        print(f"Region Scan   : {'PASS' if report['region_scan']['ok'] else 'FAIL'} (mca={report['region_scan']['mca_files']} terrain={report['region_scan']['terrain_chunks']})", flush=True)
    if "reboot_pillow" in report:
        print(f"Pillow Reboot : {'PASS' if report['reboot_pillow']['ok'] else 'FAIL'}", flush=True)
    if "roundtrip_stock" in report:
        print(f"Stock Reload  : {'PASS' if report['roundtrip_stock']['ok'] else 'FAIL'}", flush=True)
    if "aot_check" in report:
        print(f"AOT Cold/Warm : {'PASS' if report['aot_check']['ok'] else 'FAIL'}", flush=True)
    print(f"Report JSON   : {out_json}", flush=True)
    print("===================================================", flush=True)
    return report


def write_repeat_summary(root_work_dir: Path, summary: dict) -> Path:
    """Atomically write the multi-cycle soak summary JSON."""
    out_path = root_work_dir / "deep-soak-repeat-summary.json"
    tmp_path = root_work_dir / "deep-soak-repeat-summary.json.tmp"
    tmp_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp_path, out_path)
    return out_path


def prune_passed_cycle_artifacts(cycle_dir: Path) -> None:
    """Reclaim bulky world/bundler dirs after a PASSING repeating cycle while keeping reports & logs."""
    for sub in ("soak-server/world", "soak-server/world_nether", "soak-server/world_the_end",
                "soak-server/bundler", "libs", "aot-check"):
        shutil.rmtree(cycle_dir / sub, ignore_errors=True)


def main() -> int:
    ap = argparse.ArgumentParser(description="PillowMC Deep Multi-Subsystem Soak Driver")
    ap.add_argument("--version", default=None, choices=sorted(PROTOCOL_BY_VERSION.keys()))
    ap.add_argument("--versions", default=None,
                    help="Comma-separated Minecraft versions to rotate through (e.g. 26.4,26.3,26.2,26.1.2,1.21.11)")
    ap.add_argument("--pillow-jar", default=None)
    ap.add_argument("--stock-jar", default=None)
    ap.add_argument("--jars-dir", default=None,
                    help="Directory containing pillow-<version>.jar files (required with --versions)")
    ap.add_argument("--stock-jars-dir", default=None,
                    help="Optional directory containing stock-<version>.jar files (used with --versions)")
    ap.add_argument("--jdk", default=None)
    ap.add_argument("--jdk25", default=None, help="JDK 25 home for 26.x versions when using --versions")
    ap.add_argument("--jdk21", default=None, help="JDK 21 home for 1.21.11 when using --versions")
    ap.add_argument("--duration", type=int, default=1200)
    ap.add_argument("--heap-mb", type=int, default=4096)
    ap.add_argument("--bots", type=int, default=4)
    ap.add_argument("--low-heap", action="store_true")
    ap.add_argument("--aot-check", action="store_true")
    ap.add_argument("--keep-world-copies", action="store_true")
    ap.add_argument("--repeat", type=int, default=1,
                    help="Number of full soak cycles to run (default 1; 0 = repeat continuously until stopped)")
    ap.add_argument("--cooldown-sec", type=int, default=10,
                    help="Pause in seconds between consecutive repeating runs (default 10)")
    ap.add_argument("--continue-on-fail", action="store_true",
                    help="Keep running subsequent cycles after a failure instead of stopping immediately")
    ap.add_argument("--work-dir", required=True)
    ap.add_argument("--plugin-src", required=True)
    ap.add_argument("--scanner-src", required=True)
    args = ap.parse_args()

    if args.repeat < 0:
        ap.error("--repeat must be >= 0 (0 = repeat continuously)")
    if args.cooldown_sec < 0:
        ap.error("--cooldown-sec must be >= 0")

    targets = resolve_run_targets(args)
    root_work_dir = Path(args.work_dir).resolve()
    root_work_dir.mkdir(parents=True, exist_ok=True)

    # Single-run backwards-compatible fast path
    if args.repeat == 1 and len(targets) == 1 and not args.versions:
        report = execute_single_run(args, targets[0], root_work_dir)
        return 0 if report["overall_ok"] else 1

    stop_requested = {"flag": False}

    def _handle_stop(signum, _frame):
        stop_requested["flag"] = True
        print(f"\n[soak-repeat] Received signal {signum}; stopping cleanly after current step...", flush=True)

    prev_sigint = signal.signal(signal.SIGINT, _handle_stop)
    prev_sigterm = signal.signal(signal.SIGTERM, _handle_stop)

    summary = {
        "started_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "repeat": args.repeat,
        "versions": [t["version"] for t in targets],
        "duration_sec": args.duration,
        "heap_mb": 512 if args.low_heap else args.heap_mb,
        "low_heap": args.low_heap,
        "bots": args.bots,
        "cycles_completed": 0,
        "runs_total": 0,
        "runs_passed": 0,
        "runs_failed": 0,
        "stopped_early": False,
        "history": [],
    }
    write_repeat_summary(root_work_dir, summary)

    cycle = 0
    all_passed = True
    try:
        while not stop_requested["flag"] and (args.repeat == 0 or cycle < args.repeat):
            cycle += 1
            for target in targets:
                if stop_requested["flag"]:
                    break
                ver = target["version"]
                run_idx = summary["runs_total"] + 1
                cycle_dir = root_work_dir / f"cycle-{cycle:03d}-{ver}"
                print(
                    f"\n[soak-repeat] === Cycle {cycle}"
                    + (f"/{args.repeat}" if args.repeat > 0 else " (continuous)")
                    + f" | Run #{run_idx} | MC {ver} ===",
                    flush=True,
                )
                report = execute_single_run(args, target, cycle_dir)
                ok = bool(report.get("overall_ok"))
                summary["runs_total"] += 1
                if ok:
                    summary["runs_passed"] += 1
                    if not args.keep_world_copies:
                        prune_passed_cycle_artifacts(cycle_dir)
                else:
                    summary["runs_failed"] += 1
                    all_passed = False

                summary["history"].append({
                    "cycle": cycle,
                    "run": run_idx,
                    "version": ver,
                    "ok": ok,
                    "started_utc": report.get("started_utc"),
                    "finished_utc": report.get("finished_utc"),
                    "report_path": str(cycle_dir / "deep-soak-report.json"),
                    "rss_slope_mib_per_min": report.get("soak", {}).get("memory", {}).get("rss_slope_mib_per_min"),
                    "gc_p95_ms": report.get("soak", {}).get("gc", {}).get("p95_ms"),
                    "gc_max_ms": report.get("soak", {}).get("gc", {}).get("max_ms"),
                })
                summary["updated_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
                write_repeat_summary(root_work_dir, summary)

                if not ok and not args.continue_on_fail:
                    summary["stopped_early"] = True
                    print(f"[soak-repeat] Run #{run_idx} ({ver}) FAILED; stopping and preserving {cycle_dir}", flush=True)
                    stop_requested["flag"] = True
                    break

                if args.cooldown_sec > 0 and not stop_requested["flag"]:
                    for _ in range(args.cooldown_sec):
                        if stop_requested["flag"]:
                            break
                        time.sleep(1)

            if not stop_requested["flag"]:
                summary["cycles_completed"] = cycle
                summary["updated_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
                write_repeat_summary(root_work_dir, summary)
    finally:
        signal.signal(signal.SIGINT, prev_sigint)
        signal.signal(signal.SIGTERM, prev_sigterm)
        summary["finished_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        summary_path = write_repeat_summary(root_work_dir, summary)
        print(
            f"\n[soak-repeat] Finished: cycles={summary['cycles_completed']} "
            f"passed={summary['runs_passed']}/{summary['runs_total']} failed={summary['runs_failed']} "
            f"summary={summary_path}",
            flush=True,
        )

    return 0 if all_passed else 1


if __name__ == "__main__":
    sys.exit(main())
