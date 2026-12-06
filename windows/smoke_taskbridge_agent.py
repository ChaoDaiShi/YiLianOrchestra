"""Exercise the Windows agent with the real HTTP service and Blender."""

import argparse
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path
from urllib.error import URLError
from urllib.request import Request, urlopen
from uuid import uuid4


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
        except URLError:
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
    scenes = create_scenes(options.blender, authorized)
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

    database = "sqlite:///" + (temporary / "taskbridge-sample.db").as_posix()
    server_log = temporary / "server.log"
    server_command = [str(options.server_python.resolve()), "-B", "-X", "utf8", "-m", "uvicorn",
                      "orchestra.api:create_app", "--factory", "--host", "127.0.0.1", "--port", str(options.port)]
    with process(server_command, server_log, cwd=SERVER, env={**os.environ, "DATABASE_URL": database}) as service:
        server_observer = (service, server_log)
        wait_for(lambda: request("/health"), "service did not start", [server_observer])
        owner = request("/v1/sessions", {"display_name": "TaskBridge smoke"})["token"]
        pairing = request(API + "/pairings", {}, owner)
        agent = [sys.executable, "-B", "-X", "utf8", str(WINDOWS / "taskbridge_agent.py")]
        config = temporary / "agent.json"
        paired = subprocess.run(
            [*agent, "pair", "--api-url", base, "--code", pairing["code"], "--name", "Windows smoke",
             "--directory", str(authorized), "--blender", options.blender, "--config", str(config)],
            check=True, capture_output=True, encoding="utf-8", timeout=15,
        )
        device = json.loads(paired.stdout)
        assert "token" not in device
        task = request(API + "/tasks", {"device_id": device["id"], "filename": source.name,
                                        "size_bytes": source.stat().st_size, "request_id": str(uuid4())}, owner)
        route = API + "/tasks/" + task["id"]

        def status(expected):
            current = request(route, token=owner)
            if current["status"] in {"FAILED", "UNKNOWN", "CANCELLED"}:
                raise RuntimeError(current)
            return current if current["status"] == expected else None

        run = [*agent, "run", "--config", str(config), "--poll-interval", "1"]
        agent_log = temporary / "agent-lookup.log"
        with process(run, agent_log) as worker:
            candidate_state = wait_for(lambda: status("APPROVAL_REQUIRED"), "missing candidates",
                                       [server_observer, (worker, agent_log)])
            assert len(candidate_state["candidates"]) == 2, candidate_state
            assert not list(authorized.rglob("*.png"))

        candidate = next(item for item in candidate_state["candidates"] if item["sha256"] == source_hash)
        approved = request(route + "/approve", {"candidate_id": candidate["id"], "frame": 7,
                                                  "expected_revision": candidate_state["revision"]}, owner)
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
        print(f"PASS paired agent, two same-name candidates, explicit approval, restarted Windows agent, "
              f"Blender frame 7, downloaded 32x24 PNG SHA-256 {digest}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--blender", default="blender")
    parser.add_argument("--server-python", type=Path, default=SERVER / ".venv" / "Scripts" / "python.exe")
    parser.add_argument("--port", type=int, default=8178)
    options = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="taskbridge-smoke-") as temporary:
        smoke(options, Path(temporary))


if __name__ == "__main__":
    main()
