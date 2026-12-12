"""Compare two launch profiles of one server build, including disk verification."""
import argparse
import json
import os
from pathlib import Path

from budget import ARENAS, ELASTIC, flags, pauses
from generation import read_trial, trial, verify_pair
from measure import ASSETS, JAVA, digest

PROFILES = {"standard": ("pillow", JAVA + ["-Xlog:gc:file=gc.log"]), "elastic": ("pillow", flags(ELASTIC))}


def measure(prefix, classpath, radius, verify_only=False):
    if "glibc.malloc.arena_max=" in os.getenv("GLIBC_TUNABLES", "") or "MALLOC_ARENA_MAX" in os.environ:
        raise ValueError("Remove inherited arena overrides for the standard trial")
    passes = {key: [] for key in PROFILES}
    for reverse in (False, True):
        for key in reversed(PROFILES) if reverse else PROFILES:
            folder = Path(f"{prefix}-{key}-{int(reverse)}")
            if not verify_only:
                if key == "elastic":
                    os.environ.update(ARENAS)
                try:
                    trial(folder, key, reverse, radius, PROFILES)
                finally:
                    os.environ.pop("MALLOC_ARENA_MAX", None)
            run = read_trial(folder, key, reverse, radius, classpath, PROFILES)
            run["gc"] = pauses((folder / "gc.log").read_text())
            passes[key].append(run)
    profiles = {}
    for key, pair in passes.items():
        profiles[key] = dict(java=PROFILES[key][1], environment=ARENAS if key == "elastic" else {},
                             **verify_pair.combine(*pair))
    return dict(cpu=next(line.split(":", 1)[1].strip() for line in Path("/proc/cpuinfo").read_text().splitlines()
                         if line.startswith("model name")), cpus=sorted(os.sched_getaffinity(0)), minecraft="26.3",
                pillow_sha256=digest(ASSETS / "pillow.jar"), elastic_profile_sha256=digest(ELASTIC),
                radius_chunks=radius, warmup_radius_chunks=16, profiles=profiles)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prefix", default="elastic-generation")
    parser.add_argument("--classpath", required=True, help="VerifyPregen classes and Spigot libraries")
    parser.add_argument("--radius", default=24, type=int)
    parser.add_argument("--verify-only", action="store_true")
    args = parser.parse_args()
    if args.radius < 1:
        parser.error("Use a positive radius in chunks")
    result = measure(args.prefix, args.classpath, args.radius, args.verify_only)
    Path(args.prefix + ".json").write_text(json.dumps(result, indent=2) + "\n")
