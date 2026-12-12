"""Paired, repeated load/unload measurements. Run beside the verified fixture."""
import argparse
import json
import os
import re
import statistics
import time
from pathlib import Path

from measure import JAVA, SEED, Session, TILES, positions
from budget import ARGS as SMALL, flags

ARGS = Path(__file__).with_name("low-memory.args")
LEAN = ["java"] + [line.strip() for line in ARGS.read_text().splitlines() if line.strip().startswith("-")]
PROFILES = {"before": ("before", JAVA), "after": ("after", JAVA), "lean": ("after", LEAN)}
TRIM_FLAG = "-XX:TrimNativeHeapInterval=5000"
TRIM = ("after", LEAN + [TRIM_FLAG])
NATIVE = ("after", JAVA + [TRIM_FLAG])


def small_profiles():
    return {name: (name, flags(SMALL, log=False)) for name in ("pillow", "spigot")}


def profile_options(parser):
    parser.add_argument("--builds-only", action="store_true",
                        help="Omit the low-memory profile and use default flags for both builds")
    parser.add_argument("--add-linux-trim", action="store_true",
                        help="Append native trimming to the low-memory profile, or to default flags with --builds-only")


def append_trim(profiles, builds_only):
    name, settings = ("native", NATIVE) if builds_only else ("trim", TRIM)
    profiles[name] = settings
    return name


def median_pss(readings, label):
    if len(readings) != 9 or any(s["swap"] or s["processes"] != 1 or not 0 < s["uss"] <= s["pss"] <= s["rss"]
                                 for s in readings):
        raise ValueError(f"Invalid memory samples for {label}")
    return statistics.median(s["pss"] for s in readings)


def check_phase(server, label, expected):
    coords = positions(TILES)
    if server.census(coords) != expected:
        raise RuntimeError(f"Unexpected loaded targets before {label}")
    server.record(label)
    if server.census(coords) != expected:
        raise RuntimeError(f"Unexpected loaded targets after {label}")
    median_pss(server.result["phases"][label]["samples_kib"], label)


def run_cycles(server, count):
    server.until("Done (")
    server.record("idle")
    targets = positions(TILES)
    for i in range(1, count + 1):
        start = time.monotonic()
        server.mark(TILES)
        server.wait_loaded(targets)
        elapsed = time.monotonic() - start
        check_phase(server, f"loaded{i}", len(targets))
        server.result["phases"][f"loaded{i}"]["load_seconds"] = elapsed
        server.commands(["forceload remove all"])
        deadline = time.monotonic() + 60
        while server.census(targets):
            if time.monotonic() >= deadline:
                raise TimeoutError("Targets did not unload")
            time.sleep(1)
        check_phase(server, f"released{i}", 0)
    time.sleep(20)
    check_phase(server, "settled", 0)


def trial(path, profile, cycles):
    name, java = PROFILES[profile]
    server = Session(path, name, False, java=java + ["-Xlog:gc:file=gc.log"])
    try:
        run_cycles(server, cycles)
    finally:
        server.finish()
    pauses = [float(v) for v in re.findall(r"Pause .*? ([0-9.]+)ms", (path / "gc.log").read_text())]
    server.result.update(profile=profile, cycles=cycles, gc_pauses_ms=pauses)
    (path / "result.json").write_text(json.dumps(server.result, indent=2) + "\n")


def aggregate(prefix, rounds, cycles):
    rows = []
    builds = {}
    affinity = set()
    for r in range(1, rounds + 1):
        for profile, (name, java) in PROFILES.items():
            path = Path(f"{prefix}-{r}-{profile}")
            data = json.loads((path / "result.json").read_text())
            if data["profile"] != profile or data["cycles"] != cycles or data["engine"] != name or data["seed"] != SEED:
                raise ValueError(path)
            command = data["command"]
            if command != java + ["-Xlog:gc:file=gc.log", "-jar", command[-2], "--nogui"] or Path(command[-2]).name != name + ".jar":
                raise ValueError(f"Unexpected runtime in {path}")
            if builds.setdefault(name, data["sha256"]) != data["sha256"]:
                raise ValueError(f"Different builds for {name}")
            affinity.add(tuple(data["cpus"]))
            phases = data["phases"]
            expected = {"idle", "settled"} | {f"{p}{i+1}" for p in ("loaded", "released") for i in range(cycles)}
            if set(phases) != expected:
                raise ValueError(f"Incomplete cycle in {path}")
            medians = {k: median_pss(v["samples_kib"], k) for k, v in phases.items()}
            pauses = data["gc_pauses_ms"]
            if not pauses or min(pauses) < 0:
                raise ValueError(f"Missing or invalid GC log in {path}")
            rows.append(dict(round=r, profile=profile, pss_kib=medians,
                             loaded_kib=statistics.median(medians[f"loaded{i+1}"] for i in range(cycles)),
                             gc_count=len(pauses), gc_max_ms=max(pauses), gc_total_ms=round(sum(pauses), 3)))
    if len(affinity) != 1 or len(set(builds.values())) != 2:
        raise ValueError("Require equal CPU affinity and distinct server builds")
    return dict(builds=builds, cpus=affinity.pop(), cycles=cycles, rounds=rounds,
                profiles=PROFILES, runs=rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--prefix", default="cycles")
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--cycles", type=int, default=3)
    parser.add_argument("--summarize-only", action="store_true")
    parser.add_argument("--small-linux", action="store_true",
                        help="Compare pillow.jar and spigot.jar on two CPUs with the small Linux profile")
    profile_options(parser)
    args = parser.parse_args()
    if min(args.rounds, args.cycles) < 1:
        parser.error("Need positive rounds and cycles")
    if args.small_linux:
        if args.builds_only or args.add_linux_trim:
            parser.error("Use --small-linux alone for the matched two-server run")
        if not args.summarize_only and len(os.sched_getaffinity(0)) != 2:
            parser.error("Use taskset to select two logical CPUs")
        PROFILES = small_profiles()
    if args.builds_only:
        del PROFILES["lean"]
    if args.add_linux_trim:
        aggregate(args.prefix, args.rounds, args.cycles)
        added = append_trim(PROFILES, args.builds_only)
    if not args.summarize_only:
        for i in range(args.rounds):
            order = [added] if args.add_linux_trim else list(PROFILES)
            start = i % len(order)
            for profile in order[start:] + order[:start]:
                trial(Path(f"{args.prefix}-{i+1}-{profile}"), profile, args.cycles)
    result = aggregate(args.prefix, args.rounds, args.cycles)
    if args.small_linux and len(result["cpus"]) != 2:
        parser.error("Expected two-CPU results")
    Path(args.prefix + ".json").write_text(json.dumps(result, indent=2) + "\n")
