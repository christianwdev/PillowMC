"""Export the matching full suite and small-profile server recheck without local paths."""
import argparse
import json
import re
from pathlib import Path

from budget import ARGS
from measure import digest


def batch(folder, profile):
    report = json.loads((folder / "report.json").read_text())
    if report.get("serverProfile") != profile:
        raise ValueError("Unexpected server profile")
    results = report["results"]
    if ([r["name"] for r in results] != ["Compile", *report["plan"]]
            or any(r["status"] != "passed" for r in results)):
        raise ValueError("Incomplete or failed regression run")
    flights = {}
    for path in sorted(folder.glob("*/flight.jsonl")):
        name = path.parent.name
        final = json.loads(path.read_text().splitlines()[-1])
        if (name not in report["plan"] or final["phase"] != "settle" or final["missing"] or final["extra"]
                or not 0 < final["loaded"] == final["received"] - final["forgotten"]):
            raise ValueError("Unsettled flight")
        # Earlier runners could accept a zero exit code after a failed shutdown.
        log = path.with_name("output.log").read_text(errors="replace")
        if re.search(r"\bOutOfMemoryError\b", log):
            raise ValueError(f"Heap exhausted during {name}")
        proof = path.with_name("Pregen.log")
        saved = re.findall(r"Verified (\d+) FULL chunks after flight$", proof.read_text(), re.MULTILINE) if proof.exists() else []
        if saved != [str(final["loaded"])]:
            raise ValueError(f"Missing or inconsistent saved view for {name}")
        flights[name] = dict(final, saved=int(saved[0]))
    routes = {"NormalFlight", "SlowClient", "FastFlight", "CompressedFlight", "NativeFlight"}
    if flights.keys() != routes.intersection(report["plan"]):
        raise ValueError("Flight traces do not match the test plan")
    return dict(pillow=report["sha256"], spigot=report["stock"]["sha256"], results=results, flight=flights)


def collect(suite, recheck):
    sha = digest(ARGS)
    full = batch(suite, None)
    small = batch(recheck, {"name": "small-linux", "sha256": sha})
    if any(full[name] != small[name] for name in ("pillow", "spigot")):
        raise ValueError("Recheck uses different binaries")
    return dict(suite=full, recheck=small, profile_sha256=sha,
                note="The recheck used the small Linux profile for server processes. Standalone Java verifiers use their own heap limits.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("suite", type=Path)
    parser.add_argument("recheck", type=Path)
    args = parser.parse_args()
    print(json.dumps(collect(args.suite, args.recheck), indent=2))
