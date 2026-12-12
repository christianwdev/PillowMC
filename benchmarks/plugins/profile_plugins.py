"""Summarize one recorded seven-plugin run and three recorded generator pairs."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import tempfile

BEHAVIOR = r"^(dev\.pillowmc\.compat|com\.sk89q|me\.clip\.placeholderapi|net\.luckperms|net\.coreprotect|org\.mvplugins|me\.ryanhamshire\.GriefPrevention)\."
GENERATION = r"^(org\.terraform|org\.popcraft|dev\.chunkbench|de\.xtkq\.voidgen|net\.minecraft\.world\.level\.levelgen)\."


def summarize(output):
    samples = int(re.search(r"TOTAL NON-SPIN CPU SAMPLES: (\d+)", output)[1])
    mib = int(re.search(r"ALLOCATIONS \(estimated=(\d+) MB\)", output)[1])
    if not samples or not mib:
        raise ValueError("Empty JFR selection")
    result = {"execution_samples": samples, "estimated_allocation_mib": mib}
    for field, section in [("top_self", "TOP 30 SELF CPU"), ("top_allocation", "TOP 25 ALLOCATIONS")]:
        rows = output.split("--- " + section, 1)[1].splitlines()[1:6]
        if len(rows) != 5 or any("% (" not in row for row in rows):
            raise ValueError("Incomplete profile")
        result[field] = [re.sub(r"\.0x[0-9a-f]+", "", " ".join(row.split())).replace(" MB)", " MiB)") for row in rows]
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("probe", type=Path)
    parser.add_argument("generators", type=Path)
    args = parser.parse_args()
    result = json.loads((args.probe / "result.json").read_text())
    if not result["profiled"]:
        parser.error("Use --profile for the probe and -Jfr for the generator suite")
    data = dict(filters=dict(probe=BEHAVIOR, generation=GENERATION))
    analyzer = Path(__file__).resolve().parents[2] / "scripts/tools/JfrAnalyze.java"
    with tempfile.TemporaryDirectory() as classes:
        subprocess.run(["javac", "-d", classes, analyzer], check=True)
        for side in ("stock", "pillow"):
            runs = data[side] = dict(binary=result[side]["binary"])
            for name in ("write", "read", "voidgen", "terraform", "chunky"):
                probe = name in ("write", "read")
                path = (args.probe / side / (name + ".jfr") if probe else
                        args.generators / f"run_tp_{name}_{side}" / "plugin.jfr")
                out = subprocess.check_output(["java", "-cp", classes, "JfrAnalyze", path,
                                               BEHAVIOR if probe else GENERATION], text=True)
                runs[name] = summarize(out)
    print(json.dumps(data, indent=2))


if __name__ == "__main__":
    main()
