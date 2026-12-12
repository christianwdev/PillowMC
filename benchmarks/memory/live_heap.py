"""Diagnostic only. Heap histograms request a full GC, so never mix with PSS trials."""
import argparse
import json
import subprocess
import time
from pathlib import Path

from measure import JAVA, Session, TILES, positions


def histogram(text):
    classes = {}
    for line in text.splitlines():
        fields = line.split()
        if len(fields) >= 4 and fields[0].removesuffix(":").isdigit():
            name = fields[3]
            count, size = classes.get(name, (0, 0))
            classes[name] = (count + int(fields[1]), size + int(fields[2]))
    total, = [line for line in text.splitlines() if line.startswith("Total ")]
    _, objects, size = total.split()
    if sum(n for n, b in classes.values()) != int(objects) or sum(b for n, b in classes.values()) != int(size):
        raise ValueError("Incomplete heap histogram")
    return dict(live_bytes=int(size), objects=int(objects),
                sections=classes.get("net.minecraft.world.level.chunk.LevelChunkSection", (0,))[0],
                containers=classes.get("net.minecraft.world.level.chunk.PalettedContainer", (0,))[0],
                data_objects=classes.get("net.minecraft.world.level.chunk.PalettedContainer$Data", (0,))[0],
                detectors=classes.get("net.minecraft.util.ThreadingDetector", (0,))[0])


def capture(server, phase):
    time.sleep(3)
    pid = str(server.proc.pid)
    for suffix, command in [("before", ["GC.heap_info"]), ("histo", ["GC.class_histogram"]),
                            ("after", ["GC.heap_info"]), ("native", ["VM.native_memory", "summary"])]:
        output = subprocess.check_output(["jcmd", pid, *command], text=True, timeout=90)
        (server.folder / (phase + "-" + suffix)).write_text(output)
        if suffix == "histo":
            server.result["phases"][phase] = histogram(output)


def profile(path, name, *, cooldown=False):
    server = Session(path, name, False, java=JAVA + ["-XX:NativeMemoryTracking=summary", "-Xlog:gc:file=gc.log"])
    targets = positions(TILES)
    try:
        server.until("Done (")
        capture(server, "idle")
        server.mark(TILES)
        server.wait_loaded(targets)
        capture(server, "loaded")
        if server.census(targets) != len(targets):
            raise RuntimeError("Lost targets during heap measurement")
        server.commands(["forceload remove all"])
        time.sleep(10)
        capture(server, "released")
        if server.census(targets):
            raise RuntimeError("Unreleased targets")
        if cooldown:
            time.sleep(75)
            capture(server, "late")
            if server.census(targets):
                raise RuntimeError("Targets reloaded during cooldown")
    finally:
        server.finish()
    (path / "result.json").write_text(json.dumps(server.result, indent=2) + "\n")
    return server.result["phases"]


def compare(prefix):
    for trial in range(1, 4):
        order = ("spigot", "pillow") if trial % 2 else ("pillow", "spigot")
        for build in order:
            folder = Path(f"{prefix}-{trial}-{build}")
            print(trial, build, profile(folder, build), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--prefix", default="live")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--cooldown", action="store_true", help="One pair with a second reading after 75 more seconds")
    mode.add_argument("--compare", action="store_true", help="Run three alternating rounds with spigot.jar and pillow.jar")
    args = parser.parse_args()
    if args.compare:
        compare(args.prefix)
    elif args.cooldown:
        for build in ('pillow', 'spigot'):
            print(build, profile(Path(args.prefix + '-' + build), build, cooldown=True), flush=True)
    else:
        for build in ("before", "after"):
            print(build, profile(Path(args.prefix + "-" + build), build), flush=True)
