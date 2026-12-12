"""Linux, Python 3.10+, JDK 25. Compare three builds on copies of one saved Vanilla fixture."""
import argparse
from hashlib import sha256
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess

BUILDS = ("stock", "baseline", "candidate")
FLAGS = ["-Xms2G", "-Xmx2G", "-Dbench.mode=runtime-bench", "-Dbench.runtimeSuite=netcode_packets",
         "-Dbench.packetCenter=1040"]
PROPERTIES = """server-ip=127.0.0.1
server-port=0
online-mode=false
enable-rcon=false
level-name=world
level-seed=114862964781274189
view-distance=6
simulation-distance=6
allow-nether=false
sync-chunk-writes=false
max-tick-time=-1
"""


def digest(path):
    return sha256(path.read_bytes()).hexdigest()


def validate(report, label, passes, reference):
    if report.get("label") != label or report.get("suite") != "netcode_packets":
        raise ValueError("Incorrect run identity")
    m = report["netcode_packets"]
    count = passes * 225
    found = re.fullmatch(rf"chunks=225,packets={count},bytes=([1-9]\d*),chunk=([0-9a-f]{{64}}) "
                         r"light=([0-9a-f]{64}),wireMB=(\d+\.\d)", m["detail"])
    if not found:
        raise ValueError("Missing packet count or digest")
    size, chunk, light, mib = found.groups()
    if int(size) % passes or abs(int(size) / 1048576 - float(mib)) > 0.051:
        raise ValueError("Inconsistent packet bytes")
    identity = dict(bytes_per_pass=int(size) // passes, chunk=chunk, light=light)
    if reference is not None and identity != reference:
        raise ValueError("Packet payload mismatch")
    for key in ("ops_per_sec", "cpu_sec", "wall_sec", "alloc_mb"):
        if not math.isfinite(m[key]) or m[key] <= 0:
            raise ValueError("Invalid " + key)
    if abs(count / m["ops_per_sec"] - m["wall_sec"]) > 0.00006:
        raise ValueError("Inconsistent throughput")
    return identity


def run(args, folder, build, cpus, extra_flags=()):
    folder.mkdir()
    (folder / "plugins").mkdir()
    shutil.copyfile(args.plugin, folder / "plugins/ChunkBench.jar")
    shutil.copyfile(args.eula, folder / "eula.txt")
    shutil.copytree(args.fixture / "world", folder / "world")
    (folder / "server.properties").write_text(PROPERTIES)
    (folder / "bukkit.yml").write_text("settings:\n  allow-end: false\n")
    (folder / "spigot.yml").write_text("settings:\n  restart-on-crash: false\n")
    cmd = ["taskset", "-c", ",".join(map(str, cpus)), "java", *FLAGS, "-Dbench.label=" + folder.name,
           "-Dbench.packetPasses=" + str(args.passes), *extra_flags, "-jar", getattr(args, build), "--nogui"]
    log = folder / "console.log"
    with log.open("x") as stream:
        subprocess.run(cmd, cwd=folder, stdin=subprocess.DEVNULL, stdout=stream, stderr=subprocess.STDOUT,
                       check=True, timeout=300)
    output = log.read_text(errors="replace")
    if re.search(r"/(ERROR|SEVERE|FATAL)\]|Exception in thread|generated an exception", output) or "Stopping server" not in output:
        raise ValueError("Bad shutdown or server errors in " + str(log))
    return json.loads((folder / "runtime_bench.json").read_text())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in (*BUILDS, "fixture", "work", "eula", "plugin"):
        parser.add_argument("--" + option, type=lambda v: Path(v).resolve(), required=True)
    parser.add_argument("--passes", type=int, default=2400)
    args = parser.parse_args()
    if not re.search(r"(?im)^\s*eula\s*=\s*true\s*$", args.eula.read_text()):
        parser.error("Provide an accepted Minecraft EULA file")
    available = sorted(os.sched_getaffinity(0))
    if len(available) < 6 or not 1 <= args.passes <= 10000:
        parser.error("Need six CPUs and a valid pass count")
    hashes = {b: digest(getattr(args, b)) for b in BUILDS}
    if len(set(hashes.values())) != len(BUILDS):
        parser.error("All three builds must be distinct")
    args.work.mkdir(parents=True)
    world = args.fixture / "world"
    regions = sorted((world / "dimensions/minecraft/overworld/region").glob("*.mca"))
    if not regions or not (world / "level.dat").exists():
        raise ValueError("Missing saved fixture")
    info = dict(builds=hashes, plugin=digest(args.plugin), flags=FLAGS, passes=args.passes,
                java=subprocess.check_output(["java", "--version"], text=True).splitlines()[0],
                cpu=re.search(r"model name\s*:\s*(.+)", Path("/proc/cpuinfo").read_text())[1],
                regions={f.name: digest(f) for f in regions}, payload=None, samples=[])
    for n in (1, 6):
        cpus = available[:n]
        for rotation in range(3):
            for build in BUILDS[rotation:] + BUILDS[:rotation]:
                name = f"cpu{n}-{rotation + 1}-{build}"
                report = run(args, args.work / name, build, cpus)
                info["payload"] = validate(report, name, args.passes, info["payload"])
                metrics = report["netcode_packets"]
                print(name, metrics["ops_per_sec"], flush=True)
                info["samples"].append(dict(build=build, cpus=cpus, rotation=rotation + 1,
                                            **{k: metrics[k] for k in ("ops_per_sec", "wall_sec", "cpu_sec",
                                                                      "alloc_mb", "gc_count", "gc_ms")}))
                (args.work / "progress.json").write_text(json.dumps(info, indent=2) + "\n")
    (args.work / "progress.json").rename(args.work / "result.json")


if __name__ == "__main__":
    main()
