"""Run with python3 -m unittest discover -s benchmarks/docker on Linux."""
import io
import json
import os
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import Mock, patch

import run
import verify_pair


class PregenTests(unittest.TestCase):
    def test_vector_label_matches_the_java_command(self):
        for flags in ([], ["--no-vector"], ["--no-avx2"]):
            with (self.subTest(flags=flags), tempfile.TemporaryDirectory() as tmp,
                  patch.object(run, "run_pregen_process", return_value={}) as process,
                  redirect_stdout(io.StringIO()) as output):
                jar = Path(tmp) / "pillow.jar"
                jar.touch()
                argv = ["run.py", "--target", "pillow-pregen", "--pillow-jar", str(jar),
                        "--pregen-dir", str(Path(tmp) / "world"), *flags]
                with patch("sys.argv", argv):
                    run.main()
                report = json.loads(output.getvalue().removeprefix("BENCH_JSON:"))
                self.assertEqual(report["engine"], "pillowmc-pregen-default" if flags else "pillowmc-pregen-vector")
                self.assertEqual("--add-modules=jdk.incubator.vector" in process.call_args.args[0], not flags)

    def test_chunky_uses_requested_workers_and_fresh_world(self):
        with (tempfile.TemporaryDirectory() as tmp,
              patch.object(run, "run_pregen_process", return_value={}) as process):
            assets = Path(tmp)
            for jar in ("chunky-paper", "chunky-fabric", "fabric-api", "c2me", "vanilla"):
                (assets / f"{jar}.jar").touch()
            for engine, config, setting in (("paper", "paper-global.yml", "worker-threads: 16"),
                                             ("c2me", "c2me.toml", "globalExecutorParallelism = 16")):
                root = assets / engine
                args = engine, tmp, str(root), run.SEED, 16, 6, True, 512, 1024, [1_000_000]
                run.run_chunky_pregen(*args)
                self.assertIn(setting, (root / "config" / config).read_text())
                self.assertIn("sync-chunk-writes=false", (root / "server.properties").read_text().splitlines())
                self.assertTrue(process.call_args.kwargs["chunky"])
                self.assertTrue(process.call_args.kwargs["snapshot"])
                with self.assertRaises(FileExistsError):
                    run.run_chunky_pregen(*args)

    def test_exclusive_edge_needs_no_extra_region(self):
        with tempfile.TemporaryDirectory() as tmp:
            region = Path(tmp) / "world/dimensions/minecraft/overworld/region"
            region.mkdir(parents=True)
            (region / "r.0.0.mca").touch()
            run.snapshot_regions(tmp, 256, center=256, inclusive=False)
            self.assertTrue((Path(tmp) / "at-completion/r.0.0.mca").is_file())
            with self.assertRaises(FileNotFoundError):
                run.snapshot_regions(tmp, 256, center=256, inclusive=True)

    def test_pair_weights_both_directions_and_checks_settings(self):
        def report(*times):
            return dict(engine="paper", mode="chunky-pregen-disk", threads=16, seed=run.SEED,
                        windows=[dict(chunks=100, wall_s=t, bench_cpu_s=t) for t in times])

        forward, reverse = report(2, 1, 1, 1), report(6, 3, 3, 3)
        summary = verify_pair.combine(forward, reverse)
        self.assertEqual(summary["first"]["cps"], 25)
        self.assertEqual(summary["sustained"]["cps"], 50)
        self.assertEqual(summary["all"]["cps"], 40)
        for key in ("engine", "mode", "threads", "seed"):
            with self.assertRaisesRegex(ValueError, key):
                verify_pair.combine(forward, reverse | {key: "different"})

    def test_pregen_servers_use_the_same_write_policy(self):
        with (tempfile.TemporaryDirectory() as root,
              patch.object(run, "find_calcite_bin", return_value="calcite"),
              patch.object(run, "run_pregen_process", return_value={})):
            calcite = os.path.join(root, "calcite")
            run.run_calcite(2, 0, 16, run.SEED, calcite, root, centers=[1_000_000])
            run.write_spigot_configs(root, run.SEED)
            for directory in (calcite, root):
                with open(os.path.join(directory, "server.properties")) as f:
                    writes = [line.strip() for line in f if line.startswith("sync-chunk-writes=")]
                self.assertEqual(writes, ["sync-chunk-writes=false"])

    def test_centers_remain_disjoint_and_aligned(self):
        for radius in (512, 1024, 3072):
            centers = run.pregen_centers(radius, 4, False)
            self.assertEqual(centers[0], 1_000_000)
            self.assertEqual(centers[::-1], run.pregen_centers(radius, 4, True))
            for a, b in zip(centers, centers[1:]):
                self.assertEqual(a % 512, b % 512)
                self.assertLess((a + radius) >> 9, (b - radius) >> 9)
        with self.assertRaises(ValueError):
            run.pregen_centers(512, 0, False)
        with self.assertRaises(ValueError):
            run.pregen_centers(512, 10000, False)

    def test_weighted_totals_and_missing_compiler_samples(self):
        result = run.summarize_windows([
            dict(chunks=100, wall_s=1, bench_cpu_s=1, compiler_cpu_s=0.5),
            dict(chunks=100, wall_s=3, bench_cpu_s=3, compiler_cpu_s=None),
        ])
        self.assertEqual(result["cps"], 50)
        self.assertEqual(result["cpu_ms_per_chunk"], 20)
        self.assertIsNone(result["compiler_cpu_s"])
        self.assertIsNone(result["compiler_cpu_pct"])

    def simulate(self, pillow, centers, output, warmup=0, *, chunky=False, checks=None, observe=None):
        proc = Mock(pid=100)
        proc.stdout = io.StringIO("Done (1s)\n" + output)
        proc.stdin = io.StringIO()
        proc.stdin.close = lambda: None
        self.commands = proc.stdin
        with (patch.object(run.subprocess, "Popen", return_value=proc),
              patch.object(run, "wait_child_rusage", return_value=(0, 18, 120)),
              patch.object(run, "read_proc_cpu_sec", side_effect=[0, 2, 3, 6, 7, 12]),
              patch.object(run, "compiler_ticks", side_effect=[{1: i * run.CLK_TCK} for i in range(6)]),
              patch.object(run.time, "monotonic", side_effect=[0, 2, 3, 6, 7, 12]),
              patch.object(run, "verify_pregen") as verify, redirect_stdout(io.StringIO())):
            self.verify = verify
            verify.side_effect = checks
            return run.run_pregen_process([], "test", pillow=pillow, warmup=warmup,
                                          radius=16, centers=centers, snapshot=False, chunky=chunky, observe=observe)

    def test_phase_samples_exclude_startup_and_warmup_from_throughput(self):
        samples = []
        response = "[PillowMC] Pregen world done: 9 chunks\nSaved the game\n"
        result = self.simulate(True, [1_000_000], response * 2, warmup=16,
                               observe=lambda *args: samples.append(args))
        self.assertEqual(samples, [("ready", 100, 2), ("warmup", 100, 3), ("area1", 100, 5)])
        self.assertEqual(result["wall_s"], 5)
        self.assertEqual(result["cps"], 1.8)

    def test_chunky_retries_stale_save_without_restarting_timer(self):
        done = "[Chunky] Task finished for minecraft:overworld. Processed: 4,225 chunks (100.00%)\n"
        saved = "System chat: Saved the game\n"
        result = self.simulate(False, [1_000_000, 1_004_096], done + saved * 2 + done + saved,
                               chunky=True, checks=[run.PendingChunk("pending light"), None, None])
        self.assertEqual(self.commands.getvalue().count("chunky start\n"), 2)
        self.assertEqual(self.commands.getvalue().count("save-all flush\n"), 3)
        self.assertEqual(result["chunks"], 4225)
        self.assertEqual(result["wall_s"], 3)
        self.assertEqual(result["bench_cpu_s"], 3)
        self.assertEqual([w["flush_retries"] for w in result["windows"]], [1, 0])
        self.assertTrue(all(c.args[3] and c.kwargs["unordered"] for c in self.verify.call_args_list))

    def test_chunky_ignores_progress_and_rejects_malformed_records(self):
        with self.assertRaisesRegex(RuntimeError, "Server exited"):
            self.simulate(False, [1_000_000], "[Chunky] Task running for minecraft:overworld. "
                          "Processed: 4,225 chunks (100.00%)\n", chunky=True)
        self.verify.assert_not_called()
        with self.assertRaisesRegex(RuntimeError, "Misplaced"):
            self.simulate(False, [1_000_000], "[Chunky] Task finished for minecraft:overworld. "
                          "Processed: 9 chunks (100.00%)\nSaved the game\n",
                          chunky=True, checks=RuntimeError("Misplaced"))
        self.assertEqual(self.commands.getvalue().count("save-all flush\n"), 1)

    def test_pending_chunks_cannot_pass_after_retry_limit(self):
        with self.assertRaises(run.PendingChunk):
            self.simulate(False, [1_000_000], "Pregen world done: 4 chunks\n" + "Saved the game\n" * 4,
                          checks=run.PendingChunk("still incomplete"))
        self.assertEqual(self.verify.call_count, 4)
        self.assertEqual(self.commands.getvalue().count("save-all flush\n"), 4)

    def test_each_engine_flushes_each_area_and_excludes_first_from_sustained(self):
        centers = run.pregen_centers(16, 3, True)
        for pillow in (True, False):
            with self.subTest(pillow=pillow):
                count = 9 if pillow else 4
                output = ("[PillowMC] " if pillow else "") + f"Pregen world done: {count} chunks\nSaved the game\n"
                result = self.simulate(pillow, centers, output * 4, warmup=16)
                self.assertEqual(self.commands.getvalue().count("save-all flush\n"), 4)
                self.assertTrue(self.commands.getvalue().endswith("stop\n"))
                self.assertEqual([c.args[-1] for c in self.verify.call_args_list], centers)
                self.assertEqual(result["chunks"], count)
                self.assertEqual(result["wall_s"], 2)
                self.assertEqual(result["sustained"]["chunks"], count * 2)
                self.assertEqual(result["sustained"]["wall_s"], 8)
                self.assertEqual(result["sustained"]["cps"], count / 4)
                if pillow:
                    self.assertEqual(result["sustained"]["compiler_cpu_pct"], 25)
                else:
                    self.assertNotIn("compiler_cpu_s", result["sustained"])

    def test_single_area_has_no_sustained_result(self):
        result = self.simulate(False, [1_000_000], "Pregen world done: 4 chunks\nSaved the game\n")
        self.assertNotIn("windows", result)
        self.assertNotIn("sustained", result)
        self.assertEqual(self.commands.getvalue(),
                         "pregen center 1000000 1000000\npregen radius 16\npregen start\nsave-all flush\nstop\n")

    def test_failed_or_missing_flush_never_counts(self):
        for response in ("Saving failed\n", "", "[Server/ERROR]: disk full\nSaved the game\n"):
            with self.assertRaises(RuntimeError):
                self.simulate(False, [1_000_000], "Pregen world done: 4 chunks\n" + response)
            self.verify.assert_not_called()
            self.assertTrue(self.commands.getvalue().endswith("stop\n"))

    def test_missing_second_region_cannot_reuse_first_snapshot(self):
        with tempfile.TemporaryDirectory() as work:
            os.mkdir(os.path.join(work, "at-completion"))
            with self.assertRaisesRegex(FileNotFoundError, "r.1961.1961.mca"):
                run.verify_pregen(work, 16, 9, True, True, 1_004_096)


if __name__ == "__main__":
    unittest.main()
