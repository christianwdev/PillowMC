"""JDK 25 AOT study on Linux. All launches use fresh, disposable loopback worlds."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import tempfile
import time
import zipfile

from measure import digest, footprint

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "docker"))
import run
import verify_pair

PROFILES = ("vector", "standard", "bundled-aot", "classpath-aot", "classpath")
NATIVE = "--enable-native-access=ALL-UNNAMED"


def direct_launch(jar, libs):
    """Preserve the bootstrap's order and verify the extracted artifacts."""
    paths = []
    with zipfile.ZipFile(jar) as bundle:
        for group in ("versions", "libraries"):
            for line in bundle.read("META-INF/" + group + ".list").decode().splitlines():
                sha, name = line.split(" *")
                if name.startswith("minecraft-server"):  # Excluded by CraftBukkit bootstrap.
                    continue
                path = libs / group / name
                if (path.resolve().parent != libs / group or os.pathsep in str(path)
                        or not name.endswith(".jar") or digest(path) != sha):
                    raise ValueError("Invalid classpath entry " + name)
                paths.append(str(path))
        main = bundle.read("META-INF/main-class").decode().strip()
    if not paths or main != "org.bukkit.craftbukkit.Main":
        raise ValueError("Unexpected server entry point")
    return ["-cp", os.pathsep.join(paths), main, "--nogui"]


def training_counts(log):
    def count(pattern):
        values = re.findall(pattern, log)
        if len(values) != 1 or int(values[0]) <= 0:
            raise ValueError(f"Expected one nonzero AOT count for {pattern}")
        return int(values[0])
    return dict(linked_classes=count(r"instance classes\s*=\s*\d+, aot-linked =\s*(\d+)"),
                method_profiles=count(r"MethodTrainingData\s*=\s*(\d+)"))


def check_load(log, cached):
    statuses = re.findall(r"Using AOT-linked classes: (true|false)", log)
    if "[error" in log or statuses != [str(cached).lower()]:
        raise ValueError("Unexpected HotSpot AOT status. Inspect the per-run aot.log")


def sample(phases, name, pid, duration):
    mem = footprint(pid)
    ticks = run.compiler_ticks(pid)
    phases[name] = dict(wall_s=round(duration, 3), pss_mib=round(mem["pss"] / 1024, 2),
                        uss_mib=round(mem["uss"] / 1024, 2),
                        live_compiler_cpu_s=sum(ticks.values()) / run.CLK_TCK if ticks else None)


def train(root, name, common, launch):
    work = root / ("train-" + name)
    work.mkdir()
    run.write_spigot_configs(work, run.SEED)
    config = work / "training.aotconfig"
    cache = root / (name + ".aot")
    flags = common + ["-Xms512M", "-Xmx3G", "-Dmax.bg.threads=4", f"-XX:AOTConfiguration={config}"]
    started = time.monotonic()
    run.run_pregen_process(flags + ["-XX:AOTMode=record"] + launch, work, pillow=True, warmup=0,
                           radius=256, centers=[2_000_000], snapshot=True)
    if not config.is_file():
        raise ValueError("HotSpot did not record an AOT configuration")
    # Without this create-only option the flat classpath exceeds the archive
    # heap object size limit in our JDK. Never export it to a server JVM.
    extra = ["-XX:+UnlockDiagnosticVMOptions", "-XX:-AOTInvokeDynamicLinking"] if name == "classpath" else []
    with (work / "create.log").open("x") as log:
        subprocess.run(flags + extra + ["-XX:AOTMode=create", f"-XX:AOTCache={cache}", "-Xlog:aot=info"] + launch,
                       cwd=work, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=180)
    elapsed = time.monotonic() - started
    counts = training_counts((work / "create.log").read_text())
    if not cache.stat().st_size:
        raise ValueError("Empty AOT cache")
    config.unlink()
    print(name, counts, flush=True)
    return dict(**counts, bytes=cache.stat().st_size, sha256=digest(cache), training_s=round(elapsed, 3))


