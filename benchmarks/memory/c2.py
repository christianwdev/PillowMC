"""Additional process and generation trials for Linux compiler and allocator profiles."""
import argparse
import json
import os
import platform
import statistics
import subprocess
from pathlib import Path

from budget import flags, pauses
from generation import trial, read_trial, verify_pair
from measure import ASSETS, CONFIG, JAVA, SEED, Session, digest
from summarize import PHASES, read_run


def settings(mode, variant="c2"):
    profile = Path(__file__).with_name(f"{mode}-{variant}-linux.args")
    small = mode == "small"
    default = flags() if small else JAVA + ["-Xlog:gc:file=gc.log"]
    command = flags(profile)
    if [x for x in default if x.startswith("-Xm")] != [x for x in command if x.startswith("-Xm")]:
        raise ValueError("Both launches must use identical heap limits")
    return ({"control": ("pillow", default), variant: ("pillow", command)},
            {"MALLOC_ARENA_MAX": "2" if small else "4"}, profile)


def plan(mode, prefix, variant="c2"):
    for index in range(3):
        engines = ["pillow"] if mode == "standard" or variant == "tiered" else ["pillow", "calcite"]
        if index % 2:
            engines.reverse()
        for name in engines:
            yield Path(f"{prefix}-{index+1}-{name}"), name


def footprint(mode, prefix, cpus, verify, variant):
    profiles, env, profile = settings(mode, variant)
    builds = {}
    for folder, name in plan(mode, prefix, variant):
        native = name == "calcite"
        java, environment = (JAVA, None) if native else (profiles[variant][1], env)
        sha = digest(ASSETS / ("calcite" if native else "pillow.jar"))
        build = builds.setdefault(name, dict(sha256=sha, runs=[]))
        if not verify:
            server = Session(folder, name, False, java=java, environment=environment)
            try:
                server.run(False)
            finally:
                server.finish()
            (folder / "result.json").write_text(json.dumps(server.result, indent=2) + "\n")
        raw = json.loads((folder / "result.json").read_text())
        run = read_run(folder, name, sha, java=java)
        if (build["sha256"] != sha or run.pop("cpus") != cpus or "startup_s" not in run
                or raw.get("environment") != environment):
            raise ValueError(f"Changed configuration in {folder}")
        if not native:
            run["gc"] = pauses((folder / "gc.log").read_text())
        build["runs"].append(run)
    for build in builds.values():
        runs = build["runs"]
        values = {phase: [r["phases_kib"][phase]["pss"] for r in runs] for phase in PHASES}
        values["peak_rss"] = [r["peak_rss_kib"] for r in runs]
        build["median_mib"] = {key: round(statistics.median(series) / 1024, 2) for key, series in values.items()}
    return dict(seed=str(SEED), minecraft="26.3", properties=CONFIG, cpus=cpus, builds=builds,
                cpu=next(line.split(":", 1)[1].strip() for line in Path("/proc/cpuinfo").read_text().splitlines()
                         if line.startswith("model name")), kernel=platform.release(),
                java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).splitlines(),
                order=[name for _, name in plan(mode, prefix, variant)], profile_sha256=digest(profile),
                flags=profiles[variant][1][1:], environment=env)


def generate(mode, prefix, cpus, verify, classpath, variant):
    profiles, env, profile = settings(mode, variant)
    threads, radius, warmup = (2, 8, 6) if mode == "small" else (16, 24, 16)
    passes = {key: [] for key in profiles}
    for reverse in (False, True):
        for key in reversed(profiles) if reverse else profiles:
            folder = Path(f"{prefix}-{key}-{int(reverse)}")
            arena = env["MALLOC_ARENA_MAX"] if key == variant else None
            if not verify:
                if arena:
                    os.environ.update(env)
                try:
                    trial(folder, key, reverse, radius, profiles, threads=threads, warmup=warmup)
                finally:
                    os.environ.pop("MALLOC_ARENA_MAX", None)
            run = read_trial(folder, key, reverse, radius, classpath, profiles, threads=threads,
                             warmup=warmup, arenas=arena, cpus=cpus)
            run["gc"] = pauses((folder / "gc.log").read_text())
            passes[key].append(run)
    results = {key: dict(java=profiles[key][1], environment=env if key == variant else {},
                         **verify_pair.combine(*pair)) for key, pair in passes.items()}
    return dict(cpus=cpus, minecraft="26.3", pillow_sha256=digest(ASSETS / "pillow.jar"),
                profile_sha256=digest(profile), radius_chunks=radius, warmup_radius_chunks=warmup, profiles=results)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("standard", "small"))
    parser.add_argument("--prefix")
    parser.add_argument("--classpath", help="Run the generation comparison with this VerifyPregen classpath")
    parser.add_argument("--verify-only", action="store_true")
    parser.add_argument("--tiered", action="store_true", help="Repeat the small C2 profile with tiered compilation")
    args = parser.parse_args()
    if args.tiered and args.mode != "small":
        parser.error("Use --tiered with small")
    variant = "tiered" if args.tiered else "c2"
    cpus = sorted(os.sched_getaffinity(0))
    if len(cpus) != (2 if args.mode == "small" else 24):
        parser.error("Use two logical CPUs for small, 24 for standard")
    if "MALLOC_ARENA_MAX" in os.environ or "glibc.malloc.arena_max=" in os.getenv("GLIBC_TUNABLES", ""):
        parser.error("Remove inherited arena overrides")
    prefix = args.prefix or args.mode + "-" + variant + ("-speed" if args.classpath else "")
    if args.classpath:
        data = generate(args.mode, prefix, cpus, args.verify_only, args.classpath, variant)
    else:
        data = footprint(args.mode, prefix, cpus, args.verify_only, variant)
    Path(prefix + ".json").write_text(json.dumps(data, indent=2) + "\n")
