"""Open copies of the compatibility test data on both builds. Never point this at live worlds."""
import argparse
from hashlib import sha256, sha512
import json
import os
from pathlib import Path
import re
import shutil
import subprocess

from compare import CHECKS, FLAGS, LOCK, sha, verify
from generation_report import FIELDS, PLUGINS, SIDES, hashes, sample


def copy_fixture(source, dest, worlds, required):
    if source.resolve() in dest.resolve().parents or dest.exists():
        raise ValueError("Choose a new directory outside the source")
    for entry in source.rglob("*"):
        if entry.is_symlink():
            raise ValueError("Unexpected symbolic link in test data")
    props = (source / "server.properties").read_text().splitlines()
    for key, value in (("server-ip", "127.0.0.1"), ("server-port", "0"), ("enable-rcon", "false")):
        if [p for p in props if re.match(rf"\s*{key}\b", p)] != [f"{key}={value}"]:
            raise ValueError("Expected loopback-only test server")
    installed = {p.name for p in (source / "plugins").glob("*.jar")}
    if installed != set(required):
        raise ValueError(f"Unexpected plugin set {installed}")
    dest.mkdir()
    for name in ("server.properties", "bukkit.yml", "spigot.yml", "eula.txt"):
        shutil.copyfile(source / name, dest / name)
    for folder in {"plugins", "world", *worlds}:
        shutil.copytree(source / folder, dest / folder)
    for name, digest in required.items():
        if sha512((dest / "plugins" / name).read_bytes()).hexdigest() != digest:
            raise ValueError("Mismatched plugin " + name)


def start(folder, binary, flags, profile):
    env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "TEMP", "TMP", "LANG") if k in os.environ}
    env["HOME"] = str(folder)
    report = folder / "reload.log"
    record = ["-XX:StartFlightRecording=filename=reload.jfr,settings=profile,dumponexit=true"] if profile else []
    with report.open("x") as out:
        subprocess.run(["java", *FLAGS, *record, f"-Duser.home={folder}", *flags, "-jar", binary, "--nogui"],
                       cwd=folder, env=env, stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.STDOUT,
                       timeout=180, check=True)
    log = report.read_text(errors="replace")
    if re.search(r"/(ERROR|SEVERE|FATAL)\]|Exception in thread|generated an exception|Caused by:", log):
        raise ValueError("Server exception in " + str(report))
    if "Stopping server" not in log or "Saving chunks for level" not in log:
        raise ValueError("Incomplete shutdown")
    if profile and not (folder / "reload.jfr").stat().st_size:
        raise ValueError("Missing recording")
    return log


def plugin_data(args, writer, reader, original):
    folder = args.work / f"plugins-{writer}-to-{reader}"
    required = {name.lower() + ".jar": LOCK[name.lower()]["sha512"] for name in CHECKS}
    required["PillowProbe.jar"] = sha512((args.probe / "PillowProbe.jar").read_bytes()).hexdigest()
    copy_fixture(args.probe / writer, folder, ["probe_flat"], required)
    log = start(folder, getattr(args, reader), ["-Dprobe.phase=read"], args.profile)
    result = verify(log, "read")
    if result["versions"] != original[writer]["phases"]["read"]["versions"]:
        raise ValueError("Changed plugin versions")
    for rel, digest in original[writer]["dependencies"].items():
        path = (folder / rel).resolve()
        if folder not in path.parents or sha(path) != digest:
            raise ValueError("Runtime dependency mismatch")
    return result["checks"]


def frozen_time(log):
    markers = re.findall(r"FROZEN_RELOAD_OK time=(\d+)\s*$", log, re.MULTILINE)
    if len(markers) != 1:
        raise ValueError("Expected one frozen reload marker")
    return int(markers[0])