def jvm_options(lib):
    flags = ["java", "-XX:+UseCompactObjectHeaders"]
    if lib:
        flags.extend([NATIVE, f"-Dpillowmc.libdeflate={lib}"])
    return flags


def prepare_cache(jar, target, lib):
    """Publish only a verified cache, never a training world or an incomplete archive."""
    if target.exists() or target.is_symlink():
        raise FileExistsError(f"Choose a new AOT cache path: {target}")
    options = jvm_options(lib)
    launch = ["-jar", str(jar), "--nogui"]
    with tempfile.TemporaryDirectory(prefix=".pillow-training-", dir=target.parent) as tmp:
        root = Path(tmp).resolve()
        trained = train(root, "bundled", options, launch)
        archive = root / "bundled.aot"
        # The empty main-class override runs only the bootstrap and checks the
        # archive under strict mode. No server process opens the live world.
        check = subprocess.run(options + ["-Xmx3G", "-DbundlerMainClass=", "-XX:AOTMode=on",
                                          f"-XX:AOTCache={archive}", "-Xlog:aot=info"] + launch,
                               cwd=root, capture_output=True, text=True, check=True, timeout=120)
        check_load(check.stdout + check.stderr, True)
        os.link(archive, target)  # Same filesystem. Never replace a concurrent writer's cache.
    print(json.dumps(trained, indent=2))
    print(shlex.join(options + ["-Xms512M", "-Xmx3G", f"-XX:AOTCache={target}"] + launch))


def setup(root, jar, lib):
    libs = root / "bundler"
    common = jvm_options(lib) + [f"-DbundlerRepoDir={libs}"]
    bundled = ["-jar", str(jar), "--nogui"]
    with (root / "extract.log").open("x") as log:
        subprocess.run(common + ["-DbundlerMainClass="] + bundled, cwd=root, stdout=log, stderr=subprocess.STDOUT,
                       check=True, timeout=120)
    launches = {"bundled": bundled, "classpath": direct_launch(jar, libs)}
    trained = {name: train(root, name, common, launch) for name, launch in launches.items()}
    info = dict(java=subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT, text=True).splitlines(),
                jar_sha256=digest(jar), native_sha256=digest(lib) if lib else None, caches=trained,
                common=common, launches=launches)
    (root / "training.json").write_text(json.dumps(info, indent=2) + "\n")
    return info


def server_args(info, root, profile):
    if profile not in PROFILES:
        raise ValueError(profile)
    mode = "classpath" if profile.startswith("classpath") else "bundled"
    flags = []
    if profile == "vector":
        flags.append("--add-modules=jdk.incubator.vector")
    if profile.endswith("-aot"):
        cache = root / (mode + ".aot")
        if digest(cache) != info["caches"][mode]["sha256"]:
            raise ValueError("AOT cache changed after training")
        flags += ["-XX:AOTMode=on", f"-XX:AOTCache={cache}"]
    return flags + info["launches"][mode]


def command(info, root, profile, many):
    heap, threads = (6, 16) if many else (3, 1)
    flags = [f"-Xms{heap}G", f"-Xmx{heap}G", f"-Dmax.bg.threads={threads}", "-Xlog:aot=info:file=aot.log"]
    return info["common"] + flags + server_args(info, root, profile)


def trial(root, info, profile, many, reverse, cpus):
    size = "many" if many else "one"
    radius = 64 if many else 32
    name = f"{size}-{profile}-{int(reverse)}"
    print("Starting", name, flush=True)
    path = root / name
    path.mkdir()
    run.write_spigot_configs(path, run.SEED)
    cmd = command(info, root, profile, many)
    stages = {}
    result = run.run_pregen_process(["taskset", "-c", ",".join(map(str, cpus)), *cmd], path,
                                    pillow=True, warmup=512, radius=radius * 16,
                                    centers=run.pregen_centers(radius * 16, 4, reverse), snapshot=True,
                                    observe=lambda *args: sample(stages, *args))
    check_load((path / "aot.log").read_text(), profile.endswith("-aot"))
    result.update(engine=profile, mode="pillow-pregen-disk", threads=16 if many else 1, cpus=cpus, stages=stages)
    (root / (name + ".log")).write_text("BENCH_JSON:" + json.dumps(result) + "\n")


