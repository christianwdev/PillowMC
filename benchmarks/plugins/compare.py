"""Compare seven pinned plugins across a real save and restart. Requires JDK 25."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import urllib.request
import zipfile

HERE = Path(__file__).resolve().parent
LOCK = json.loads((HERE / "plugins.lock.json").read_text())
CHECKS = {"WorldEdit": 2448, "WorldGuard": 36, "GriefPrevention": 35, "Multiverse-Core": 1,
          "PlaceholderAPI": 3, "LuckPerms": 3, "CoreProtect": 2}
FLAGS = ["-XX:ActiveProcessorCount=6", "-Xms512M", "-Xmx3G"]
CONFIG = """server-ip=127.0.0.1
server-port=0
enable-rcon=false
online-mode=false
enforce-secure-profile=false
level-seed=114862964781274189
view-distance=5
simulation-distance=4
difficulty=peaceful
allow-nether=false
level-type=minecraft:flat
generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}]}
"""


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def artifact(cache, key):
    pin = LOCK[key]
    prefix = f"https://cdn.modrinth.com/data/{pin['project']}/versions/{pin['release']}/"
    if not pin["url"].startswith(prefix) or not pin["url"].endswith(".jar"):
        raise ValueError(f"Unexpected source for {key}")
    path = cache / (key + ".jar")
    if not path.exists():
        request = urllib.request.Request(pin["url"], headers={"User-Agent": "PillowMC/compatibility (github.com/christianwdev/PillowMC)"})
        with urllib.request.urlopen(request, timeout=90) as response:
            data = response.read()
        if hashlib.sha512(data).hexdigest() != pin["sha512"]:
            raise ValueError(f"Download digest mismatch for {key}")
        path.write_bytes(data)
    if hashlib.sha512(path.read_bytes()).hexdigest() != pin["sha512"]:
        raise ValueError(f"Cached digest mismatch for {key}")
    return path


def build(work, stock, plugins):
    libs = work / "classpath"
    classes = work / "classes"
    libs.mkdir()
    classes.mkdir()
    with zipfile.ZipFile(stock) as bundle:
        for entry in bundle.namelist():
            if re.fullmatch(r"META-INF/(versions|libraries)/[^/]+\.jar", entry):
                with (libs / Path(entry).name).open("xb") as dst:
                    dst.write(bundle.read(entry))
    cp = os.pathsep.join(map(str, [libs / "*", *plugins]))
    subprocess.run(["javac", "-proc:none", "-encoding", "UTF-8", "-cp", cp, "-d", classes,
                    HERE / "PluginProbe.java"], check=True)
    shutil.copyfile(HERE / "plugin.yml", classes / "plugin.yml")
    jar = work / "PillowProbe.jar"
    subprocess.run(["jar", "cf", jar, "-C", classes, "."], check=True)
    return jar


def verify(log, phase):
    errors = re.findall(r"(?im)^.*(?:/(?:ERROR|SEVERE|FATAL)\]|PROBE_FAILED|Exception in thread|generated an exception|Caused by:).*$", log)
    if errors:
        raise ValueError("\n".join(errors[:5]))
    events = re.findall(r"(?m)\[PillowProbe\] PROBE_(\w+) (.+)$", log)
    versions = {}
    for name in CHECKS:
        version, = [v[len(name)+1:] for k, v in events if k == "VERSION" and v.startswith(name + " ")]
        pinned = LOCK[name.lower()]["version"].removeprefix("v").removesuffix("-bukkit")
        if version.split("+")[0] != pinned:
            raise ValueError(f"Unexpected {name} version {version}")
        versions[name] = version
    expected = [("OK", f"{name} {count}") for name, count in CHECKS.items()] + [("COMPLETE", phase)]
    if len(events) != len(CHECKS) + len(expected) or events[len(CHECKS):] != expected:
        raise ValueError(f"Missing, duplicate or out-of-order plugin checks in {phase}: {events}")
    if "Stopping server" not in log or "Saving chunks for level" not in log:
        raise ValueError("Missing shutdown or world save")
    return dict(versions=versions, checks=CHECKS, phase=phase,
                warnings=[s.split("WARN]: ", 1)[-1] for s in log.splitlines() if "/WARN]:" in s])


def verify_and_seed_deps(cache, folder):
    deps_root = cache / "deps"
    manifest_path = deps_root / "manifest.json"
    if not manifest_path.is_file():
        return
    manifest = json.loads(manifest_path.read_text())
    for rel, expected in manifest.items():
        src = deps_root / rel
        if src.is_file() and sha(src) == expected:
            dst = folder / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src, dst)


def run(folder, binary, probe, plugins, eula, profile, *, launch=None, cache=None):
    if launch is None:
        launch = ["-jar", binary, "--nogui"]
    dest = folder / "plugins"
    dest.mkdir(parents=True)
    if cache is not None:
        verify_and_seed_deps(cache, folder)
    for plugin in [probe, *plugins]:
        shutil.copyfile(plugin, dest / plugin.name)
    shutil.copyfile(eula, folder / "eula.txt")
    (folder / "server.properties").write_text(CONFIG)
    (folder / "bukkit.yml").write_text("settings:\n  allow-end: false\n")
    (folder / "spigot.yml").write_text("settings:\n  restart-on-crash: false\n")
    results = {}
    for phase in ("write", "read"):
        report = folder / (phase + ".log")
        record = [f"-XX:StartFlightRecording=filename={phase}.jfr,settings=profile,dumponexit=true"] if profile else []
        env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "TEMP", "TMP", "LANG") if k in os.environ}
        env["HOME"] = str(folder)
        with report.open("x") as stream:
            subprocess.run(["java", *FLAGS, *record, f"-Duser.home={folder}", f"-Dprobe.phase={phase}", *launch],
                           cwd=folder, env=env, stdin=subprocess.DEVNULL,
                           stdout=stream, stderr=subprocess.STDOUT, timeout=180, check=True)
        results[phase] = verify(report.read_text(errors="replace"), phase)
        if profile and not (folder / (phase + ".jfr")).stat().st_size:
            raise ValueError("Missing JFR recording")
        print(folder.name, phase, "passed", flush=True)
    # Generated remapped jars contain timestamps. Compare the original dependencies.
    deps = {str(f.relative_to(folder)): sha(f) for base in (folder / "libraries", dest / "LuckPerms/libs")
            for f in sorted(base.rglob("*.jar")) if not f.name.endswith("-remapped.jar")}
    return dict(binary=sha(binary), phases=results, dependencies=deps)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("stock", "pillow", "cache", "eula", "work"):
        parser.add_argument("--" + option, type=lambda s: Path(s).absolute(), required=True)
    parser.add_argument("--profile", action="store_true")
    parser.add_argument("--fetch-all", action="store_true", help="Also cache the three generator plugins")
    args = parser.parse_args()
    if not re.search(r"(?im)^\s*eula\s*=\s*true\s*$", args.eula.read_text()):
        parser.error("Provide an accepted Minecraft EULA file")
    if sha(args.stock) == sha(args.pillow):
        parser.error("Stock and candidate are identical")
    args.cache.mkdir(parents=True, exist_ok=True)
    args.work.mkdir(parents=True)
    if args.fetch_all:
        generators = args.work / "generators"
        generators.mkdir()
        for key in LOCK:
            jar = artifact(args.cache, key)
            if key in ("chunky", "terraformgenerator", "voidgen"):
                shutil.copyfile(jar, generators / LOCK[key]["url"].split("/")[-1])
    plugins = [artifact(args.cache, name.lower()) for name in CHECKS]
    probe = build(args.work, args.stock, plugins)
    result = dict(lock=sha(HERE / "plugins.lock.json"), source=sha(HERE / "PluginProbe.java"),
                  flags=FLAGS, profiled=args.profile)
    for label in ("stock", "pillow"):
        result[label] = run(args.work / label, getattr(args, label), probe, plugins, args.eula, args.profile, cache=args.cache)
    if result["stock"]["dependencies"] != result["pillow"]["dependencies"]:
        raise ValueError("Different runtime dependencies")
    for phase in ("write", "read"):
        if result["stock"]["phases"][phase]["versions"] != result["pillow"]["phases"][phase]["versions"]:
            raise ValueError("Different plugin versions")
    (args.work / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    print("All seven plugin workloads passed on both builds")


if __name__ == "__main__":
    main()
