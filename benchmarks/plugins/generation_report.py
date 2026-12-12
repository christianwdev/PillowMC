"""Preserve both paired and same-build comparisons from two complete generation suites."""
import argparse
import gzip
from hashlib import sha256, sha512
import json
from pathlib import Path
import re

from compare import LOCK

FIELDS = ("BLOCKS", "BIOMES", "HEIGHTMAPS", "LIGHT", "BLOCKENTITIES", "STRUCTURES", "PACKETS", "MASTER")
SIDES = ("stock", "pillow")
PLUGINS = {"voidgen": "VoidGen", "terraform": "TerraformGenerator", "chunky": "Chunky"}


def parse(text):
    values = {}
    for row in text.splitlines():
        key, _, value = row.partition("=")
        if key in values or not value:
            raise ValueError("Empty or duplicate field " + key)
        values[key] = value
    return values


def hashes(text, center):
    values = parse(text)
    coords = {k for k in values if "," in k}
    required = {f"{x},{z}" for x in range(center - 4, center + 5) for z in range(center - 4, center + 5)}
    if coords != required or any(not re.fullmatch(r"[0-9a-f]{64} blk=[0-9a-f]{12} lgt=[0-9a-f]{12}", values[k])
                                 for k in coords):
        raise ValueError("Incomplete 9 by 9 sample")
    if any(not re.fullmatch("[0-9a-f]{64}", values[k]) for k in FIELDS):
        raise ValueError("Invalid digest")
    return {k: values[k] for k in FIELDS}


def sample(work, label, side, ordered):
    name = PLUGINS[label]
    run = work / f"run_tp_{label}_{side}"
    filename = LOCK[name.lower()]["url"].split("/")[-1]
    if sha512((run / "plugins" / filename).read_bytes()).hexdigest() != LOCK[name.lower()]["sha512"]:
        raise ValueError("Plugin hash mismatch")
    world = "world" if label == "chunky" else "tp_" + name.lower()
    settings = gzip.decompress((run / world / "data/minecraft/world_gen_settings.dat").read_bytes())
    # Check the saved 26.3 TAG_Long as well as the seed requested on the command line.
    seeds = re.findall(rb"\x04\x00\x04seed(.{8})", settings, re.DOTALL)
    if seeds != [(114862964781274189).to_bytes(8, "big")]:
        raise ValueError("Wrong or missing saved seed")
    path = work / "results" / f"tp_{label}_{side}.txt"
    summary = parse(path.read_text(encoding="utf-8-sig"))
    center = 512 if ordered else 0
    expected = {"PLUGIN": name}
    if label == "chunky":
        expected.update(CHUNKY_RADIUS_BLOCKS="256", CHUNKY_CHUNKS="1089")
    else:
        expected.update(CENTER=str(center), ORDERED=str(ordered).lower(), CHUNKS="81", BLOCKS_COUNT="7962624")
    if any(summary[k] != v for k, v in expected.items()):
        raise ValueError("Unexpected generation workload")
    result = hashes(Path(str(path) + ".detail.txt").read_text(encoding="utf-8-sig"), center)
    for field in ("BLOCKS", "BIOMES", "HEIGHTMAPS", "LIGHT", "MASTER"):
        if result[field] != summary[field]:
            raise ValueError("Summary disagrees with detailed sample")
    return dict(hashes=result, harness=sha256((run / "plugins/ChunkBench.jar").read_bytes()).hexdigest(),
                settings=sha256(settings).hexdigest())


def compare(first, second):
    if any(first[k] != second[k] for k in ("harness", "settings")):
        raise ValueError("Harness or world settings changed")
    return [k for k in FIELDS if first["hashes"][k] != second["hashes"][k]]


def report(paths, ordered):
    if paths[0].resolve() == paths[1].resolve():
        raise ValueError("Supply two independent runs")
    result = {}
    for label in (["terraform"] if ordered else PLUGINS):
        runs = [{side: sample(path, label, side, ordered) for side in SIDES} for path in paths]
        result[PLUGINS[label]] = dict(runs=runs,
            differences=[compare(run["stock"], run["pillow"]) for run in runs],
            repeat_differences={side: compare(runs[0][side], runs[1][side]) for side in SIDES})
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs", type=Path, nargs=2)
    parser.add_argument("--ordered", action="store_true")
    args = parser.parse_args()
    print(json.dumps(report(args.runs, args.ordered), indent=2))
