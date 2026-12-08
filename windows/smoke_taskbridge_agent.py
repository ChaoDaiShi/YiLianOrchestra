"""Exercise the Windows agent with the real HTTP service and Blender."""

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
from contextlib import contextmanager
from datetime import UTC, datetime
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import uuid4

from taskbridge_credentials import unprotect_token


WINDOWS = Path(__file__).resolve().parent
SERVER = WINDOWS.parent / "server"
API = "/v1/taskbridge"


@contextmanager
def process(command, log, **options):
    with log.open("wb") as output:
        child = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT, **options)
        try:
            yield child
        finally:
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=8)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait(timeout=8)


def wait_for(probe, description, children, timeout=45):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for child, log in children:
            if child.poll() is not None:
                raise RuntimeError(log.read_text(encoding="utf-8", errors="replace"))
        try:
            result = probe()
        except (URLError, ConnectionResetError):
            result = None
        if result:
            return result
        time.sleep(0.25)
    detail = "\n".join(log.read_text(encoding="utf-8", errors="replace") for _, log in children)
    raise TimeoutError(f"{description}\n{detail}")


def create_scenes(blender, authorized):
    scenes = [authorized / label / "CampusScene.blend" for label in ("Project A", "Project B")]
    for scene in scenes:
        scene.parent.mkdir(parents=True)
    script = (
        "import bpy; s=bpy.context.scene; s.render.engine='CYCLES'; s.cycles.device='CPU'; "
        "s.cycles.samples=1; s.render.resolution_x=32; s.render.resolution_y=24; "
        "s.render.resolution_percentage=100; "
        f"bpy.ops.wm.save_as_mainfile(filepath={scenes[0].as_posix()!r}); "
        "bpy.data.objects['Cube'].location.x = 1; "
        f"bpy.ops.wm.save_as_mainfile(filepath={scenes[1].as_posix()!r})"
    )
    subprocess.run([blender, "--background", "--factory-startup", "--python-exit-code", "1", "--python-expr", script],
                   check=True, capture_output=True, timeout=30)
    return scenes