def generation(args, writer, label, name):
    source = args.generators / f"run_tp_{label}_{writer}"
    world = "world" if label == "chunky" else "tp_" + name.lower()
    pin = LOCK[name.lower()]
    required = {pin["url"].split("/")[-1]: pin["sha512"], "ChunkBench.jar": sha512(args.bench.read_bytes()).hexdigest()}
    region = source / world / "dimensions/minecraft/overworld/region"
    bundle = args.generators / "run_tp_chunky_stock/bundler"
    cp = os.pathsep.join(str(bundle / sub / "*") for sub in ("versions", "libraries"))
    tool = Path(__file__).resolve().parents[2] / "scripts/tools/VerifyPregen.java"
    check = subprocess.check_output(["java", "-Xmx768M", "-cp", cp, tool, region, "-4", "-4", "4", "4", "--heights"],
                                    text=True, timeout=90)
    if "Verified 81 FULL chunks" not in check or "Verified all saved heightmaps for 81 chunks" not in check:
        raise ValueError("Missing saved terrain")
    flags = ["-Dbench.seed=114862964781274189", "-Dbench.parityOut=reload.txt"]
    if label == "chunky":
        flags += ["-Dbench.mode=wg-parity-exact", "-Dbench.wgCenterX=0", "-Dbench.wgCenterZ=0", "-Dbench.wgRadius=4"]
    else:
        flags += ["-Dbench.mode=third-party-gen", "-Dbench.genPlugin=" + name, "-Dbench.genRadius=4"]
    source_info = sample(args.generators, label, writer, False)
    files = {f.name: sha256(f.read_bytes()).hexdigest() for f in sorted(region.glob("*.mca"))}
    times = set()
    if args.frozen:
        flags.append("-Dbench.frozenReload=true")

    def read(reader, attempt):
        dest = args.work / f"{label}-{writer}-to-{reader}-{attempt}"
        copy_fixture(source, dest, [world], required)
        copied = dest / region.relative_to(source)
        if not files or files != {f.name: sha(f) for f in copied.glob("*.mca")}:
            raise ValueError("Region input changed")
        jar = dest / "plugins/ChunkBench.jar"
        if args.reader_bench:
            shutil.copyfile(args.reader_bench, jar)
        if sha(jar) != args.reader_hash:
            raise ValueError("Reader harness changed")
        log = start(dest, getattr(args, reader), flags, args.profile)
        if args.frozen:
            times.add(frozen_time(log))
            if len(times) != 1:
                raise ValueError("Different initial game times")
        path = dest / ("reload.txt" if label == "chunky" else "reload.txt.detail.txt")
        if label == "chunky" and "WG-PARITY-EXACT verified 81 chunks" not in log:
            raise ValueError("Missing exact comparison")
        return hashes(path.read_text(), 0)

    runs = [{reader: read(reader, i) for reader in SIDES} for i in range(args.repeats)]
    return dict(regions=files, saved_settings=source_info["settings"], runs=runs, frozen_time=next(iter(times), None),
                differences=[[k for k in FIELDS if pair["stock"][k] != pair["pillow"][k]] for pair in runs],
                repeat_differences={side: [k for k in FIELDS if len({pair[side][k] for pair in runs}) > 1]
                                    for side in SIDES} if len(runs) > 1 else None)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("probe", "generators", "work", "bench", *SIDES):
        parser.add_argument("--" + option, type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--profile", action="store_true")
    parser.add_argument("--reader-bench", type=lambda p: Path(p).resolve(), help="Use a newer reader on both copies")
    parser.add_argument("--frozen", action="store_true", help="Freeze in onEnable and fence region lighting")
    parser.add_argument("--repeats", type=int, choices=range(1, 11), default=2)
    args = parser.parse_args()
    args.reader_hash = sha(args.reader_bench or args.bench)
    original = json.loads((args.probe / "result.json").read_text())
    binaries = {side: sha(getattr(args, side)) for side in SIDES}
    if len(set(binaries.values())) != 2 or any(binaries[k] != original[k]["binary"] for k in SIDES):
        parser.error("Supply the same stock and candidate binaries as the original probe")
    args.work.mkdir(parents=True)
    output = dict(binaries=binaries, harness=sha(args.bench), reader=args.reader_hash, profiled=args.profile, writers={})
    failures = []
    for writer, other in (("stock", "pillow"), ("pillow", "stock")):
        row = output["writers"][writer] = {}
        row["cross_read"] = plugin_data(args, writer, other, original)
        print(writer, "plugin data read on", other, flush=True)
        for label, name in PLUGINS.items():
            result = row[name] = generation(args, writer, label, name)
            print(writer, name, "differences", result["differences"], flush=True)
            if any(result["differences"]) or any((result["repeat_differences"] or {}).values()):
                failures.append((writer, name))
            (args.work / "progress.json").write_text(json.dumps(output, indent=2) + "\n")
    (args.work / "progress.json").rename(args.work / "result.json")
    if failures:
        raise ValueError("Reload differences: " + str(failures))


if __name__ == "__main__":
    main()
