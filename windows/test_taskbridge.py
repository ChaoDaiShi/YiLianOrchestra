import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from taskbridge import CommandError, run_blender


CLI = Path(__file__).with_name("taskbridge.py")


class TaskBridgeTests(unittest.TestCase):
    def run_cli(self, *arguments):
        return subprocess.run(
            [sys.executable, "-X", "utf8", str(CLI), *map(str, arguments)],
            capture_output=True,
            encoding="utf-8",
            check=False,
        )

    def test_same_name_candidates_require_confirmation(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for folder, contents in (("项目一", b"first"), ("项目二", b"second")):
                directory = root / folder
                directory.mkdir()
                (directory / "CampusScene.blend").write_bytes(contents)

            response = self.run_cli("find", "--directory", root, "--name", "campusscene.blend")
            self.assertEqual(response.returncode, 0, response.stderr)
            result = json.loads(response.stdout)
            self.assertEqual(result["status"], "confirmation_required")
            self.assertEqual(result["candidates"], [
                {"path": "项目一/CampusScene.blend", "size_bytes": 5, "sha256": hashlib.sha256(b"first").hexdigest()},
                {"path": "项目二/CampusScene.blend", "size_bytes": 6, "sha256": hashlib.sha256(b"second").hexdigest()},
            ])

    def test_explicit_selection_cannot_leave_authorized_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            allowed = root / "allowed"
            allowed.mkdir()
            (root / "outside.blend").write_bytes(b"scene")

            response = self.run_cli(
                "render", "--directory", allowed, "--file", "../outside.blend",
                "--frame", 1, "--blender", "missing-blender.exe",
            )
            self.assertEqual(response.returncode, 1, response.stderr)
            self.assertEqual(json.loads(response.stdout)["code"], "OUTSIDE_DIRECTORY")

    def test_configured_timeout_stops_a_running_process(self):
        with self.assertRaises(CommandError) as error:
            run_blender([sys.executable, "-c", "import time; time.sleep(10)"], None, timeout=0.2)
        self.assertEqual(error.exception.code, "BLENDER_TIMEOUT")


if __name__ == "__main__":
    unittest.main()
