import argparse
import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import deep_soak_driver as drv


class DeepSoakRepeatTests(unittest.TestCase):
    def test_resolve_multi_version_targets_selects_jdk21_for_12111(self):
        with tempfile.TemporaryDirectory() as td:
            jars = Path(td) / "jars"
            jars.mkdir()
            for v in ("26.4", "26.3", "1.21.11"):
                (jars / f"pillow-{v}.jar").write_bytes(b"jar")
                (jars / f"stock-{v}.jar").write_bytes(b"stock")
            args = argparse.Namespace(
                version=None,
                versions="26.4,26.3,1.21.11",
                pillow_jar=None,
                stock_jar=None,
                jars_dir=str(jars),
                stock_jars_dir=str(jars),
                jdk=None,
                jdk25="/opt/jdk25",
                jdk21="/opt/jdk21",
            )
            targets = drv.resolve_run_targets(args)
            self.assertEqual([t["version"] for t in targets], ["26.4", "26.3", "1.21.11"])
            self.assertEqual(targets[0]["jdk"], "/opt/jdk25")
            self.assertEqual(targets[2]["jdk"], "/opt/jdk21")
            self.assertTrue(targets[0]["stock_jar"].endswith("stock-26.4.jar"))

    def test_repeat_cycles_and_prunes_passed_worlds_while_preserving_failed(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            jars = root / "jars"
            jars.mkdir()
            for v in ("26.4", "26.3"):
                (jars / f"pillow-{v}.jar").write_bytes(b"jar")
            work = root / "work"

            calls = []

            def fake_run(base_args, target, run_dir: Path):
                run_dir.mkdir(parents=True, exist_ok=True)
                (run_dir / "soak-server" / "world").mkdir(parents=True, exist_ok=True)
                (run_dir / "soak-server" / "world" / "level.dat").write_bytes(b"data")
                calls.append((target["version"], run_dir.name))
                ok = len(calls) != 3  # fail on cycle 2, 26.4
                rep = {
                    "version": target["version"],
                    "overall_ok": ok,
                    "started_utc": "2026-12-16T00:00:00Z",
                    "finished_utc": "2026-12-16T00:01:00Z",
                    "soak": {"memory": {"rss_slope_mib_per_min": 0.0}, "gc": {"p95_ms": 5.0, "max_ms": 12.0}},
                }
                (run_dir / "deep-soak-report.json").write_text(json.dumps(rep), encoding="utf-8")
                return rep

            argv = [
                "deep_soak_driver.py",
                "--versions", "26.4,26.3",
                "--jars-dir", str(jars),
                "--jdk25", "/opt/jdk25",
                "--repeat", "3",
                "--cooldown-sec", "0",
                "--work-dir", str(work),
                "--plugin-src", "scripts/soak/DeepSoakPlugin.java",
                "--scanner-src", "scripts/release/java/RegionIntegrityScanner.java",
            ]
            with mock.patch("sys.argv", argv), mock.patch.object(drv, "execute_single_run", side_effect=fake_run):
                rc = drv.main()

            self.assertEqual(rc, 1)
            self.assertEqual(calls, [("26.4", "cycle-001-26.4"), ("26.3", "cycle-001-26.3"), ("26.4", "cycle-002-26.4")])
            # Passed cycle worlds pruned; failed cycle world preserved!
            self.assertFalse((work / "cycle-001-26.4" / "soak-server" / "world").exists())
            self.assertTrue((work / "cycle-001-26.4" / "deep-soak-report.json").is_file())
            self.assertTrue((work / "cycle-002-26.4" / "soak-server" / "world" / "level.dat").is_file())
            summary = json.loads((work / "deep-soak-repeat-summary.json").read_text(encoding="utf-8"))
            self.assertEqual(summary["cycles_completed"], 1)
            self.assertEqual(summary["runs_passed"], 2)
            self.assertEqual(summary["runs_failed"], 1)
            self.assertTrue(summary["stopped_early"])


if __name__ == "__main__":
    unittest.main()
