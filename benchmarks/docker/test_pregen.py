"""Run with python3 -m unittest discover -s benchmarks/docker on Linux."""
import io
import os
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest.mock import Mock, patch

import run


class PregenTests(unittest.TestCase):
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

    def simulate(self, pillow, centers, output, warmup=0):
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
            return run.run_pregen_process([], "test", pillow=pillow, warmup=warmup,
                                          radius=16, centers=centers, snapshot=False)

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
