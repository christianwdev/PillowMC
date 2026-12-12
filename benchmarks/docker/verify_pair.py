#!/usr/bin/env python3
"""Validate two opposite-order disk benchmarks and print their weighted summary."""
import argparse
import json
from pathlib import Path
import re
import subprocess

from run import pregen_centers, summarize_windows


def read_pass(directory, radius, reverse, classpath):
    log = Path(str(directory) + ".log").read_text().splitlines()
    reports = [line.removeprefix("BENCH_JSON:") for line in log if line.startswith("BENCH_JSON:")]
    if len(reports) != 1:
        raise ValueError(f"Expected one completed benchmark for {directory}")
    result = json.loads(reports[0])
    windows = result["windows"]
    inclusive = result["mode"] in ("pillow-pregen-disk", "chunky-pregen-disk")
    if not inclusive and result["mode"] != "pregen-disk":
        raise ValueError("Expected a disk benchmark")
    centers = pregen_centers(radius * 16, 4, reverse)
    if [w["center"] for w in windows] != [[c, c] for c in centers]:
        raise ValueError(f"Unexpected area coordinates in {directory}")
    props = (directory / "server.properties").read_text().splitlines()
    if "sync-chunk-writes=false" not in props:
        raise ValueError("Inconsistent save settings")
    seed, = [line.partition("=")[2] for line in props if line.startswith("level-seed=")]
    for center, window in zip(centers, windows):
        first = str(center // 16 - radius)
        last = str(center // 16 + radius - int(not inclusive))
        expected = (2 * radius + int(inclusive)) ** 2
        if window["chunks"] != expected or window["wall_s"] <= 0:
            raise ValueError(f"Invalid measurement at {center}")
        cmd = ["java", "-Xmx512m", "-XX:ActiveProcessorCount=2", "-cp", classpath, "VerifyPregen",
               str(directory / "at-completion"), first, first, last, last]
        if result["mode"] != "pillow-pregen-disk":
            cmd.append("--portable")
        output = subprocess.check_output(cmd, text=True)
        match = re.fullmatch(rf"Verified {expected} FULL chunks in (\d+) Anvil sectors", output.strip())
        if not match:
            raise ValueError(f"Independent verification failed for {directory} at {center}")
        window["target_sectors"] = int(match[1])
    return {key: result[key] for key in ("engine", "mode", "threads", "peak_rss_mb", "windows")} | {"seed": seed}


def combine(forward, reverse):
    for field in ("engine", "mode", "threads", "seed"):
        if forward[field] != reverse[field]:
            raise ValueError(f"Passes differ in {field}")
    a, b = forward["windows"], reverse["windows"]
    return {
        "forward": forward, "reverse": reverse,
        "first": summarize_windows([a[0], b[0]]),
        "sustained": summarize_windows(a[1:] + b[1:]),
        "all": summarize_windows(a + b),
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("forward", type=Path)
    parser.add_argument("reverse", type=Path)
    parser.add_argument("--classpath", required=True, help="VerifyPregen classes and Spigot libraries")
    parser.add_argument("--radius-chunks", type=int, required=True)
    args = parser.parse_args()
    print(json.dumps(combine(read_pass(args.forward, args.radius_chunks, False, args.classpath),
                             read_pass(args.reverse, args.radius_chunks, True, args.classpath)), indent=2))
