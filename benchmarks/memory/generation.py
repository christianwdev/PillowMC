"""Check the throughput cost of each memory profile on fresh worlds."""
import argparse
import json
import os
import sys
from pathlib import Path

from cycles import PROFILES, append_trim, profile_options
from measure import ASSETS, SEED, digest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "docker"))
import run
import verify_pair


def trial(path, profile, reverse, radius, profiles=PROFILES, *, threads=16, warmup=16):
    name, java = profiles[profile]
    binary = ASSETS / (name + ".jar")
    folder = run.new_pregen_dir(str(path), "")
    run.write_spigot_configs(folder, str(SEED))
    command = java + ["--add-modules=jdk.incubator.vector", f"-Dmax.bg.threads={threads}",
                      "-jar", str(binary), "--nogui"]
    centers = run.pregen_centers(radius * 16, 4, reverse)
    result = run.run_pregen_process(command, folder, pillow=True, warmup=warmup * 16,
                                    radius=radius * 16, centers=centers, snapshot=True)
    result.update(mode="pillow-pregen-disk", engine=profile, threads=threads, sha256=digest(binary), java=java,
                  warmup_radius=warmup, arenas=os.getenv("MALLOC_ARENA_MAX"), cpus=sorted(os.sched_getaffinity(0)))
    Path(str(path) + ".log").write_text("BENCH_JSON:" + json.dumps(result) + "\n")


def read_trial(folder, profile, reverse, radius, classpath, profiles=PROFILES, *, threads=16,
               warmup=None, arenas=None, cpus=None):
    name, java = profiles[profile]
    raw = json.loads(Path(str(folder) + ".log").read_text().removeprefix("BENCH_JSON:"))
    if raw["engine"] != profile or raw["threads"] != threads or raw["mode"] != "pillow-pregen-disk":
        raise ValueError(f"Unexpected engine or worker count in {folder}")
    if warmup is not None and (raw.get("warmup_radius") != warmup or raw.get("cpus") != cpus
                               or raw["arenas"] != arenas):
        raise ValueError(f"Unexpected warmup, affinity or allocator in {folder}")
    if raw["sha256"] != digest(ASSETS / (name + ".jar")) or raw["java"] != java:
        raise ValueError(f"Build or JVM settings changed in {folder}")
    result = verify_pair.read_pass(folder, radius, reverse, classpath)
    if result["seed"] != str(SEED):
        raise ValueError(f"Unexpected seed in {folder}")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--prefix", default="speed")
    parser.add_argument("--radius", type=int, default=24)
    parser.add_argument("--classpath", required=True, help="VerifyPregen classes and Spigot classpath")
    parser.add_argument("--verify-only", action="store_true")
    profile_options(parser)
    parser.add_argument("--candidate-first", action="store_true",
                        help="Start the forward pass with the new build in a two-build comparison")
    args = parser.parse_args()
    if args.radius < 1:
        parser.error("Radius must be positive")
    if args.candidate_first and not args.builds_only:
        parser.error("--candidate-first requires --builds-only")
    if args.builds_only:
        del PROFILES["lean"]
    added = append_trim(PROFILES, args.builds_only) if args.add_linux_trim else None
    passes = {profile: [] for profile in PROFILES}
    for reverse in [False, True]:
        for profile in (reversed(PROFILES) if reverse != args.candidate_first else PROFILES):
            folder = Path(f"{args.prefix}-{profile}-" + ("reverse" if reverse else "forward"))
            print(folder, flush=True)
            if not args.verify_only and (added is None or profile == added):
                trial(folder, profile, reverse, args.radius)
            passes[profile].append(read_trial(folder, profile, reverse, args.radius, args.classpath))
    summary = {name: verify_pair.combine(*pair) for name, pair in passes.items()}
    for profile, (name, java) in PROFILES.items():
        summary[profile].update(java=java, sha256=digest(ASSETS / (name + ".jar")))
    Path(args.prefix + ".json").write_text(json.dumps(summary, indent=2) + "\n")
    for name, result in summary.items():
        print(name, result["all"])