def measure(root, info, cores):
    all_cpus = sorted(os.sched_getaffinity(0))
    if len(set(cores)) != 2 or not set(cores) <= set(all_cpus):
        raise ValueError("Choose two distinct available CPU IDs")
    for many in (True, False):
        for reverse in (False, True):
            cpus = all_cpus if many else [cores[int(reverse)]]
            for profile in reversed(PROFILES) if reverse else PROFILES:
                trial(root, info, profile, many, reverse, cpus)


def read_trial(root, profile, many, reverse, cpus, classpath):
    size = "many" if many else "one"
    path = root / f"{size}-{profile}-{int(reverse)}"
    raw = json.loads(path.with_suffix(".log").read_text().removeprefix("BENCH_JSON:"))
    if (raw["engine"] != profile or raw["mode"] != "pillow-pregen-disk"
            or raw["threads"] != (16 if many else 1) or raw["cpus"] != cpus):
        raise ValueError(f"Unexpected server or affinity in {path}")
    check_load((path / "aot.log").read_text(), profile.endswith("-aot"))
    stages = raw["stages"]
    if set(stages) != {"ready", "warmup", "area1", "area2", "area3", "area4"}:
        raise ValueError(f"Missing phase in {path}")
    for stage in stages.values():
        if not (stage["wall_s"] > 0 and stage["pss_mib"] >= stage["uss_mib"] > 0):
            raise ValueError(f"Invalid phase in {path}")
    result = verify_pair.read_pass(path, 64 if many else 32, reverse, classpath)
    if result["seed"] != run.SEED:
        raise ValueError(f"Unexpected world seed in {path}")
    for i, window in enumerate(result["windows"], 1):
        if stages[f"area{i}"]["wall_s"] != window["wall_s"]:
            raise ValueError(f"Window timing mismatch in {path}")
    return dict(**result, stages=stages, cpus=cpus)


def report(root, info, cores, classpath):
    all_cpus = sorted(os.sched_getaffinity(0))
    data = {key: info[key] for key in ("jar_sha256", "native_sha256", "java", "caches")}
    data["cpu"] = next(line.split(":", 1)[1].strip() for line in Path("/proc/cpuinfo").read_text().splitlines()
                       if line.startswith("model name"))
    data["warmup_radius_chunks"] = 32
    data["order"] = list(PROFILES)
    # Recheck snapshots only after all timed runs have stopped.
    with ThreadPoolExecutor(max_workers=min(6, len(all_cpus))) as pool:
        for many in (True, False):
            passes = {(name, rev): pool.submit(read_trial, root, name, many, rev,
                                               all_cpus if many else [cores[int(rev)]], classpath)
                      for name in PROFILES for rev in (False, True)}
            data["many" if many else "one"] = {
                name: verify_pair.combine(passes[name, False].result(), passes[name, True].result())
                for name in PROFILES
            }
    (root / "results.json").write_text(json.dumps(data, indent=2) + "\n")
    return data


def check_plugins(root, info, jar, stock, cache):
    """Train without plugins, then check both AOT launchers across a full plugin restart."""
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "plugins"))
    import compare
    work = root / "plugins"
    work.mkdir()
    cache.mkdir(exist_ok=True, parents=True)
    plugins = [compare.artifact(cache, key.lower()) for key in compare.CHECKS]
    probe = compare.build(work, stock, plugins)
    eula = root / "train-bundled" / "eula.txt"
    results = {"stock": compare.run(work / "stock", stock, probe, plugins, eula, False)}
    for mode in ("bundled", "classpath"):
        folder = work / mode
        launch = [*info["common"][1:], "-Xlog:aot=info", *server_args(info, root, mode + "-aot")]
        result = compare.run(folder, jar, probe, plugins, eula, False, launch=launch)
        for phase in ("write", "read"):
            check_load((folder / f"{phase}.log").read_text(errors="replace"), True)
            if result["phases"][phase]["versions"] != results["stock"]["phases"][phase]["versions"]:
                raise ValueError(f"Plugin versions changed in {phase}")
        if result["dependencies"] != results["stock"]["dependencies"]:
            raise ValueError(f"Plugin dependencies changed in {mode}")
        results[mode] = result
    (work / "results.json").write_text(json.dumps(results, indent=2) + "\n")


