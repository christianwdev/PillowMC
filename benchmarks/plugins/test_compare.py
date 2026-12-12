from pathlib import Path
import tempfile
import unittest

from compare import CHECKS, LOCK, artifact, verify
from generation_report import FIELDS, compare, hashes, report
from reload_plugins import copy_fixture, frozen_time
from hashlib import sha512


def transcript():
    versions = [f"VERSION {k} " + LOCK[k.lower()]["version"].removeprefix("v").removesuffix("-bukkit") for k in CHECKS]
    passed = [f"OK {k} {n}" for k, n in CHECKS.items()]
    lines = ["[PillowProbe] PROBE_" + entry for entry in versions + passed + ["COMPLETE read"]]
    return "\n".join(lines + ["Stopping server", "Saving chunks for level 'world'"])


class PluginReports(unittest.TestCase):
    def test_frozen_time(self):
        good = "[ChunkBench] FROZEN_RELOAD_OK time=21\n"
        self.assertEqual(frozen_time(good + "Stopping server"), 21)
        for bad in ("", good + good, good.replace("21", "-1"), good.replace("21", "1s")):
            with self.assertRaises(ValueError):
                frozen_time(bad)

    def test_reload_requires_disposable_pinned_fixture(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            src = base / "source"
            (src / "plugins").mkdir(parents=True)
            (src / "world").mkdir()
            for name in ["bukkit.yml", "spigot.yml", "eula.txt"]:
                (src / name).touch()
            (src / "world/data").write_bytes(b"original")
            (src / "plugins/test.jar").write_bytes(b"test")
            pins = {"test.jar": sha512(b"test").hexdigest()}
            props = src / "server.properties"
            props.write_text("server-port=25565")
            with self.assertRaises(ValueError):
                copy_fixture(src, base / "public", [], pins)
            props.write_text("server-port=0\nserver-ip=127.0.0.1\nenable-rcon=false\n")
            safe = props.read_text()
            props.write_text(safe + " server-ip = 0.0.0.0\n")
            with self.assertRaises(ValueError):
                copy_fixture(src, base / "overridden", [], pins)
            props.write_text(safe)
            for dest in (src, src / "child", base):
                with self.assertRaises(ValueError):
                    copy_fixture(src, dest, [], pins)
            with self.assertRaises(ValueError):
                copy_fixture(src, base / "extra", [], {})
            with self.assertRaises(ValueError):
                copy_fixture(src, base / "bad", [], {"test.jar": "bad"})
            copy_fixture(src, base / "good", [], pins)
            (base / "good/world/data").write_bytes(b"changed")
            self.assertEqual((src / "world/data").read_bytes(), b"original")

    def test_generation_report(self):
        digest = 'a' * 64
        rows = [f"{x},{z}={digest} blk=abcdef123456 lgt=012345abcdef"
                for x in range(508, 517) for z in range(508, 517)]
        text = "\n".join(rows + [f"{key}={digest}" for key in FIELDS])
        expected = dict(settings="one", harness="jar", hashes=hashes(text, 512))
        changed = hashes(text.replace("LIGHT=" + digest, "LIGHT=" + 'b' * 64), 512)
        self.assertEqual(compare(expected, expected), [])
        self.assertEqual(compare(expected, dict(expected, hashes=changed)), ["LIGHT"])
        for bad in [text.replace("508,508=", "508,509="), text.replace("508,508=", "507,507="),
                    text + "\nLIGHT=" + digest, text.replace("LIGHT=", "LIGHT=1")]:
            with self.assertRaises(ValueError):
                hashes(bad, 512)
        for key in ("settings", "harness"):
            with self.assertRaises(ValueError):
                compare(expected, {**expected, key: "different"})
        with self.assertRaises(ValueError):
            report([Path("."), Path(".")], False)

    def test_version_and_phase(self):
        log = transcript()
        self.assertEqual(verify(log, "read")["checks"], CHECKS)
        with self.assertRaises(ValueError):
            verify(log, "write")
        with self.assertRaises(ValueError):
            verify(log.replace("VERSION WorldEdit 7.", "VERSION WorldEdit 6."), "read")

    def test_each_marker_required_once(self):
        log = transcript()
        for row in log.splitlines():
            with self.subTest(row=row), self.assertRaises(ValueError):
                verify(log.replace(row, ""), "read")
            if "PROBE_" in row:
                with self.subTest(duplicate=row), self.assertRaises(ValueError):
                    verify(log + "\n" + row, "read")

    def test_bad_count_or_late_exception_fails(self):
        log = transcript()
        for bad in [log.replace("2448", "2447"), log + "\n[Server thread/ERROR]: lost write",
                    log + "\nTask #123 generated an exception", log + "\nException in thread \"main\""]:
            with self.assertRaises(ValueError):
                verify(bad, "read")

    def test_wrong_cached_plugin_is_never_executed(self):
        with tempfile.TemporaryDirectory() as path:
            (Path(path) / "worldedit.jar").write_bytes(b"unverified")
            with self.assertRaisesRegex(ValueError, "digest mismatch"):
                artifact(Path(path), "worldedit")
