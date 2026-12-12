"""Run on Linux with python3 -m unittest discover -s benchmarks/memory -v."""
import json
import tempfile
import unittest
from pathlib import Path
from statistics import median
from unittest.mock import Mock, patch

import measure
import budget
import c2
import cycles
import generation
import elastic_generation
import regressions
import live_heap
from summarize import PHASES, read_run


class RegressionEvidenceTests(unittest.TestCase):
    def test_wrong_profile_incomplete_run_and_unsettled_view_are_rejected(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "NormalFlight").mkdir()
            trace = root / "NormalFlight" / "flight.jsonl"
            state = dict(phase="settle", missing=0, extra=0, loaded=42, received=52, forgotten=10)
            trace.write_text(json.dumps(state))
            report = dict(plan=["NormalFlight"], sha256="a", stock={"sha256": "b"},
                          results=[dict(name=name, status="passed") for name in ("Compile", "NormalFlight")])
            path = root / "report.json"
            path.write_text(json.dumps(report))
            output = trace.with_name("output.log")
            output.write_text("Saving worlds\n")
            proof = trace.with_name("Pregen.log")
            marker = "Verified 42 FULL chunks after flight\n"
            for bad in ("", marker * 2, marker.replace("42", "41")):
                proof.write_text(bad)
                with self.assertRaisesRegex(ValueError, "saved view"):
                    regressions.batch(root, None)
            proof.write_text(marker)
            output.write_text("Exception: java.lang.OutOfMemoryError thrown from the UncaughtExceptionHandler")
            with self.assertRaisesRegex(ValueError, "Heap exhausted"):
                regressions.batch(root, None)
            output.write_text("Saving worlds\n")
            self.assertEqual(regressions.batch(root, None)["flight"]["NormalFlight"], state | dict(saved=42))
            trace.unlink()
            with self.assertRaisesRegex(ValueError, "traces"):
                regressions.batch(root, None)
            trace.write_text(json.dumps(state))
            with self.assertRaisesRegex(ValueError, "profile"):
                regressions.batch(root, {"name": "small-linux"})
            for changes in (dict(phase="back"), dict(missing=1), dict(extra=1), dict(loaded=41)):
                trace.write_text(json.dumps(state | changes))
                with self.assertRaisesRegex(ValueError, "Unsettled"):
                    regressions.batch(root, None)
            for bad in ([report["results"][0]], [report["results"][0], dict(name="NormalFlight", status="skipped")]):
                path.write_text(json.dumps(report | dict(results=bad)))
                with self.assertRaisesRegex(ValueError, "Incomplete"):
                    regressions.batch(root, None)


class CompilerTests(unittest.TestCase):
    def test_launch_pairs_keep_the_same_jar_and_heap_limits(self):
        for mode, arenas, expected in (("small", "2", budget.flags()),
                                       ("standard", "4", measure.JAVA + ["-Xlog:gc:file=gc.log"])):
            profiles, env, path = c2.settings(mode)
            self.assertEqual(profiles["control"], ("pillow", expected))
            self.assertEqual(profiles["c2"], ("pillow", budget.flags(path)))
            self.assertEqual(env, {"MALLOC_ARENA_MAX": arenas})
            self.assertIn("-XX:-TieredCompilation", profiles["c2"][1])
            self.assertNotIn("-XX:-TieredCompilation", expected)
            self.assertEqual([x for x in expected if x.startswith("-Xm")],
                             [x for x in profiles["c2"][1] if x.startswith("-Xm")])
        self.assertEqual([k for _, k in c2.plan("small", "x")],
                         ["pillow", "calcite", "calcite", "pillow", "pillow", "calcite"])
        self.assertEqual([k for _, k in c2.plan("standard", "x")], ["pillow"] * 3)
        profiles, env, _ = c2.settings("small", "tiered")
        c2_profiles, c2_env, _ = c2.settings("small")
        self.assertEqual(profiles["control"], c2_profiles["control"])
        self.assertEqual(env, c2_env)
        self.assertEqual(profiles["tiered"][1],
                         [flag for flag in c2_profiles["c2"][1] if flag != "-XX:-TieredCompilation"])
        self.assertEqual([k for _, k in c2.plan("small", "x", "tiered")], ["pillow"] * 3)

    def test_generation_rejects_different_workload_or_environment(self):
        profiles, _, _ = c2.settings("small")
        raw = dict(sha256="test", java=profiles["c2"][1], threads=2, mode="pillow-pregen-disk",
                   engine="c2", cpus=[2, 4], arenas="2", warmup_radius=6)
        with (tempfile.TemporaryDirectory() as tmp, patch.object(generation, "digest", return_value="test"),
              patch.object(generation.verify_pair, "read_pass", return_value=dict(seed=str(measure.SEED))) as check):
            folder = Path(tmp) / "trial"

            def read(**overrides):
                folder.with_suffix(".log").write_text("BENCH_JSON:" + json.dumps(raw | overrides))
                return generation.read_trial(folder, "c2", False, 8, "stock", profiles, threads=2,
                                             warmup=6, arenas="2", cpus=[2, 4])

            for change in (dict(cpus=[2, 3]), dict(arenas=None), dict(threads=16), dict(warmup_radius=16),
                           dict(java=profiles["control"][1])):
                with self.subTest(change=change), self.assertRaises(ValueError):
                    read(**change)
            check.assert_not_called()
            read()
            check.assert_called_once_with(folder, 8, False, "stock")


