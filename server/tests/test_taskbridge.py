import base64
import hashlib
import json
from os import environ
from pathlib import Path
import struct
from uuid import uuid4
import zlib

from fastapi.testclient import TestClient
from jsonschema import Draft202012Validator, FormatChecker

from orchestra.api import create_app
from orchestra import taskbridge


API = "/v1/taskbridge"


def auth(token):
    return {"Authorization": f"Bearer {token}"}


def account(client, name):
    response = client.post("/v1/sessions", headers={"Idempotency-Key": str(uuid4())}, json={"display_name": name})
    return response.json()


def new_device(client, owner):
    pairing = client.post(API + "/pairings", headers=owner, json={})
    assert pairing.status_code == 201, pairing.text
    registration = {"code": pairing.json()["code"], "name": "工作电脑"}
    response = client.post(API + "/devices/pair", json=registration)
    assert response.status_code == 201, response.text
    assert client.post(API + "/devices/pair", json=registration).status_code == 404
    return response.json()


def payload(device_id):
    return {"device_id": device_id, "filename": "CampusScene.blend", "size_bytes": 150, "request_id": str(uuid4())}


def test_presence_tracks_worker_without_status_probes_extending_it(tmp_path, monkeypatch):
    now = [1_000_000]
    monkeypatch.setattr(taskbridge, "clock", lambda: now[0])
    with TestClient(create_app(f"sqlite:///{tmp_path / 'presence.db'}")) as client:
        owner = auth(account(client, "操作者")["token"])
        paired = new_device(client, owner)
        worker = auth(paired["token"])
        path = API + "/worker/status"
        assert client.get(path, headers=owner).status_code == 401
        report = {"platform": "windows", "agent_version": "1.2.0", "directory_ready": True,
                  "actions": ["blend.lookup"]}
        assert client.post(API + "/worker/claim", headers=worker, json={"capabilities": report}).status_code == 200
        assert client.get(path, headers=worker).json()["execution"]["blend.lookup"]["state"] == "READY"
        task = client.post(API + "/tasks", headers=owner, json=payload(paired["id"])).json()
        claim = client.post(API + "/worker/claim", headers=worker, json={}).json()["job"]
        assert claim["id"] == task["id"]
        reading = client.get(API + "/devices", headers=owner).json()[0]
        assert reading["execution"]["blend.lookup"]["state"] == "BUSY"
        now[0] += taskbridge.PRESENCE_SECONDS + 1
        assert client.get(path, headers=worker).json()["online"] is False
        assert client.get(path, headers=worker).json()["execution"]["blend.lookup"]["state"] == "DEGRADED"
        lost = {**report, "directory_ready": False, "actions": []}
        assert client.post(API + "/worker/claim", headers=worker, json={"capabilities": lost}).json()["job"] is None
        view = client.get(path, headers=worker).json()
        assert view["online"] and view["execution"]["blend.lookup"]["state"] == "UNAVAILABLE"


