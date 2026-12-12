"""Linux process footprint on fresh copies of one Vanilla 26.3 Overworld."""
import argparse
import hashlib
import json
import os
import queue
import re
import signal
import shutil
import statistics
import subprocess
import threading
import time
from pathlib import Path

ASSETS = Path("assets").absolute()
SCENES = ("pillow", "paper", "calcite", "spigot", "vanilla")
SEED = 114862964781274189
JAVA = ["java", "-Xms512M", "-Xmx4G"]
BASE = 1024  # chunk coordinate, away from spawn
TILES = [(BASE + x, BASE + z) for x in (0, 16) for z in (0, 16)]
CONFIG = f"""server-ip=127.0.0.1
server-port=0
online-mode=false
enable-rcon=false
pause-when-empty-seconds=0
level-seed={SEED}
difficulty=peaceful
view-distance=10
simulation-distance=10
sync-chunk-writes=false
"""

def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def positions(tiles):
    return [(x + i, z + j) for x, z in tiles for i in range(16) for j in range(16)]


def members(leader):
    # Calcite's launcher delegates the world to a gated child. Give each server
    # its own session and include every process in that session, excluding us.
    for entry in Path("/proc").iterdir():
        if entry.name.isdigit():
            try:
                if os.getsid(int(entry.name)) == leader:
                    yield int(entry.name)
            except ProcessLookupError:
                pass


def footprint(pid):
    proc = Path("/proc") / str(pid)
    fields = {}
    for line in (proc / "smaps_rollup").read_text().splitlines():
        key, _, value = line.partition(":")
        if key in ("Rss", "Pss", "Private_Clean", "Private_Dirty", "Swap"):
            fields[key] = int(value.split()[0])
    return dict(rss=fields["Rss"], pss=fields["Pss"],
                uss=fields["Private_Clean"] + fields["Private_Dirty"], swap=fields["Swap"])


def sample(leader):
    parts = [footprint(pid) for pid in members(leader)]
    if not parts:
        raise RuntimeError("Missing server process")
    return dict(processes=len(parts), **{key: sum(p[key] for p in parts) for key in parts[0]})