def smoke(options, temporary):
    authorized = temporary / "authorized"
    scene_directory = temporary / "handoff" if options.retry_lookup else authorized
    scenes = create_scenes(options.blender, scene_directory)
    authorized.mkdir(exist_ok=True)
    source = scenes[0]
    source_hash = hashlib.sha256(source.read_bytes()).hexdigest()
    base = f"http://127.0.0.1:{options.port}"

    def request(path, body=None, token=None, binary=False):
        headers = {"Content-Type": "application/json", "Idempotency-Key": str(uuid4())}
        if token:
            headers["Authorization"] = "Bearer " + token
        data = json.dumps(body).encode() if body is not None else None
        with urlopen(Request(base + path, data, headers), timeout=5) as response:
            return response.read() if binary else json.load(response)

    database = options.database_url or "sqlite:///" + (temporary / "taskbridge-sample.db").as_posix()
    server_env = {**os.environ, "DATABASE_URL": database, "LIFEATLAS_LIBRARY_DB": str(temporary / "lifeatlas.sqlite3"),
                  "ORCHESTRA_MODE": "production" if options.production else "development"}
    python = str(options.server_python.resolve())
    if options.production:
        subprocess.run([python, "-m", "orchestra.migrations", "upgrade"],
                       cwd=SERVER, env=server_env, check=True, capture_output=True, timeout=30)
    server_log = temporary / "server.log"
    server_command = [python, "-B", "-X", "utf8", "-m", "uvicorn",
                      "orchestra.api:create_app", "--factory", "--host", "127.0.0.1", "--port", str(options.port)]
    with process(server_command, server_log, cwd=SERVER, env=server_env) as service:
        server_observer = (service, server_log)
        wait_for(lambda: request("/health"), "service did not start", [server_observer])
        build = request("/v1/build-info")
        if expected_sha := os.environ.get("ORCHESTRA_BUILD_SHA"):
            assert build["commit_sha"] == expected_sha, build
            assert build["environment"] == server_env["ORCHESTRA_MODE"], build
        if options.production:
            account = {"handle": "smoke_" + uuid4().hex, "password": "TaskBridge-smoke-2026"}
            registered = request("/v1/accounts/register", {**account, "display_name": "TaskBridge smoke"})
            signed_in = request("/v1/accounts/login", {**account, "device_name": "TaskBridge smoke"})
            assert registered["user_id"] == signed_in["user_id"]
            owner = signed_in["token"]
        else:
            owner = request("/v1/sessions", {"display_name": "TaskBridge smoke"})["token"]
        assert request(API + "/devices", token=owner) == []
        assert request(API + "/tasks", token=owner) == []
        pairing = request(API + "/pairings", {}, owner)
        installed = temporary / "TaskBridge install"
        subprocess.run(
            ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
             str(WINDOWS / "Install-TaskBridge.ps1"), "-InstallDirectory", str(installed),
             "-Python", sys.executable],
            check=True, capture_output=True, timeout=20,
        )
        agent = [sys.executable, "-B", "-X", "utf8", str(installed / "taskbridge_agent.py")]
        config = installed / "agent.json"
        paired = subprocess.run(
            [*agent, "pair", "--api-url", base, "--code", pairing["code"], "--name", "Windows smoke",
             "--directory", str(authorized), "--blender", options.blender, "--config", str(config)],
            check=True, capture_output=True, encoding="utf-8", timeout=15,
        )
        device = json.loads(paired.stdout)
        assert "token" not in device
        configuration = json.loads(config.read_text(encoding="utf-8"))
        assert "token" not in configuration and configuration["token_dpapi"], configuration.keys()
        devices = request(API + "/devices", token=owner)
        detected = next(item["capabilities"] for item in devices if item["id"] == device["id"])
        version = subprocess.check_output([options.blender, "--version"], encoding="utf-8", timeout=10).split()[1]
        assert detected["blender_version"] == version, detected
        assert detected["actions"] == ["blend.lookup", "blend.render.preview"], detected
        submission = {"device_id": device["id"], "filename": source.name, "size_bytes": source.stat().st_size}
        if options.via_chat:
            chat = {"text": f"请用电脑渲染 {source.name} 第 7 帧", "now": datetime.now(UTC).isoformat(),
                    "plan_tools": True, "request_id": str(uuid4())}
            reply = request("/v1/assistant/turn", chat, owner)
            assert request("/v1/assistant/turn", chat, owner)["plan_id"] == reply["plan_id"]
            plan_route = "/v1/assistant/plans/" + reply["plan_id"]
            before = request(plan_route, token=owner)
            assert [step["tool"] for step in before["steps"]] == ["bridge.lookup", "bridge.render"]
            assert request(API + "/tasks", token=owner) == []
        elif options.via_plan:
            plan = request("/v1/assistant/plans", {"intent": "Compare IMAX and find the approved Blender project",
                "steps": [{"tool": "knowledge.search", "arguments": {"query": "IMAX"}},
                          {"tool": "bridge.lookup", "arguments": submission}]}, owner)
            plan_route = "/v1/assistant/plans/" + plan["id"]
            before = request(plan_route + "/advance", {"expected_revision": 1, "approve": True}, owner)
            assert before["steps"][0]["state"] == "VERIFIED" and before["steps"][0]["result"]["items"]
            assert request(API + "/tasks", token=owner) == []
        else:
            task = request(API + "/tasks", {**submission, "request_id": str(uuid4())}, owner)
            route = API + "/tasks/" + task["id"]

        def status(expected):
            current = request(route, token=owner)
            if current["status"] == expected:
                return current
            if current["status"] in {"FAILED", "UNKNOWN", "CANCELLED"}:
                raise RuntimeError(current)
            return None

        run = [*agent, "run", "--config", str(config), "--poll-interval", "1"]
        agent_log = temporary / "agent-lookup.log"
        with process(run, agent_log) as worker:
            observers = [server_observer, (worker, agent_log)]
            if options.via_plan or options.via_chat:
                def online():
                    return next((item for item in request(API + "/devices", token=owner)
                                 if item["id"] == device["id"] and item["online"]), None)
                wait_for(online, "Windows agent did not report presence", observers)
                advance = {"expected_revision": before["revision"], "approve": True}
                if options.via_chat:
                    advance.update(step_index=0, request_id=str(uuid4()), arguments=submission)
                submitted = request(plan_route + "/advance", advance, owner)
                planned = submitted["steps"][0 if options.via_chat else 1]
                assert planned["state"] == "SUBMITTED" and not planned["result"].get("receipt"), planned
                route = API + "/tasks/" + planned["result"]["task_id"]
            if options.retry_lookup:
                missing = wait_for(lambda: status("FAILED"), "initial lookup should miss", observers)
                assert missing["can_retry_lookup"], missing
                shutil.copy2(source, authorized / source.name)
                retry = request(route + "/retry-lookup", {"expected_revision": missing["revision"]}, owner)
                assert retry["id"] == missing["id"] and retry["status"] == "CREATED", retry
            candidate_state = wait_for(lambda: status("APPROVAL_REQUIRED"), "missing candidates",
                                       observers)
            assert len(candidate_state["candidates"]) == (1 if options.retry_lookup else 2), candidate_state
            assert not list(authorized.rglob("*.png"))

        candidate = next(item for item in candidate_state["candidates"] if item["sha256"] == source_hash)
        approval = {"candidate_id": candidate["id"], "frame": 7, "expected_revision": candidate_state["revision"]}
        if options.via_chat:
            found = request(plan_route, token=owner)
            assert found["steps"][0]["state"] == "VERIFIED" and found["steps"][1]["depends_on"] == [0]
            assert any(option["value"] == candidate["id"] for option in found["steps"][1]["form"]["choices"]["candidate_id"])
            approve_step = {"expected_revision": found["revision"], "approve": True, "step_index": 1,
                            "request_id": str(uuid4()), "arguments": approval}
            dispatch = request(plan_route + "/advance", approve_step, owner)
            assert dispatch["steps"][1]["state"] == "SUBMITTED" and not dispatch["steps"][1]["result"].get("receipt")
            replay = request(plan_route + "/advance", approve_step, owner)
            assert replay["revision"] == dispatch["revision"]
            approved = request(route, token=owner)
        else:
            approved = request(route + "/approve", approval, owner)
        assert approved["status"] == "AUTHORIZED", approved
        agent_log = temporary / "agent-render.log"
        with process(run, agent_log) as worker:
            verified = wait_for(lambda: status("VERIFIED"), "preview did not complete",
                                [server_observer, (worker, agent_log)])

        receipt = verified["receipt"]
        image = request(route + "/artifact", token=owner, binary=True)
        digest = hashlib.sha256(image).hexdigest()
        assert receipt["frame"] == 7 and receipt["exit_code"] == 0, receipt
        assert receipt["source"]["sha256"] == source_hash == hashlib.sha256(source.read_bytes()).hexdigest(), receipt
        assert (receipt["output"]["width"], receipt["output"]["height"]) == (32, 24), receipt
        assert receipt["output"]["sha256"] == digest and receipt["output"]["size_bytes"] == len(image), receipt
        assert image == (authorized / receipt["output"]["path"]).read_bytes()
        assert image.startswith(b"\x89PNG\r\n\x1a\n")
        phases = {event["status"] for event in verified["events"]}
        assert {"APPROVAL_REQUIRED", "AUTHORIZED", "ACKNOWLEDGED", "VERIFIED"}.issubset(phases), phases

    restart_log = temporary / "server-restart.log"
    with process(server_command, restart_log, cwd=SERVER, env=server_env) as service:
        wait_for(lambda: request("/health"), "service did not restart", [(service, restart_log)])
        restored = request(route, token=owner)
        assert restored["status"] == "VERIFIED" and restored["receipt"] == receipt
        assert request(route + "/artifact", token=owner, binary=True) == image
        if options.via_plan or options.via_chat:
            finished = request(plan_route, token=owner)["steps"]
            assert [step["state"] for step in finished] == ["VERIFIED", "VERIFIED"], finished
            assert finished[1]["result"]["receipt"] == receipt
            print("PASS independent tools, two explicit approvals and actual external receipt recovered in the plan", flush=True)
        revoked = request(API + "/devices/" + device["id"] + "/revoke", {}, owner)
        assert revoked["revoked"] and not revoked["online"]
        try:
            request(API + "/worker/claim", {}, unprotect_token(configuration["token_dpapi"]))
        except HTTPError as error:
            assert error.code == 401
            error.close()
        else:
            raise AssertionError("Revoked Windows credentials were still authorized")

    mode = "production account" if options.production else "development session"
    lookup = "explicit local handoff and retry" if options.retry_lookup else "two candidates"
    if options.evidence_dir:
        options.evidence_dir.mkdir(parents=True, exist_ok=True)
        (options.evidence_dir / "preview.png").write_bytes(image)
        evidence = {"build": build, "task_id": verified["id"], "receipt": receipt, "restored": True,
                    "revoked_token_http_status": 401, "via_chat": options.via_chat}
        (options.evidence_dir / "receipt.json").write_text(json.dumps(evidence, indent=2), encoding="utf-8")
    print(f"PASS {mode}, empty tasks and devices, installed Windows agent, DPAPI pairing, Blender {version}, "
          f"{lookup}, approval, agent and API restart, revoked credentials rejected, persisted frame 7 and 32x24 PNG SHA-256 {digest}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--blender", default="blender")
    parser.add_argument("--server-python", type=Path, default=SERVER / ".venv" / "Scripts" / "python.exe")
    parser.add_argument("--port", type=int, default=8178)
    parser.add_argument("--production", action="store_true", help="Exercise registration and sign-in in production mode.")
    parser.add_argument("--retry-lookup", action="store_true", help="Test the missing-file handoff and manual retry.")
    parser.add_argument("--via-plan", action="store_true", help="Submit through the persisted assistant tool plan.")
    parser.add_argument("--via-chat", action="store_true", help="Create and approve a bound lookup/render plan through the assistant chat API.")
    parser.add_argument("--evidence-dir", type=Path, help="Save the verified PNG and a receipt from the isolated test.")
    parser.add_argument("--database-url", default=os.getenv("TEST_TASKBRIDGE_DATABASE_URL"),
                        help="Isolated test database URL. Defaults to a temporary SQLite database.")
    options = parser.parse_args()
    if options.via_chat and options.via_plan:
        parser.error("Choose one assistant entry point.")
    with tempfile.TemporaryDirectory(prefix="taskbridge-smoke-") as temporary:
        smoke(options, Path(temporary))


if __name__ == "__main__":
    main()
