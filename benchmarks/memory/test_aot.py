"""Launch and evidence checks for the Linux JDK 25 AOT experiment."""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import aot


class AotTests(unittest.TestCase):
    def test_reject_partial_cache_or_silent_fallback(self):
        text = "instance classes   = 14779, aot-linked =  4279\nMethodTrainingData = 15666 (1503936 bytes)"
        self.assertEqual(aot.training_counts(text), {"linked_classes": 4279, "method_profiles": 15666})
        for bad in ("", text * 2, text.replace("4279", "0"), text.replace("15666", "0")):
            with self.assertRaises(ValueError):
                aot.training_counts(bad)
        for cached in (True, False):
            msg = "Using AOT-linked classes: " + str(cached).lower()
            aot.check_load(msg, cached)
            for bad in ("", msg.replace("true", "false") if cached else msg.replace("false", "true"),
                        msg + "\n[error][aot] invalid archive"):
                with self.assertRaises(ValueError):
                    aot.check_load(bad, cached)

    def test_classpath_follows_bootstrap_order_and_verifies_hashes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            libs = root / "with spaces"
            files = [libs / part for part in ("versions/server.jar", "libraries/z.jar", "libraries/a.jar")]
            for f in files:
                f.parent.mkdir(exist_ok=True, parents=True)
                f.write_text(f.name)
            jar = root / "pillow.jar"
            with zipfile.ZipFile(jar, "w") as z:
                for group, entries in (("versions", files[:1]), ("libraries", files[1:])):
                    z.writestr(f"META-INF/{group}.list", "0 *minecraft-server.jar\n" +
                               "".join(f"{aot.digest(f)} *{f.name}\n" for f in entries))
                z.writestr("META-INF/main-class", "org.bukkit.craftbukkit.Main\n")
            self.assertEqual(aot.direct_launch(jar, libs),
                             ["-cp", os.pathsep.join(map(str, files)), "org.bukkit.craftbukkit.Main", "--nogui"])
            files[1].write_text("stale")
            with self.assertRaises(ValueError):
                aot.direct_launch(jar, libs)

    def test_profile_isolation_and_cache_identity(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            info = dict(common=["java"], launches={"bundled": ["-jar", "pillow.jar"], "classpath": ["-cp", "libs"]},
                        caches={})
            for key in info["launches"]:
                archive = root / (key + ".aot")
                archive.write_text(key)
                info["caches"][key] = dict(sha256=aot.digest(archive))
            for name in aot.PROFILES:
                args = aot.command(info, root, name, False)
                self.assertIn("-Dmax.bg.threads=1", args)
                self.assertEqual("-cp" in args, name.startswith("classpath"))
                self.assertEqual("--add-modules=jdk.incubator.vector" in args, name == "vector")
                self.assertEqual("-XX:AOTMode=on" in args, name.endswith("-aot"))
                self.assertEqual(any(a.startswith("-XX:AOTCache=") for a in args), name.endswith("-aot"))
            archive.write_text("stale")
            with self.assertRaises(ValueError):
                aot.command(info, root, "classpath-aot", True)

    def test_pair_order_and_cpu_allowance(self):
        with patch.object(aot.os, "sched_getaffinity", return_value={1, 3, 9}, create=True), patch.object(aot, "trial") as trial:
            aot.measure(None, None, [3, 9])
            calls = [c.args[2:] for c in trial.call_args_list]
            expected = [(key, many, reverse, [1, 3, 9] if many else [9 if reverse else 3])
                        for many in (True, False) for reverse in (False, True)
                        for key in aot.PROFILES[::(-1 if reverse else 1)]]
            self.assertEqual(calls, expected)
            for bad in ([3, 3], [3, 4]):
                with self.assertRaises(ValueError):
                    aot.measure(None, None, bad)

    def test_prepare_never_replaces_data_or_publishes_unusable_training(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(aot, "train") as train, \
                patch.object(aot.subprocess, "run") as java:
            root = Path(tmp)
            target = root / "server.aot"
            target.write_bytes(b"existing")
            with self.assertRaises(FileExistsError):
                aot.prepare_cache(root / "server.jar", target, None)
            train.assert_not_called()
            self.assertEqual(target.read_bytes(), b"existing")

            def record(folder, name, options, launch):
                self.assertEqual(name, "bundled")
                self.assertNotIn("--add-modules=jdk.incubator.vector", options)
                self.assertEqual(launch[0], "-jar")
                (folder / "bundled.aot").write_bytes(b"verified")
                return {"linked_classes": 1, "method_profiles": 1}

            train.side_effect = record
            target = root / "new cache.aot"
            java.return_value.stderr = ""
            java.return_value.stdout = "Using AOT-linked classes: false"
            with self.assertRaises(ValueError):
                aot.prepare_cache(root / "server.jar", target, None)
            self.assertFalse(target.exists())
            java.return_value.stdout = "Using AOT-linked classes: true"
            with patch("builtins.print"):
                aot.prepare_cache(root / "server.jar", target, None)
            self.assertEqual(target.read_bytes(), b"verified")
            self.assertIn("-XX:AOTMode=on", java.call_args.args[0])
            self.assertFalse(list(root.glob(".pillow-training-*")))


class PublishedAotResults(unittest.TestCase):
    def setUp(self):
        self.results = Path(__file__).resolve().parents[1] / "results"
        self.data = self.read("aot")

    def read(self, name):
        return json.loads((self.results / f"{name}_ryzen_9900x.json").read_text())

    def test_same_world_and_verified_areas(self):
        data = self.data
        self.assertEqual(data["order"], list(aot.PROFILES))
        self.assertEqual(data["warmup_radius_chunks"], 32)
        self.assertEqual(set(data["caches"]), {"bundled", "classpath"})
        for cache in data["caches"].values():
            for key in ("bytes", "linked_classes", "method_profiles", "training_s"):
                self.assertGreater(cache[key], 0)
        for size, radius in (("one", 32), ("many", 64)):
            self.assertEqual(set(data[size]), set(aot.PROFILES))
            for name, result in data[size].items():
                for rev, key in enumerate(("forward", "reverse")):
                    trial = result[key]
                    self.assertEqual(trial["engine"], name)
                    self.assertEqual(trial["seed"], aot.run.SEED)
                    self.assertEqual(trial["threads"], 1 if size == "one" else 16)
                    self.assertEqual(trial["cpus"], [[3], [9]][rev] if size == "one" else list(range(24)))
                    centers = aot.run.pregen_centers(16 * radius, 4, bool(rev))
                    self.assertEqual([w["center"] for w in trial["windows"]], [[c, c] for c in centers])
                    self.assertGreater(trial["stages"]["ready"]["wall_s"], 0)
                    self.assertGreater(trial["stages"]["warmup"]["wall_s"], 0)
                    for i, window in enumerate(trial["windows"], 1):
                        self.assertEqual(window["chunks"], (radius * 2 + 1) ** 2)
                        self.assertGreaterEqual(window["target_sectors"], window["chunks"])
                        self.assertEqual(trial["stages"][f"area{i}"]["wall_s"], window["wall_s"])
                self.assertEqual(result, aot.verify_pair.combine(result["forward"], result["reverse"]))

    def test_pinned_plugin_restart_with_matching_dependencies(self):
        reports = self.read("aot_plugins")
        self.assertEqual(set(reports), {"stock", "bundled", "classpath"})
        for key in ("bundled", "classpath"):
            candidate = reports[key]
            self.assertEqual(candidate["binary"], self.data["jar_sha256"])
            self.assertEqual(candidate["dependencies"], reports["stock"]["dependencies"])
            for phase in ("write", "read"):
                data = candidate["phases"][phase]
                self.assertEqual(data["phase"], phase)
                self.assertEqual(len(data["checks"]), 7)
                for field in ("checks", "versions"):
                    self.assertEqual(data[field], reports["stock"]["phases"][phase][field])

    def test_small_heap_rotation(self):
        samples = self.read("aot_small")
        self.assertEqual(set(samples), {"standard", "bundled-aot", "classpath-aot"})
        for runs in samples.values():
            self.assertEqual(len(runs), 3)
            for trial in runs:
                self.assertEqual(trial["cpus"], [3, 9])
                self.assertEqual(trial["still_loaded"], 0)
                self.assertEqual(set(trial["kib"]), {"idle", "256", "1024", "released"})
                for phase in trial["kib"].values():
                    self.assertEqual(phase["processes"], 1)
                    self.assertEqual(phase["swap"], 0)
                    self.assertGreaterEqual(phase["rss"], phase["pss"])
                    self.assertGreaterEqual(phase["pss"], phase["uss"])
                    self.assertGreater(phase["uss"], 0)