class Session:
    def __init__(self, folder, name, prepare, *, java=JAVA, environment=None, launch=None):
        self.folder = folder
        folder.mkdir()
        binary = ASSETS / ("calcite" if name == "calcite" else name + ".jar")
        self.result = dict(engine=name, sha256=digest(binary), seed=SEED,
                           cpus=sorted(os.sched_getaffinity(0)), phases={})
        if not prepare:
            shutil.copytree("fixture/world", folder / "world")
        shutil.copyfile(ASSETS / "eula.txt", folder / "eula.txt")
        (folder / "server.properties").write_text(CONFIG)
        if name in ("calcite", "paper"):
            (folder / "cache").mkdir()
            if name == "calcite":
                shutil.copy(ASSETS / "vanilla-26.3.data", folder / "cache")
            else:
                shutil.copy(ASSETS / "vanilla.jar", folder / "cache/mojang_26.3.jar")
        if launch is None:
            launch = ["-jar", str(binary), "--nogui"]
        args = [str(binary)] if name == "calcite" else java + launch
        self.result["command"] = args
        self.lines = queue.Queue()
        self.errors = []
        if environment:
            self.result["environment"] = environment
        self.started = time.monotonic()
        self.proc = subprocess.Popen(args, cwd=folder, env=(os.environ | environment) if environment else None, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, text=True, errors="replace", start_new_session=True)
        self.reader = threading.Thread(target=self.read, daemon=True)
        self.reader.start()
        self.peak = 0
        self.done = threading.Event()
        self.sampler = threading.Thread(target=self.monitor, daemon=True)
        self.sampler.start()

    def monitor(self):
        # Sum simultaneous samples. Per-process high-water marks need not coincide.
        with (self.folder / "rss.csv").open("w") as log:
            log.write("monotonic_s,processes,rss_kib\n")
            while not self.done.wait(0.1):
                try:
                    pids = list(members(self.proc.pid))
                    total = sum(int((Path("/proc") / str(pid) / "statm").read_text().split()[1])
                                for pid in pids) * os.sysconf("SC_PAGE_SIZE") // 1024
                    self.peak = max(self.peak, total)
                    log.write(f"{time.monotonic():.3f},{len(pids)},{total}\n")
                except (FileNotFoundError, ProcessLookupError):
                    continue

    def read(self):
        with (self.folder / "console.log").open("w") as out:
            for line in self.proc.stdout:
                out.write(line)
                clean = re.sub(r"\x1b\[[0-9;]*m", "", line).strip()
                if re.search(r"/(ERROR|FATAL|SEVERE)\]|Exception in thread", clean):
                    self.errors.append(clean)
                self.lines.put(clean)
        self.lines.put(None)

    def until(self, token, timeout=120):
        deadline = time.monotonic() + timeout
        lines = []
        while time.monotonic() < deadline:
            line = self.lines.get(timeout=max(0.1, deadline - time.monotonic()))
            if line is None:
                raise RuntimeError(f"Server exited before {token}: {lines[-4:]}")
            if token in line:
                return lines
            lines.append(line)
        raise TimeoutError(token)

    def commands(self, commands):
        marker = "memory_done_" + str(time.monotonic_ns())
        self.proc.stdin.write("\n".join(commands + ["say " + marker]) + "\n")
        self.proc.stdin.flush()
        return self.until(marker)

    def mark(self, tiles):
        for x, z in tiles:
            lines = self.commands([f"forceload add {16*x} {16*z} {16*x+240} {16*z+240}"])
            if not any("Marked 256 chunks" in line for line in lines):
                raise RuntimeError(lines[-5:])

    def census(self, coords):
        count = 0
        for i in range(0, len(coords), 128):
            group = coords[i:i + 128]
            lines = self.commands([f"execute if loaded {16*x} 80 {16*z}" for x, z in group])
            passed = sum("Test passed" in line for line in lines)
            failed = sum("Test failed" in line for line in lines)
            if passed + failed != len(group):
                raise RuntimeError(f"Incomplete census {passed}/{failed}: {lines[-5:]}")
            count += passed
        return count

    def wait_loaded(self, coords):
        deadline = time.monotonic() + 120
        while self.census(coords) != len(coords):
            if time.monotonic() > deadline:
                raise TimeoutError("Targets did not load")
            time.sleep(0.5)

    def record(self, phase):
        time.sleep(3)
        readings = []
        for _ in range(9):
            readings.append(sample(self.proc.pid))
            time.sleep(0.25)
        summary = {key: statistics.median(r[key] for r in readings) for key in readings[0]}
        if self.result["engine"] == "calcite" and any(r["processes"] < 2 for r in readings):
            raise RuntimeError("Missing Calcite worker")
        if not self.sampler.is_alive() or not self.peak:
            raise RuntimeError("RSS monitor failed")
        summary["peak"] = max(self.peak, max(r["rss"] for r in readings))
        print(self.folder, phase, summary, flush=True)
        self.result["phases"][phase] = dict(kib=summary, samples_kib=readings)

    def run(self, prepare):
        self.until("Done (")
        self.result["startup_s"] = round(time.monotonic() - self.started, 3)
        if prepare:
            # Include a border of FULL chunks so a reader can load neighbors from disk.
            border = [(BASE + x, BASE + z) for x in (-16, 0, 16, 32) for z in (-16, 0, 16, 32)]
            self.mark(border)
            self.wait_loaded(positions(border))
            self.commands(["forceload remove all", "save-all flush"])
            return
        self.record("idle")
        for label, tiles in (("256", TILES[:1]), ("1024", TILES)):
            self.mark(tiles if label == "256" else tiles[1:])
            coords = positions(tiles)
            self.wait_loaded(coords)
            self.record(label)
            if self.census(coords) != len(coords):
                raise RuntimeError("Targets unloaded during sampling")
        self.commands(["forceload remove all"])
        time.sleep(10)
        self.record("released")
        self.result["still_loaded"] = self.census(positions(TILES))

    def finish(self):
        self.done.set()
        self.sampler.join()
        try:
            if self.proc.poll() is None:
                self.proc.stdin.write("stop\n")
                self.proc.stdin.flush()
            self.proc.wait(timeout=60)
        finally:
            if self.proc.poll() is None or list(members(self.proc.pid)):
                # Also stop the worker if the launcher exited early.
                for pid in members(self.proc.pid):
                    try:
                        os.kill(pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                self.proc.wait()
            self.reader.join(timeout=10)
            if self.reader.is_alive():
                raise RuntimeError("Server console did not close")
        if self.proc.returncode or self.errors:
            raise RuntimeError((self.proc.returncode, self.errors[:3]))


def execute(path, name, prepare=False):
    s = Session(path, name, prepare)
    try:
        s.run(prepare)
    finally:
        s.finish()
    (path / "result.json").write_text(json.dumps(s.result, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("operation", choices=["prepare", "measure"])
    parser.add_argument("--engines", nargs="+", choices=SCENES, default=SCENES)
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--prefix", default="run")
    args = parser.parse_args()
    if args.operation == "prepare":
        execute(Path("fixture"), "vanilla", True)
    else:
        if not Path("fixture/result.json").exists():
            raise RuntimeError("Prepare and verify the fixture first")
        for i in range(args.rounds):
            order = list(args.engines)
            shift = (2 * i) % len(order)
            for engine in order[shift:] + order[:shift]:
                execute(Path(f"{args.prefix}-{i+1}-{engine}"), engine)
