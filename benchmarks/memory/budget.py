"""Two separate studies. Never use heap dumps or jcmd in process footprint trials."""
import argparse
import json
import os
import platform
import re
import statistics
import subprocess
from pathlib import Path

from live_heap import histogram, profile
from measure import ASSETS, CONFIG, JAVA, SEED, Session, digest
from summarize import PHASES, read_run

ENGINES = ("pillow", "vanilla", "spigot")
ARGS = Path(__file__).with_name("small-linux.args")


def flags():
    return ["java", *(line.strip() for line in ARGS.read_text().splitlines()
                      if line.strip() and not line.lstrip().startswith("#")), "-Xlog:gc:file=gc.log"]


def plan(prefix):
    for i in range(3):
        for name in ENGINES[i:] + ENGINES[:i]:
            yield Path(f"{prefix}-{i+1}-{name}"), name


def trial(folder, name):
    server = Session(folder, name, False, java=flags())
    try:
        server.run(False)
    finally:
        server.finish()
    if server.result["still_loaded"]:
        raise RuntimeError("Unreleased targets")
    (folder / "result.json").write_text(json.dumps(server.result, indent=2) + "\n")


def pauses(text):
    lines = [line for line in text.splitlines() if " Pause " in line]
    if "Using G1" not in text or not lines:
        raise ValueError("Expected a G1 pause log")
    durations = []
    for line in lines:
        value = re.search(r" ([0-9]+(?:\.[0-9]+)?)ms$", line)
        if not value:
            raise ValueError("Incomplete GC log")
        durations.append(float(value[1]))
    return dict(count=len(lines), longest_ms=max(durations), total_ms=round(sum(durations), 3),
                full=sum("Pause Full" in line for line in lines))


def live_run(folder, name, sha):
    result = json.loads((folder / "result.json").read_text())
    expected = JAVA + ["-XX:NativeMemoryTracking=summary", "-Xlog:gc:file=gc.log", "-jar", name + ".jar", "--nogui"]
    if (result["engine"] != name or result["sha256"] != sha or result["seed"] != SEED
            or [Path(a).name for a in result["command"]] != expected):
        raise ValueError("Unexpected diagnostic command or binary")
    phases = {}
    for key in ("idle", "loaded", "released"):
        text = (folder / (key + "-histo")).read_text()
        data = histogram(text)
        if data != result["phases"][key]:
            raise ValueError("Histogram summary mismatch")
        data["row_dictionaries"] = sum(int(line.split()[1]) for line in text.splitlines()
                                       if " net.minecraft.world.level.chunk.PalettedContainer$PackedRows" in line)
        phases[key] = data
    if phases["loaded"]["sections"] < 1024 * 24 or phases["released"]["sections"]:
        raise ValueError("Incomplete load or retained sections")
    return dict(cpus=result["cpus"], phases=phases)


def summarize(prefix, live):
    builds = {n: dict(sha256=digest(ASSETS / (n + ".jar")), runs=[]) for n in ENGINES}
    affinity = set()
    for folder, name in plan(prefix):
        sha = builds[name]["sha256"]
        if live:
            run = live_run(folder, name, sha)
        else:
            run = read_run(folder, name, sha, java=flags())
            run["gc"] = pauses((folder / "gc.log").read_text())
        affinity.add(tuple(run.pop("cpus")))
        builds[name]["runs"].append(run)
    if len(affinity) != 1:
        raise ValueError("Different CPU affinity")
    cpus = affinity.pop()
    if not live and len(cpus) != 2:
        raise ValueError("Use exactly two logical CPUs")
    for build in builds.values():
        runs = build["runs"]
        if live:
            values = {k: [r["phases"][k]["live_bytes"] / 1048576 for r in runs]
                      for k in ("idle", "loaded", "released")}
        else:
            values = {k: [r["phases_kib"][k]["pss"] / 1024 for r in runs] for k in PHASES}
            values["peak_rss"] = [r["peak_rss_kib"] / 1024 for r in runs]
        build["median_mib"] = {k: round(statistics.median(v), 2) for k, v in values.items()}
    return dict(cpu=next(line.split(":", 1)[1].strip() for line in Path("/proc/cpuinfo").read_text().splitlines()
                         if line.startswith("model name")), kernel=platform.release(), cpus=cpus,
                java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).splitlines(),
                flags=JAVA[1:] + ["-XX:NativeMemoryTracking=summary", "-Xlog:gc:file=gc.log"] if live else flags()[1:],
                profile_sha256=None if live else digest(ARGS), minecraft="26.3", seed=SEED, properties=CONFIG,
                order=[name for _, name in plan(prefix)], builds=builds)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["live", "small"])
    parser.add_argument("--prefix")
    parser.add_argument("--summarize-only", action="store_true")
    args = parser.parse_args()
    prefix = args.prefix or args.mode
    live = args.mode == "live"
    if not args.summarize_only:
        if not live and len(os.sched_getaffinity(0)) != 2:
            parser.error("Use taskset to select two logical CPUs")
        if not Path("fixture/result.json").is_file():
            parser.error("Prepare the verified Vanilla fixture first")
        for folder, name in plan(prefix):
            if live:
                print(folder, profile(folder, name), flush=True)
            else:
                trial(folder, name)
    result = summarize(prefix, live)
    Path(prefix + ".json").write_text(json.dumps(result, indent=2) + "\n")
    for name, build in result["builds"].items():
        print(name, build["median_mib"])
