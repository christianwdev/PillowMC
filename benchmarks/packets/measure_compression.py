"""Capture one stock packet stream and compress it in nine independent, pinned JVMs."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile

from measure_packets import digest, run, validate

ENGINES = ("stock", "jdk", "fast", "native")
FLAGS = ["-Xms512M", "-Xmx512M"]


def parse(text, expected_bytes=None):
    rows = []
    for line in text.splitlines():
        if not line.startswith("ZLIB"):
            continue
        match = re.fullmatch(r"ZLIB pass=(-?\d+) packets=(\d+) bytes=(\d+) ns=(\d+) cpu_ns=(\d+) allocated=(\d+)", line)
        if not match:
            raise ValueError("Malformed measurement")
        phase, count, size, wall, cpu, allocated = map(int, match.groups())
        if phase != len(rows) - 1 or count != 2700 or min(size, wall, cpu) <= 0 or size % 12:
            raise ValueError("Wrong pass, count or metric")
        if expected_bytes is None:
            expected_bytes = size
        if expected_bytes != size:
            raise ValueError("Unstable compressed output size")
        rows.append(dict(phase=phase, packets=count, bytes=size, ns=wall, cpu_ns=cpu, allocated=allocated))
    if len(rows) != 6:
        raise ValueError("Expected a warmup and five measurements")
    return rows


def unpack(binary, folder):
    with ZipFile(binary) as jar:
        for name in jar.namelist():
            if re.fullmatch(r"META-INF/(libraries|versions)/[^/]+\.jar", name):
                jar.extract(name, folder)
    return os.pathsep.join(str(folder / "META-INF" / group / "*") for group in ("versions", "libraries"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("stock", "candidate", "libdeflate", "work", "fixture", "plugin", "eula"):
        parser.add_argument("--" + name, type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--cpu", type=int, default=min(os.sched_getaffinity(0)))
    args = parser.parse_args()
    if args.cpu not in os.sched_getaffinity(0) or digest(args.stock) == digest(args.candidate):
        parser.error("Use an available CPU and two distinct builds")
    if not re.search(r"(?im)^\s*eula\s*=\s*true\s*$", args.eula.read_text()):
        parser.error("Provide an accepted Minecraft EULA file")
    args.passes = 10
    args.work.mkdir(parents=True)
    corpus = args.work / "capture/packets.bin"
    report = run(args, corpus.parent, "stock", sorted(os.sched_getaffinity(0))[:6],
                 ["-Dbench.packetCorpus=" + str(corpus)])
    identity = validate(report, "capture", args.passes, None)
    source = Path(__file__).resolve().parents[2] / "scripts/tools/VerifyPacketCompression.java"
    classes = args.work / "classes"
    paths = {k: unpack(getattr(args, k), args.work / k) for k in ("stock", "candidate")}
    subprocess.run(["javac", "-proc:none", "-cp", paths["stock"], "-d", classes, source], check=True)
    info = dict(cpu=args.cpu, model=re.search(r"model name\s*:\s*(.+)", Path("/proc/cpuinfo").read_text())[1],
                java=subprocess.check_output(["java", "--version"], text=True).splitlines()[0],
                flags=FLAGS, corpus=digest(corpus), payload=identity, corpus_bytes=corpus.stat().st_size,
                hashes={k: digest(getattr(args, k)) for k in ("stock", "candidate", "libdeflate", "plugin")},
                samples=[])
    sizes = {}
    for i in range(3):
        for engine in ENGINES[i:] + ENGINES[:i]:
            name = f"{i + 1}-{engine}"
            cmd = ["taskset", "-c", str(args.cpu), "java", *FLAGS]
            if engine == "jdk":
                cmd.append("-Dpillowmc.fastDeflate=false")
            elif engine == "fast":
                cmd.append("-Dpillow.test.fastDeflate=true")
            elif engine == "native":
                cmd.extend(["--enable-native-access=ALL-UNNAMED", "-Dpillowmc.nativePackets=true",
                            "-Dpillowmc.fastDeflate=false", "-Dpillow.test.nativePackets=true",
                            "-Dpillowmc.libdeflate=" + str(args.libdeflate)])
            cp = paths["stock" if engine == "stock" else "candidate"]
            cmd.extend(["-cp", str(classes) + os.pathsep + cp, "net.minecraft.network.VerifyPacketCompression", corpus])
            log = args.work / (name + ".log")
            with log.open("x") as stream:
                subprocess.run(cmd, stdout=stream, stderr=subprocess.STDOUT, cwd=args.work,
                               stdin=subprocess.DEVNULL, timeout=180, check=True)
            key = engine if engine in ("fast", "native") else "jdk"
            rows = parse(log.read_text(), sizes.get(key))
            sizes[key] = rows[0]["bytes"]
            if digest(corpus) != info["corpus"]:
                raise ValueError("Corpus changed")
            info["samples"].append(dict(engine=engine, rotation=i + 1, passes=rows))
            print(name, round(13500e9 / sum(r["ns"] for r in rows[1:])), "packets/s", sizes[key], "bytes", flush=True)
            (args.work / "progress.json").write_text(json.dumps(info, indent=2) + "\n")
    (args.work / "progress.json").rename(args.work / "result.json")


if __name__ == "__main__":
    main()
