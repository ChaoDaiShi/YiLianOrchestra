import hashlib
import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from threading import Event
from unittest.mock import patch
from uuid import uuid4

from taskbridge import CommandError, find_candidates, render_preview
from taskbridge_agent import Agent, ApiError, discover_capabilities, load_agent_config, save_json


class AgentTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.job = {"id": str(uuid4()), "lease": str(uuid4())}

    def test_installed_agent_reports_product_version_without_a_paired_device(self):
        script = Path(__file__).with_name("taskbridge_agent.py")
        manifest = json.loads((script.parent.parent / "contracts" / "product-release.json").read_text(encoding="utf-8"))
        result = subprocess.run([sys.executable, str(script), "--version"], capture_output=True, text=True, check=True)
        build = json.loads(result.stdout)
        self.assertEqual(build["version"], manifest["version"])
        self.assertEqual(build["protocol"], manifest["protocol"])

    def test_agent_reports_missing_authorized_directory_as_unavailable(self):
        report = discover_capabilities("nonexistent-blender", self.root / "missing")
        self.assertEqual(report["actions"], [])
        self.assertFalse(report["directory_ready"])

    def test_render_checks_captured_candidate_before_starting_blender(self):
        scene = self.root / "CampusScene.blend"
        scene.write_bytes(b"changed scene")
        approved = {"size_bytes": 13, "sha256": hashlib.sha256(b"original data").hexdigest()}
        with self.assertRaises(CommandError) as error:
            render_preview(self.root, Path(scene.name), 1, "nonexistent-blender", expected=approved)
        self.assertEqual(error.exception.code, "SOURCE_CHANGED")

    def test_lookup_and_render_share_canonical_authorized_directory(self):
        alias = self.root / ".." / self.root.name
        scene = self.root / "CampusScene.blend"
        scene.write_bytes(b"project")
        lookup = find_candidates(alias, scene.name)
        self.assertEqual(lookup["candidates"][0]["path"], scene.name)
        with self.assertRaises(CommandError) as error:
            render_preview(alias, Path(scene.name), 1, "nonexistent-blender",
                           expected={"size_bytes": 0, "sha256": "wrong"})
        self.assertEqual(error.exception.code, "SOURCE_CHANGED")

    def test_completed_lookup_survives_temporary_submission_failure(self):
        class Api:
            requests = []

            def post(self, path, payload):
                self.requests.append((path, payload))
                if len(self.requests) == 1:
                    raise ApiError(503, "temporarily unavailable")

        api = Api()
        agent = Agent(api, self.root, "nonexistent-blender", self.root / "outbox")
        job = {**self.job, "kind": "lookup", "filename": "CampusScene.blend"}
        scene = self.root / job["filename"]
        scene.write_bytes(b"project")

        agent.handle_job(job)
        record = agent.record_path(job)
        recorded = json.loads(record.read_text(encoding="utf-8"))
        self.assertEqual(recorded["phase"], "candidates")
        agent.deliver_pending()
        self.assertTrue(record.exists())
        scene.write_bytes(b"changed after scanning")
        agent.handle_job(job)
        self.assertEqual(json.loads(record.read_text(encoding="utf-8")), recorded)

        restarted = Agent(api, self.root, "nonexistent-blender", self.root / "outbox")
        restarted.recover()
        restarted.deliver_pending()
        self.assertEqual(api.requests[0], api.requests[1])
        self.assertEqual(api.requests[0][1]["candidates"][0]["path"], scene.name)
        self.assertFalse(record.exists())

    def test_restart_preserves_uncertain_ack_without_replaying_it(self):
        class Api:
            def post(self, path, payload):
                raise AssertionError("a previous acknowledged render must not be reissued")

        agent = Agent(Api(), self.root, "nonexistent-blender", self.root / "outbox")
        record = agent.record_path(self.job)
        save_json(record, {**self.job, "phase": "rendering"})
        agent.recover()
        agent.deliver_pending()
        self.assertEqual(json.loads(record.read_text(encoding="utf-8"))["phase"], "interrupted")

    def test_finished_result_is_delivered_after_prolonged_outage(self):
        class Api:
            offline = True

            def post(self, path, payload):
                if not path.endswith("/result"):
                    raise AssertionError("只应重发既有回执")
                if self.offline:
                    raise ApiError(None, "offline")
                self.received = payload

        api = Api()
        agent = Agent(api, self.root, "nonexistent-blender", self.root / "outbox")
        body = {"lease": self.job["lease"], "receipt": {"frame": 7}}
        agent.save(self.job, "result", body)
        for minute in range(1, 9):
            with patch("taskbridge_agent.time.monotonic", return_value=minute * 60):
                agent.deliver_pending()
        self.assertTrue(agent.record_path(self.job).exists())
        api.offline = False
        with patch("taskbridge_agent.time.monotonic", return_value=9 * 60):
            agent.deliver_pending()
        self.assertFalse(agent.record_path(self.job).exists())
        self.assertEqual(api.received, body)

    def test_acknowledgment_conflict_prevents_rendering(self):
        class Api:
            def post(self, path, payload):
                record = json.loads(agent.record_path(job).read_text(encoding="utf-8"))
                if record["phase"] != "ack_pending":
                    raise AssertionError("acknowledgment must be recorded before submission")
                raise ApiError(409, "lease expired")

        agent = Agent(Api(), self.root, "nonexistent-blender", self.root / "outbox")
        job = {**self.job, "kind": "render"}
        with patch.object(agent, "render", side_effect=AssertionError("unexpected render")):
            agent.handle_job(job)
        record = json.loads(agent.record_path(job).read_text(encoding="utf-8"))
        self.assertEqual(record["phase"], "interrupted")

    def test_heartbeat_loss_cancels_in_progress_work(self):
        class Api:
            def post(self, path, payload):
                if not path.endswith("/heartbeat"):
                    raise AssertionError(f"unexpected endpoint {path}")
                raise ApiError(409, "lease expired")

        def work(cancelled):
            if cancelled.wait(timeout=2):
                stopped.set()

        stopped = Event()
        agent = Agent(Api(), self.root, "nonexistent-blender", self.root / "outbox")
        with patch("taskbridge_agent.HEARTBEAT_INTERVAL", 0.01):
            result = agent.with_heartbeat(self.job, work, time.monotonic())
        self.assertIsNone(result)
        self.assertTrue(stopped.is_set())

    @unittest.skipUnless(os.name == "nt", "Windows DPAPI")
    def test_legacy_plaintext_token_migrates_to_current_user_dpapi(self):
        config = self.root / "agent.json"
        save_json(config, {"device_id": self.job["id"], "token": "synthetic-device-token"})
        settings, token = load_agent_config(config)
        self.assertEqual(token, "synthetic-device-token")
        self.assertEqual(settings["device_id"], self.job["id"])
        self.assertNotIn("token", settings)
        self.assertIn("token_dpapi", settings)
        self.assertNotIn(token, config.read_text(encoding="utf-8"))
        self.assertEqual(load_agent_config(config), (settings, token))

    def test_blender_discovery_queries_the_executable_and_reports_only_version(self):
        with patch("taskbridge_agent.subprocess.run") as probe:
            probe.return_value.stdout = "Blender 4.5.3\n  build branch: blender-v4.5-release\n"
            capabilities = discover_capabilities("example/blender.exe")
        self.assertEqual(probe.call_args.args[0], ["example/blender.exe", "--version"])
        self.assertEqual(capabilities["blender_version"], "4.5.3")
        self.assertEqual(capabilities["actions"], ["blend.lookup", "blend.render.preview"])
        unavailable = discover_capabilities(str(self.root / "missing-blender.exe"))
        self.assertIsNone(unavailable["blender_version"])
        self.assertEqual(unavailable["actions"], ["blend.lookup"])

    @unittest.skipUnless(os.name == "nt", "Windows installation")
    def test_installer_dry_run_leaves_destination_uncreated(self):
        installer = Path(__file__).with_name("Install-TaskBridge.ps1")
        destination = self.root / "Install TaskBridge"
        result = subprocess.run(["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(installer),
                                 "-InstallDirectory", str(destination), "-Python", sys.executable,
                                 "-StartAtLogon", "-DryRun"], capture_output=True, text=True,
                                errors="replace", timeout=20)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("YiLian-Orchestra-TaskBridge", result.stdout)
        self.assertFalse(destination.exists())


if __name__ == "__main__":
    unittest.main()