class BudgetTests(unittest.TestCase):
    def test_small_cycles_match_the_budget_profile_without_a_second_gc_log(self):
        profiles = cycles.small_profiles()
        self.assertEqual(set(profiles), {"pillow", "spigot"})
        for name, (jar, command) in profiles.items():
            self.assertEqual(name, jar)
            self.assertEqual(command + ["-Xlog:gc:file=gc.log"], budget.flags())

    def test_rotated_fresh_starts(self):
        trials = list(budget.plan("small"))
        self.assertEqual(len(set(folder for folder, _ in trials)), 9)
        for i in range(3):
            self.assertEqual({name for _, name in trials[i::3]}, set(budget.ENGINES))
            self.assertEqual({name for _, name in trials[3*i:3*i+3]}, set(budget.ENGINES))

    def test_pause_log_rejects_partial_and_wrong_collectors(self):
        log = "Using G1\nGC(0) Pause Young 93M->20M(128M) 2.125ms\nGC(1) Pause Full 28.281ms\n"
        self.assertEqual(budget.pauses(log), dict(count=2, total_ms=30.406, longest_ms=28.281, full=1))
        for text in ("Using G1", log.replace("G1", "Serial"), log.rstrip()[:-1]):
            with self.assertRaises(ValueError):
                budget.pauses(text)

    def test_elastic_generation_uses_one_binary_and_distinct_launch_settings(self):
        standard, elastic = (elastic_generation.PROFILES[p] for p in ("standard", "elastic"))
        self.assertEqual(standard, ("pillow", measure.JAVA + ["-Xlog:gc:file=gc.log"]))
        self.assertEqual(elastic, ("pillow", budget.flags(budget.ELASTIC)))
        with patch.dict(budget.os.environ, {"MALLOC_ARENA_MAX": "2"}):
            with self.assertRaisesRegex(ValueError, "inherited"):
                elastic_generation.measure("unused", "stock", 24)

    def test_budget_is_same_for_every_launch(self):
        java = budget.flags()
        self.assertEqual([x for x in java if x.startswith("-Xmx")], ["-Xmx512M"])
        self.assertEqual([x for x in java if x.startswith("-Xms")], ["-Xms96M"])
        self.assertIn("-XX:+UseG1GC", java)
        self.assertNotIn("-XX:NativeMemoryTracking=summary", java)
        with tempfile.TemporaryDirectory() as temp, patch.object(budget, "Session") as session:
            server = session.return_value
            server.result = {"still_loaded": 1}
            for name in budget.ENGINES:
                with self.assertRaisesRegex(RuntimeError, "Unreleased"):
                    budget.trial(Path(temp), name)
                self.assertEqual(session.call_args.kwargs["java"], java)
            self.assertEqual(server.finish.call_count, 3)

    def test_elastic_keeps_the_4g_ceiling_and_limits_native_arenas_for_all_engines(self):
        java = budget.flags(budget.ELASTIC)
        self.assertEqual([x for x in java if x.startswith("-Xmx")], ["-Xmx4G"])
        self.assertEqual([x for x in java if x.startswith("-Xms")], ["-Xms96M"])
        self.assertIn("-XX:G1HeapRegionSize=1M", java)
        self.assertNotIn("-XX:NativeMemoryTracking=summary", java)
        with tempfile.TemporaryDirectory() as temp, patch.object(budget, "Session") as session:
            server = session.return_value
            server.result = {"still_loaded": 0}
            with patch.dict(budget.os.environ, {"GLIBC_TUNABLES": "glibc.malloc.arena_max=8"}):
                with self.assertRaisesRegex(ValueError, "competing"):
                    budget.trial(Path(temp), "pillow", budget.ELASTIC)
                session.assert_not_called()
            for name in budget.ENGINES:
                budget.trial(Path(temp), name, budget.ELASTIC)
                self.assertEqual(session.call_args.kwargs["java"], java)
                self.assertEqual(session.call_args.kwargs["environment"], {"MALLOC_ARENA_MAX": "4"})

    NATIVE = """Total: reserved=512KB, committed=235KB
-     Java Heap (reserved=256KB, committed=128KB)
-     Metaspace (reserved=96KB, committed=40KB)
        (mmap: reserved=96KB, committed=40KB, at peak)
-            GC (reserved=80KB, committed=30KB)
-          Code (reserved=40KB, committed=20KB)
-         Class (reserved=40KB, committed=17KB)
"""

    def test_native_summary_rejects_mixed_or_missing_categories_and_impossible_values(self):
        expected = {"Java Heap":128, "Metaspace":40, "GC":30, "Code":20, "Class":17}
        self.assertEqual(budget.native_committed(self.NATIVE), expected)
        for bad in (self.NATIVE * 2, self.NATIVE.split("Class")[0], self.NATIVE.replace("128KB", "257KB"),
                    self.NATIVE.replace("235KB", "135KB"), "Native memory tracking is not enabled"):
            with self.assertRaises(ValueError):
                budget.native_committed(bad)

    def test_live_summary_requires_matching_scan_and_release(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            command = measure.JAVA + ["-XX:NativeMemoryTracking=summary", "-Xlog:gc:file=gc.log",
                                      "-jar", "pillow.jar", "--nogui"]
            result = dict(command=command, seed=measure.SEED, sha256="jar", engine="pillow", cpus=[0], phases={})
            for phase in ("idle", "loaded", "released"):
                n = 25000 if phase == "loaded" else 0
                text = (f"1: {n} 1234 net.minecraft.world.level.chunk.LevelChunkSection\n"
                        "2: 500 1000 net.minecraft.world.level.chunk.PalettedContainer$PackedRows\n"
                        f"Total {n+500} 2234\n")
                (folder / (phase + "-histo")).write_text(text)
                (folder / (phase + "-native")).write_text(self.NATIVE)
                result["phases"][phase] = live_heap.histogram(text)
            def check():
                (folder / "result.json").write_text(json.dumps(result))
                return budget.live_run(folder, "pillow", "jar")
            self.assertEqual(check()["phases"]["loaded"]["row_dictionaries"], 500)
            self.assertEqual(check()["phases"]["loaded"]["committed_kib"]["GC"], 30)
            for key, value in [("engine", "vanilla"), ("command", ["java"]), ("sha256", "wrong")]:
                with patch.dict(result, {key:value}), self.assertRaises(ValueError):
                    check()
            with patch.dict(result["phases"]["idle"], {"live_bytes":999}), self.assertRaises(ValueError):
                check()
            (folder / "released-histo").write_text((folder / "loaded-histo").read_text())
            result["phases"]["released"] = result["phases"]["loaded"]
            with self.assertRaisesRegex(ValueError, "retained"):
                check()


class CensusTests(unittest.TestCase):
    def test_cycle_census_guards_both_edges(self):
        for expected, readings in [(1024, [1023]), (1024, [1024, 1023]), (0, [0, 1])]:
            server = Mock()
            server.census.side_effect = readings
            with self.subTest(expected=expected, readings=readings), self.assertRaises(RuntimeError):
                cycles.check_phase(server, "trial", expected)

    def test_live_heap_requires_complete_histogram(self):
        rows = " 1:   54  1296  net.minecraft.world.level.chunk.PalettedContainer\n 2: 2 96 [B (java.base)\n"
        result = live_heap.histogram(rows + "Total 56 1392\n")
        self.assertEqual(result["containers"], 54)
        self.assertEqual(result["live_bytes"], 1392)
        for total in ("", "Total 57 1392", "Total 56 1500"):
            with self.subTest(total=total), self.assertRaises(ValueError):
                live_heap.histogram(rows + total)

    def test_live_heap_pairs_use_fresh_directories_and_alternate(self):
        with patch.object(live_heap, "profile") as profile, patch("builtins.print"):
            live_heap.compare("fixture")
        self.assertEqual([c.args[1] for c in profile.call_args_list],
                         ["spigot", "pillow", "pillow", "spigot", "spigot", "pillow"])
        self.assertEqual(len({c.args[0] for c in profile.call_args_list}), 6)

    def test_cooldown_checks_the_final_census(self):
        with (patch.object(live_heap, "Session") as session, patch.object(live_heap, "capture") as capture,
              patch.object(live_heap.time, "sleep"), tempfile.TemporaryDirectory() as tmp):
            server = session.return_value
            server.census.side_effect = [1024, 0, 1]
            with self.assertRaisesRegex(RuntimeError, "reloaded during cooldown"):
                live_heap.profile(Path(tmp), "pillow", cooldown=True)
            self.assertEqual([call.args[1] for call in capture.call_args_list], ["idle", "loaded", "released", "late"])
            server.finish.assert_called_once()

    def test_target_tiles(self):
        coords = measure.positions(measure.TILES)
        self.assertEqual(len(coords), 1024)
        self.assertEqual(set(coords), {(x, z) for x in range(1024, 1056) for z in range(1024, 1056)})

    def test_census_requires_an_answer_for_each_target(self):
        session = object.__new__(measure.Session)
        session.commands = Mock(return_value=["Test passed", "Test failed"])
        self.assertEqual(session.census([(1, 2), (-1, -2)]), 1)
        session.commands.assert_called_once_with(["execute if loaded 16 80 32", "execute if loaded -16 80 -32"])
        with self.assertRaisesRegex(RuntimeError, "Incomplete census"):
            session.census([(0, 0)])

    def test_launcher_and_worker_are_summed(self):
        with (patch.object(measure, "members", return_value=[1, 2]),
              patch.object(measure, "footprint", side_effect=[dict(pss=9), dict(pss=310)])):
            self.assertEqual(measure.sample(1), dict(processes=2, pss=319))


class MeasurementTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.folder = Path(directory.name)
        (self.folder / "rss.csv").write_text("monotonic_s,processes,rss_kib\n" +
                                            "".join(f"{i/10},2,600\n" for i in range(120)))
        self.result = dict(engine="calcite", command=["/assets/calcite"], seed=measure.SEED, sha256="abc",
                           cpus=[0, 1], still_loaded=0, phases={})
        for phase in PHASES:
            samples = [dict(pss=500+i, rss=600+i, uss=490, processes=2, swap=0) for i in range(9)]
            self.result["phases"][phase] = dict(samples_kib=samples)

    def read(self):
        (self.folder / "result.json").write_text(json.dumps(self.result))
        return read_run(self.folder, "calcite", "abc")

    def test_median_and_peak_include_precise_readings(self):
        data = self.read()
        self.assertEqual(data["peak_rss_kib"], 608)
        self.assertEqual(data["phases_kib"]["1024"]["pss"], 504)
        with (self.folder / "rss.csv").open("a") as out:
            out.write("12.0,2,710\n")
        self.assertEqual(self.read()["peak_rss_kib"], 710)

    def test_mismatched_runs(self):
        for key, value in dict(seed=0, sha256="wrong", command=["java"], still_loaded=1, startup_s=-1).items():
            with self.subTest(key=key), patch.dict(self.result, {key: value}), self.assertRaises(ValueError):
                self.read()

    def test_incomplete_or_invalid_readings(self):
        samples = self.result["phases"]["released"]["samples_kib"]
        for key, value in dict(swap=1, processes=1, pss=0, rss=1, uss=999).items():
            with self.subTest(key=key), patch.dict(samples[1], {key: value}), self.assertRaises(ValueError):
                self.read()
        samples.pop()
        with self.assertRaises(ValueError):
            self.read()

    def test_missing_peak_monitor(self):
        (self.folder / "rss.csv").write_text("monotonic_s,processes,rss_kib\n")
        with self.assertRaises(ValueError):
            self.read()


class CycleTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.prefix = str(Path(directory.name) / "run")
        self.files = {}
        for profile, (name, java) in cycles.PROFILES.items():
            path = Path(f"{self.prefix}-1-{profile}")
            path.mkdir()
            self.files[profile] = path / "result.json"
            phases = {}
            for label, value in zip(("idle", "loaded1", "released1", "settled"), (200, 500, 400, 300)):
                phases[label] = dict(samples_kib=[dict(uss=100, pss=value+i, rss=800, processes=1, swap=0)
                                                  for i in range(9)])
            data = dict(profile=profile, engine=name, seed=measure.SEED, sha256=name, cpus=[0, 1], cycles=1,
                        command=java + ["-Xlog:gc:file=gc.log", "-jar", name+".jar", "--nogui"],
                        phases=phases, gc_pauses_ms=[2, 8, 3])
            self.files[profile].write_text(json.dumps(data))

    def test_uses_phase_medians_and_all_gc_pauses(self):
        result = cycles.aggregate(self.prefix, 1, 1)
        self.assertEqual(len(result["runs"]), 3)
        for run in result["runs"]:
            self.assertEqual(run["loaded_kib"], 504)
            self.assertEqual(run["pss_kib"]["settled"], 304)
            self.assertEqual((run["gc_total_ms"], run["gc_max_ms"]), (13, 8))

    def test_mixed_artifacts_cannot_be_compared(self):
        path = self.files["lean"]
        original = json.loads(path.read_text())
        for key, value in dict(cpus=[0], sha256="wrong", command=["java","-version"], seed=1,
                               phases={}, gc_pauses_ms=[], cycles=2).items():
            with self.subTest(key=key), self.assertRaises(ValueError):
                path.write_text(json.dumps(original | {key: value}))
                cycles.aggregate(self.prefix, 1, 1)

    def test_missing_swapped_or_impossible_readings(self):
        samples = json.loads(self.files["before"].read_text())["phases"]["loaded1"]["samples_kib"]
        for change in (dict(processes=2), dict(swap=1), dict(uss=700), dict(rss=100)):
            with patch.dict(samples[0], change), self.assertRaises(ValueError):
                cycles.median_pss(samples, "loaded1")
        with self.assertRaises(ValueError):
            cycles.median_pss(samples[:-1], "loaded1")


class GenerationTests(unittest.TestCase):
    def test_trimming_changes_only_the_base_profile_requested(self):
        for builds_only, base in [(True, measure.JAVA), (False, cycles.LEAN)]:
            profiles = {}
            key = cycles.append_trim(profiles, builds_only)
            self.assertEqual(profiles, {key: ("after", base + ["-XX:TrimNativeHeapInterval=5000"])})

    def test_verifier_requires_the_right_profile_and_binary(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "speed-lean-forward"
            log = Path(str(folder) + ".log")
            trial = dict(sha256="abc", java=cycles.LEAN, threads=16, mode="pillow-pregen-disk", engine="lean")

            def read(**changes):
                log.write_text("BENCH_JSON:" + json.dumps(trial | changes))
                return generation.read_trial(folder, "lean", False, 24, "stock")

            with (patch.object(generation, "digest", return_value="abc"),
                  patch.object(generation.verify_pair, "read_pass", return_value=dict(seed=str(measure.SEED))) as check):
                for changes in (dict(engine="before"), dict(threads=1), dict(sha256="old"),
                                dict(java=measure.JAVA), dict(mode="other")):
                    with self.subTest(changes=changes), self.assertRaises(ValueError):
                        read(**changes)
                check.assert_not_called()
                read()
                check.assert_called_once_with(folder, 24, False, "stock")
                check.return_value = dict(seed="0")
                with self.assertRaises(ValueError):
                    read()


class PublishedResultsTests(unittest.TestCase):
    def test_elastic_generation_uses_the_measured_server_and_counts_every_window(self):
        root = Path(__file__).resolve().parents[1] / "results"
        data = json.loads((root / "elastic_generation_ryzen_9900x.json").read_text())
        process = json.loads((root / "elastic_ryzen_9900x.json").read_text())
        self.assertEqual(data["pillow_sha256"], process["builds"]["pillow"]["sha256"])
        self.assertEqual(data["elastic_profile_sha256"], measure.digest(budget.ELASTIC))
        self.assertEqual(data["elastic_profile_sha256"], process["profile_sha256"])
        self.assertEqual(data["cpus"], process["cpus"])
        self.assertEqual((data["radius_chunks"], data["warmup_radius_chunks"]), (24, 16))
        self.assertEqual(set(data["profiles"]), set(elastic_generation.PROFILES))
        self.check_windows(data, elastic_generation.PROFILES, "elastic", budget.ARENAS, 24, 16)

    def test_compiler_trials_use_the_same_workload_and_server(self):
        root = Path(__file__).resolve().parents[1] / "results"
        for mode, variant in (("standard", "c2"), ("small", "c2"), ("small", "tiered")):
            threads, radius, warmup = (16, 24, 16) if mode == "standard" else (2, 8, 6)
            profiles, env, profile = c2.settings(mode, variant)
            data = json.loads((root / f"{variant}_{mode}_generation_ryzen_9900x.json").read_text())
            process = json.loads((root / f"{variant}_{mode}_ryzen_9900x.json").read_text())
            self.assertEqual(data["pillow_sha256"], process["builds"]["pillow"]["sha256"])
            self.assertEqual(process["seed"], str(measure.SEED))
            self.assertEqual(data["profile_sha256"], measure.digest(profile))
            self.assertEqual(data["profile_sha256"], process["profile_sha256"])
            self.assertEqual(data["cpus"], process["cpus"])
            self.assertEqual((data["radius_chunks"], data["warmup_radius_chunks"]), (radius, warmup))
            self.check_windows(data, profiles, variant, env, radius, threads)

    def check_windows(self, data, profiles, candidate, env, radius, threads):
        self.assertEqual(set(data["profiles"]), set(profiles))
        for key, run in data["profiles"].items():
            self.assertEqual(run["java"], profiles[key][1])
            self.assertEqual(run["environment"], env if key == candidate else {})
            for direction in ("forward", "reverse"):
                trial = run[direction]
                self.assertEqual(trial["seed"], str(measure.SEED))
                self.assertEqual(trial["threads"], threads)
                self.assertEqual(trial["engine"], key)
                self.assertEqual(trial["mode"], "pillow-pregen-disk")
                self.assertGreater(trial["peak_rss_mb"], 0)
                self.assertGreaterEqual(trial["gc"]["total_ms"], trial["gc"]["longest_ms"])
                centers = generation.run.pregen_centers(radius * 16, 4, direction == "reverse")
                self.assertEqual([w["center"] for w in trial["windows"]], [[c, c] for c in centers])
                for window in trial["windows"]:
                    self.assertEqual(window["chunks"], (2 * radius + 1) ** 2)
                    self.assertGreaterEqual(window["target_sectors"], window["chunks"])
                    self.assertGreater(window["wall_s"], 0)
            recomputed = generation.verify_pair.combine(run["forward"], run["reverse"])
            for phase in ("first", "sustained", "all"):
                self.assertEqual(run[phase], recomputed[phase])

    def test_snapshot_comparison(self):
        path = Path(__file__).resolve().parents[1] / "results" / "memory_snapshots_ryzen_9900x.json"
        data = json.loads(path.read_text())
        churn = data["cycles"]
        self.assertEqual((churn["rounds"], churn["cycles"], len(churn["runs"])), (3, 3, 9))
        self.assertEqual(len(set(churn["builds"].values())), 2)
        self.assertEqual(len(data["generation"]), 2)
        for profile in ("before", "after", "native"):
            name, flags = churn["profiles"][profile]
            self.assertEqual(flags, cycles.NATIVE[1] if profile == "native" else measure.JAVA)
            heap = data["heap"]["after" if profile == "native" else profile]
            self.assertEqual(heap["sha256"], churn["builds"][name])
            self.assertEqual(heap["seed"], measure.SEED)
            self.assertEqual(heap["cpus"], churn["cpus"])
            self.assertEqual(heap["phases"]["released"]["sections"], 0)
            self.assertGreater(heap["phases"]["loaded"]["sections"], 0)
            rows = [r for r in churn["runs"] if r["profile"] == profile]
            self.assertEqual([r["round"] for r in rows], [1, 2, 3])
            for row in rows:
                self.assertEqual(row["loaded_kib"], median(row["pss_kib"][f"loaded{i}"] for i in (1, 2, 3)))
            if profile == "native":
                runs = [(24, data["native_generation"])]
            else:
                runs = [(24, pair[profile]) for pair in data["generation"]]
                runs.append((48, data["large_generation"][profile]))
            for radius, run in runs:
                self.assertEqual((run["sha256"], run["java"]), (heap["sha256"], flags))
                for direction in ("forward", "reverse"):
                    trial = run[direction]
                    self.assertEqual((trial["engine"], trial["seed"], trial["threads"]), (profile, str(measure.SEED), 16))
                    centers = generation.run.pregen_centers(radius * 16, 4, direction == "reverse")
                    self.assertEqual([w["center"] for w in trial["windows"]], [[c, c] for c in centers])
                    for window in trial["windows"]:
                        self.assertEqual(window["chunks"], (radius * 2 + 1)**2)
                        self.assertGreaterEqual(window["target_sectors"], window["chunks"])
                recomputed = generation.verify_pair.combine(run["forward"], run["reverse"])
                for key in ("first", "sustained", "all"):
                    self.assertEqual(run[key], recomputed[key])
        for key in ("sections", "containers"):
            self.assertEqual(data["heap"]["before"]["phases"]["loaded"][key],
                             data["heap"]["after"]["phases"]["loaded"][key])
        samples = data["allocation"]
        self.assertEqual(set(samples), {"before-copy", "after-copy", "after-take"})
        for sample in samples.values():
            self.assertEqual(sample["sections"], 1024 * 24)
            self.assertGreater(sample["four_bit"], 0)
            self.assertEqual(sample["four_bit"], samples["before-copy"]["four_bit"])
            self.assertEqual(len(sample["bytes"]), 9)
            self.assertGreater(min(sample["bytes"]), 0)

    def test_comparable_builds_workloads_and_flags(self):
        results = Path(__file__).resolve().parents[1] / "results"
        churn, heap, speed = [json.loads((results / f"memory_{name}_ryzen_9900x.json").read_text())
                              for name in ("cycles", "heap", "generation")]
        self.assertNotEqual(churn["builds"]["before"], churn["builds"]["after"])
        for name in ("before", "after"):
            self.assertEqual(heap[name]["sha256"], churn["builds"][name])
            self.assertEqual(heap[name]["seed"], measure.SEED)
            self.assertEqual(heap[name]["phases"]["released"]["sections"], 0)
        for key in ("sections", "containers"):
            self.assertGreater(heap["before"]["phases"]["loaded"][key], 0)
            self.assertEqual(heap["before"]["phases"]["loaded"][key], heap["after"]["phases"]["loaded"][key])
        profiles = cycles.PROFILES | {"trim": cycles.TRIM}
        self.assertEqual(set(churn["profiles"]), set(profiles))
        self.assertEqual(set(speed), set(profiles))
        for profile, (name, java) in profiles.items():
            self.assertEqual(churn["profiles"][profile], [name, java])
            self.assertEqual(speed[profile]["sha256"], churn["builds"][name])
            self.assertEqual(speed[profile]["java"], java)
            rows = [row for row in churn["runs"] if row["profile"] == profile]
            self.assertEqual([row["round"] for row in rows], list(range(1, 1 + churn["rounds"])))
            for row in rows:
                samples = row["pss_kib"]
                self.assertEqual(len(samples), 2 + 2 * churn["cycles"])
                self.assertEqual(row["loaded_kib"], median(samples[f"loaded{i+1}"] for i in range(churn["cycles"])))
            for direction in ("forward", "reverse"):
                trial = speed[profile][direction]
                self.assertEqual(trial["seed"], str(measure.SEED))
                self.assertEqual([w["center"] for w in trial["windows"]],
                                 [w["center"] for w in speed["before"][direction]["windows"]])
                for window in trial["windows"]:
                    self.assertEqual(window["chunks"], 49**2)
                    self.assertGreaterEqual(window["target_sectors"], window["chunks"])
            self.assertEqual(speed[profile]["all"]["chunks"], 8 * 49**2)