def small_heap(root, info):
    """Paired 512 MiB trials using the existing Vanilla world and Linux memory harness."""
    from budget import flags
    from measure import ASSETS, Session
    if digest(ASSETS / "pillow.jar") != info["jar_sha256"] or not Path("fixture/result.json").is_file():
        raise ValueError("Expected the measured build in assets/pillow.jar and a prepared fixture")
    profiles = ("standard", "bundled-aot", "classpath-aot")
    java = flags() + [arg for arg in info["common"][1:] if arg != "-XX:+UseCompactObjectHeaders"]
    java.append("-Xlog:aot=info:file=aot.log")
    results = {profile: [] for profile in profiles}
    for i in range(3):
        for profile in profiles[i:] + profiles[:i]:
            folder = root / f"small-{i}-{profile}"
            server = Session(folder, "pillow", False, java=java, launch=server_args(info, root, profile))
            try:
                server.run(False)
            finally:
                server.finish()
            check_load((folder / "aot.log").read_text(), profile.endswith("-aot"))
            if server.result["still_loaded"]:
                raise ValueError("Targets remained loaded")
            (folder / "result.json").write_text(json.dumps(server.result, indent=2) + "\n")
            phases = server.result["phases"]
            results[profile].append(dict(startup_s=server.result["startup_s"], cpus=server.result["cpus"],
                                         still_loaded=server.result["still_loaded"],
                                         kib={key: phase["kib"] for key, phase in phases.items()}))
    (root / "small.json").write_text(json.dumps(results, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--work", type=Path, help="New directory for the full benchmark")
    mode.add_argument("--prepare-cache", type=Path, help="Train and verify only the standard -jar cache")
    parser.add_argument("--jar", type=Path, required=True, help="PillowMC bootstrap JAR")
    parser.add_argument("--libdeflate", type=Path, help="Enable native storage compression on every profile")
    parser.add_argument("--cores", type=int, nargs=2, metavar=("FORWARD", "REVERSE"), default=[3, 9])
    parser.add_argument("--classpath", help="Independent VerifyPregen classes and stock libraries")
    parser.add_argument("--plugins", type=Path, nargs=2, metavar=("STOCK_JAR", "PLUGIN_CACHE"),
                        help="Also run the seven pinned plugins against stock and both caches")
    parser.add_argument("--small", action="store_true", help="Run the 512 MiB checks using the prepared fixture")
    args = parser.parse_args()
    jar = args.jar.resolve(strict=True)
    lib = args.libdeflate.resolve(strict=True) if args.libdeflate else None
    if args.prepare_cache:
        if args.plugins or args.small or args.classpath:
            parser.error("Benchmark options require --work")
        prepare_cache(jar, args.prepare_cache.absolute(), lib)
        return
    if not args.classpath:
        parser.error("--work requires --classpath for independent verification")
    root = args.work.resolve()
    root.mkdir()
    info = setup(root, jar, lib)
    measure(root, info, args.cores)
    report(root, info, args.cores, args.classpath)
    if args.small:
        original = os.sched_getaffinity(0)
        try:
            os.sched_setaffinity(0, args.cores)
            small_heap(root, info)
        finally:
            os.sched_setaffinity(0, original)
    if args.plugins:
        check_plugins(root, info, jar, *(arg.resolve() for arg in args.plugins))


if __name__ == "__main__":
    main()
