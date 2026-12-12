from copy import deepcopy
import unittest

from measure_packets import validate
from measure_compression import parse


class PacketResults(unittest.TestCase):
    def test_compression(self):
        rows = [f"ZLIB pass={i} packets=2700 bytes=120 ns=90 cpu_ns=80 allocated=0" for i in range(-1, 5)]
        log = "\n".join(rows)
        self.assertEqual(len(parse(log, 120)), 6)
        for bad in (log + "\n" + rows[-1], "\n".join(rows[1:]), log.replace("pass=0", "pass=2"),
                    log.replace("2700", "2701"), log.replace("120", "132", 1), log.replace("120", "121"),
                    log.replace("cpu_ns=80", "cpu_ns=0"), log.replace("allocated=0", "allocated=-1")):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                parse(bad)
        with self.assertRaises(ValueError):
            parse(log, 132)

    def test_invalid_sample(self):
        detail = f"chunks=225,packets=450,bytes=1048576,chunk={'1'*64} light={'2'*64},wireMB=1.0"
        report = dict(label="test", suite="netcode_packets",
                      netcode_packets=dict(detail=detail, ops_per_sec=900, wall_sec=0.5, cpu_sec=0.5, alloc_mb=1))
        payload = validate(report, "test", 2, None)
        self.assertEqual(payload["bytes_per_pass"], 524288)
        for old, new in [("225", "224"), ("450", "449"), ("1048576", "1048575"), ("1048576", "1048578"),
                         ("1" * 64, "a" * 64), ("2" * 64, "b" * 64), ("1.0", "1.2")]:
            bad = deepcopy(report)
            bad["netcode_packets"]["detail"] = detail.replace(old, new)
            with self.subTest(old=old, new=new), self.assertRaises(ValueError):
                validate(bad, "test", 2, payload)
        for key, value in [("wall_sec", 0.51), ("cpu_sec", 0), ("ops_per_sec", float("nan")), ("alloc_mb", -1)]:
            bad = deepcopy(report)
            bad["netcode_packets"][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                validate(bad, "test", 2, payload)
        with self.assertRaises(ValueError):
            validate(report, "other", 2, payload)