def png():
    def chunk(name, data):
        raw = name + data
        return struct.pack("!I", len(data)) + raw + struct.pack("!I", zlib.crc32(raw))

    header = struct.pack("!IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(bytes(4))) + chunk(b"IEND", b"")


def locate(client, owner, worker, task):
    claim = client.post(API + "/worker/claim", headers=worker, json={}).json()["job"]
    assert claim["kind"] == "lookup" and claim["id"] == task["id"]
    assert client.post(API + "/worker/claim", headers=worker, json={}).json()["job"] == claim
    route = API + "/worker/tasks/" + task["id"]
    entries = [
        {"path": "项目A/CampusScene.blend", "size_bytes": 150, "sha256": "0" * 64},
        {"path": "项目B/CampusScene.blend", "size_bytes": 99, "sha256": "1" * 64},
    ]
    result = client.post(route + "/candidates", headers=worker, json={"lease": claim["lease"], "candidates": entries})
    assert result.status_code == 200, result.text
    task = result.json()
    assert task["status"] == "APPROVAL_REQUIRED" and len(task["candidates"]) == 2
    assert client.post(API + "/worker/claim", headers=worker, json={}).json()["job"] is None
    command = {"candidate_id": task["candidates"][0]["id"], "frame": 7, "expected_revision": task["revision"]}
    result = client.post(API + "/tasks/" + task["id"] + "/approve", headers=owner, json=command)
    assert result.status_code == 200, result.text
    job = client.post(API + "/worker/claim", headers=worker, json={}).json()["job"]
    assert job["kind"] == "render" and job["frame"] == 7
    assert job["selected"]["sha256"] == entries[0]["sha256"]
    return job, route, entries[0]


def test_device_capabilities_update_through_pairing_and_claim(tmp_path):
    database = f"sqlite:///{tmp_path / 'capabilities.db'}"
    capabilities = {"platform": "windows", "agent_version": "0.1.0", "blender_version": "4.5.3",
                    "actions": ["blend.lookup", "blend.render.preview"]}
    with TestClient(create_app(database)) as client:
        owner = auth(account(client, "操作者")["token"])
        code = client.post(API + "/pairings", json={}, headers=owner).json()["code"]
        response = client.post(API + "/devices/pair", json={
            "code": code, "name": "Windows", "capabilities": capabilities,
        })
        assert response.status_code == 201, response.text
        registration = response.json()
        assert client.get(API + "/devices", headers=owner).json()[0]["capabilities"] == capabilities

        report = {**capabilities, "blender_version": None, "actions": ["blend.lookup"]}
        endpoint = API + "/worker/claim"
        assert client.post(endpoint, json={"capabilities": report}, headers=owner).status_code == 401
        worker = auth(registration["token"])
        assert client.post(endpoint, json={"capabilities": report}, headers=worker).json() == {"job": None}
        assert client.post(endpoint, headers=worker).json() == {"job": None}

    with TestClient(create_app(database)) as client:
        assert client.get(API + "/devices", headers=owner).json()[0]["capabilities"] == report


def test_private_approval_and_verified_artifact_survive_restart(tmp_path):
    database = environ.get("TEST_DATABASE_URL") or f"sqlite:///{tmp_path / 'taskbridge.db'}"
    with TestClient(create_app(database)) as client:
        owner = auth(account(client, "操作者")["token"])
        stranger = auth(account(client, "其他账号")["token"])
        device = new_device(client, owner)
        worker = auth(device["token"])
        body = payload(device["id"])
        assert client.post(API + "/tasks", headers=stranger, json=body).status_code == 404
        created = client.post(API + "/tasks", headers=owner, json=body)
        assert created.status_code == 201, created.text
        task = created.json()
        assert task["status"] == "CREATED"
        assert client.post(API + "/tasks", headers=owner, json=body).json()["id"] == task["id"]
        job, route, source = locate(client, owner, worker, task)
        lease = {"lease": job["lease"]}
        assert client.post(route + "/result", headers=worker, json={**lease, "error": "提前回执"}).status_code == 409
        assert client.post(route + "/ack", headers=worker, json=lease).status_code == 200
        assert client.post(route + "/ack", headers=worker, json=lease).status_code == 200
        assert client.post(API + "/worker/claim", headers=worker, json={}).json()["job"] is None
        image = png()
        output = {"path": "项目A/preview.png", "sha256": hashlib.sha256(image).hexdigest(), "size_bytes": len(image),
                  "width": 1, "height": 1}
        body = {**lease, "receipt": {"source": source, "output": output, "exit_code": 0, "frame": 7},
                "artifact_base64": base64.b64encode(image).decode()}
        rejected = {**body, "artifact_base64": base64.b64encode(b"wrong").decode()}
        assert client.post(route + "/result", headers=worker, json=rejected).status_code == 422
        result = client.post(route + "/result", headers=worker, json=body)
        assert result.status_code == 200, result.text
        assert result.json()["status"] == "VERIFIED"
        schema = Path(__file__).resolve().parents[2] / "contracts/taskbridge/task.schema.json"
        contract = Draft202012Validator(json.loads(schema.read_text(encoding="utf-8")), format_checker=FormatChecker())
        contract.validate(result.json())
        assert client.post(route + "/result", headers=worker, json=body).json()["revision"] == result.json()["revision"]
        artifact = API + "/tasks/" + task["id"] + "/artifact"
    with TestClient(create_app(database)) as client:
        assert client.get(artifact, headers=stranger).status_code == 404
        result = client.get(artifact, headers=owner)
        assert result.content == image and result.headers["content-type"] == "image/png"


def test_account_continuation_and_device_revocation(tmp_path):
    with TestClient(create_app(f"sqlite:///{tmp_path / 'pair.db'}")) as client:
        actor = account(client, "连接者")
        owner = auth(actor["token"])
        device = new_device(client, owner)
        code = client.post(API + "/pairings", headers=owner, json={"kind": "account"}).json()["code"]
        assert client.post(API + "/devices/pair", json={"code": code, "name": "PC"}).status_code == 404
        assert client.post(API + "/account/pair", json={"code": code}).json() == actor
        task = client.post(API + "/tasks", headers=owner, json=payload(device["id"])).json()
        assert client.post(API + f"/devices/{device['id']}/revoke", headers=owner, json={}).status_code == 200
        assert client.get(API + f"/tasks/{task['id']}", headers=owner).json()["status"] == "CANCELLED"
        assert client.post(API + "/worker/claim", headers=auth(device["token"]), json={}).status_code == 401


def test_lost_acknowledged_execution_is_not_repeated(tmp_path, monkeypatch):
    now = 1796550000
    monkeypatch.setattr(taskbridge, "clock", lambda: now)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'lease.db'}")) as client:
        owner = auth(account(client, "操作者")["token"])
        device = new_device(client, owner)
        worker = auth(device["token"])
        task = client.post(API + "/tasks", headers=owner, json=payload(device["id"])).json()
        job, route, _ = locate(client, owner, worker, task)
        lease = {"lease": job["lease"]}
        assert client.post(route + "/ack", headers=worker, json=lease).status_code == 200

        now += taskbridge.LEASE_SECONDS + 1
        task = client.get(API + "/tasks/" + task["id"], headers=owner).json()
        assert task["status"] == "UNKNOWN"
        assert client.post(API + "/worker/claim", headers=worker, json={}).json()["job"] is None
        assert client.post(route + "/ack", headers=worker, json=lease).status_code == 409
        result = client.post(route + "/result", headers=worker, json={**lease, "error": "Windows 报告渲染中断"})
        assert result.json()["status"] == "FAILED"
