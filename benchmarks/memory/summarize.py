"""Validate the memory runs and produce a portable comparison with per-run data."""
import argparse
import csv
import json
import platform
import statistics
import subprocess
from pathlib import Path

from measure import ASSETS, CONFIG, JAVA, SCENES, SEED, digest

PHASES = ("idle", "256", "1024", "released")


def read_run(folder, engine, sha, *, java=JAVA):
    result = json.loads((folder / "result.json").read_text())
    if result["engine"] != engine or result["sha256"] != sha or result["seed"] != SEED:
        raise ValueError(f"Unexpected engine, build or seed in {folder}")
    command = result["command"]
    expected = ["calcite"] if engine == "calcite" else java + ["-jar", engine + ".jar", "--nogui"]
    if [Path(arg).name for arg in command] != expected:
        raise ValueError(f"Unexpected command in {folder}")
    if result["still_loaded"]:
        raise ValueError(f"Unreleased targets in {folder}")
    with (folder / "rss.csv").open() as f:
        timeline = list(csv.DictReader(f))
    if len(timeline) < 100:
        raise ValueError(f"Missing process samples in {folder}")
    peak = max(int(row["rss_kib"]) for row in timeline)
    phases = {}
    for phase in PHASES:
        series = result["phases"][phase]["samples_kib"]
        if len(series) != 9 or any(s["swap"] or not 0 < s["uss"] <= s["pss"] <= s["rss"]
                                   or s["processes"] != (2 if engine == "calcite" else 1) for s in series):
            raise ValueError(f"Invalid sample set in {folder}/{phase}")
        # statm is approximate. Include the more precise rollup readings in the maximum.
        peak = max(peak, max(s["rss"] for s in series))
        phases[phase] = {key: statistics.median(s[key] for s in series) for key in ("rss", "pss", "uss")}
        phases[phase]["pss_samples"] = [s["pss"] for s in series]
    run = dict(phases_kib=phases, peak_rss_kib=peak, still_loaded=0, cpus=result["cpus"])
    if "startup_s" in result:
        if not 0 < result["startup_s"] < 180:
            raise ValueError("Invalid startup time")
        run["startup_s"] = result["startup_s"]
    return run


def summarize(prefix, rounds):
    builds, cpus = {}, set()
    for name in SCENES:
        binary = ASSETS / ("calcite" if name == "calcite" else name + ".jar")
        sha = digest(binary)
        runs = [read_run(Path(f"{prefix}-{i}-{name}"), name, sha) for i in range(1, rounds + 1)]
        for run in runs:
            cpus.add(tuple(run.pop("cpus")))
        rows = [{phase: run["phases_kib"][phase]["pss"] for phase in PHASES} for run in runs]
        for row, run in zip(rows, runs):
            row["peak_rss"] = run["peak_rss_kib"]
            row["loaded_minus_idle"] = row["1024"] - row["idle"]
        summary = {key: round(statistics.median(row[key] for row in rows) / 1024, 2) for key in rows[0]}
        builds[name] = dict(sha256=sha, median_mib=summary, runs=runs)
    if len(cpus) != 1:
        raise ValueError("Unequal CPU affinity")
    return dict(cpu=next(line.split(":", 1)[1].strip() for line in Path("/proc/cpuinfo").read_text().splitlines()
                         if line.startswith("model name")), kernel=platform.release(), cpus=cpus.pop(),
                java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).splitlines(),
                minecraft="26.3", java_heap="-Xms512M -Xmx4G", properties=CONFIG, rounds=rounds,
                units="Process tree PSS by phase, sampled peak RSS through release, no forced GC",
                builds=builds)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--prefix", default="run")
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--out", type=Path, default=Path("memory.json"))
    args = parser.parse_args()
    data = summarize(args.prefix, args.rounds)
    args.out.write_text(json.dumps(data, indent=2) + "\n")
    for name, info in data["builds"].items():
        print(name, info["median_mib"])
