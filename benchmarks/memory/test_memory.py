"""Run on Linux with python3 -m unittest discover -s benchmarks/memory -v."""
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import measure
from summarize import PHASES, read_run


class CensusTests(unittest.TestCase):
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
        for key, value in dict(seed=0, sha256="wrong", command=["java"], still_loaded=1).items():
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
