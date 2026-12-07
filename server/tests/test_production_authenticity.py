from datetime import UTC, datetime, timedelta, timezone
from uuid import uuid4

from fastapi.testclient import TestClient

from orchestra.api import create_app
from orchestra import deepseek
from orchestra.fabric import capabilities, engine, storage


def account(client, handle):
    response = client.post("/v1/accounts/register", json={
        "handle": handle, "display_name": handle, "password": "test-password-for-isolated-db",
    })
    assert response.status_code == 201, response.text
    return {"Authorization": "Bearer " + response.json()["token"]}


def post(client, path, headers, body):
    return client.post("/v1/" + path, headers={**headers, "Idempotency-Key": str(uuid4())}, json=body)


def test_clean_production_account_has_no_personal_rows_and_keeps_public_knowledge(tmp_path, monkeypatch):
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    app = create_app(f"sqlite:///{tmp_path / 'clean.db'}")
    with TestClient(app) as client:
        actor = account(client, "fresh-install")
        for path in ("goals", "workflow-runs", "assistant/orders", "taskbridge/devices", "taskbridge/tasks"):
            response = client.get("/v1/" + path, headers=actor)
            assert response.status_code == 200, response.text
            assert response.json() == []
        for path in ("personal-model/sync", "life-twin/summary-sync"):
            response = client.get("/v1/" + path, headers=actor)
            assert response.status_code == 200, response.text
            assert response.json()["revision"] == 0
        library = client.get("/v1/lifeatlas/knowledge")
        assert library.status_code == 200, library.text
        assert any(article["availability"] == "available" for article in library.json()["items"])


def test_production_catalog_excludes_examples_and_rechecks_actor_grant_and_dependencies(tmp_path, monkeypatch):
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    monkeypatch.delenv("FABRIC_AMAP_KEY", raising=False)
    monkeypatch.delenv("FABRIC_AMAP_KEY_FILE", raising=False)
    app = create_app(f"sqlite:///{tmp_path / 'workflow.db'}")
    with TestClient(app) as client:
        actor = account(client, "workflow-owner")
        other = account(client, "other-owner")

        def catalog(headers):
            return {(row["id"], row["definition_version"]): row["availability"] for row in
                    client.get("/v1/workflow-definitions", headers=headers).json()}

        initial = catalog(actor)
        assert ("schedule.daily", 1) not in initial
        assert ("mobility.departure", 1) not in initial
        assert ("spending.compare", 1) not in initial
        assert initial[("spending.compare", 2)]["status"] == "limited"
        assert "FABRIC_AMAP_KEY" in initial[("spending.compare", 2)]["reason"]
        assert initial[("mobility.departure", 2)]["status"] == "unavailable"
        goal = post(client, "goals", actor, {"title": "用户明确请求的提醒"}).json()
        start = {"goal_id": goal["id"], "definition": {"id": "mobility.departure", "version": 2},
                 "inputs": {"arrival_at": (datetime.now(UTC) + timedelta(hours=2)).isoformat(),
                            "journey_min": 30, "buffer_min": 15}}
        device_id = str(uuid4())
        assert post(client, "devices", actor, {"device_id": str(uuid4()),
                    "capabilities": ["local.notice.remind@1"]}).status_code == 422
        assert post(client, "devices", other, {"device_id": device_id,
                    "capabilities": ["local.notice.remind@1"], "notification_permission": True}).status_code == 201
        rejected = post(client, "workflow-runs", actor, start)
        assert rejected.status_code == 422 and rejected.json()["code"] == "WORKFLOW_UNAVAILABLE"
        assert client.get("/v1/workflow-runs", headers=actor).json() == []
        assert post(client, "workflow-drafts", actor, {"intent": "设置出发提醒"}).status_code == 422

        graph = storage.read(storage.CONTRACTS / "examples" / "01-schedule.daily.json")
        assert post(client, "workflow-definitions", actor, graph).status_code == 403
        owner_device = str(uuid4())
        assert post(client, "devices", actor, {"device_id": owner_device,
                    "capabilities": ["local.notice.remind@1"], "notification_permission": True}).status_code == 201
        assert catalog(actor)[("mobility.departure", 2)]["status"] == "available"
        admitted = post(client, "workflow-runs", actor, start)
        assert admitted.status_code == 201, admitted.text
        assert admitted.json()["state"] == "WAITING"
    restored = create_app(f"sqlite:///{tmp_path / 'workflow.db'}")
    with TestClient(restored) as client:
        persisted = client.get("/v1/workflow-runs", headers=actor).json()
        assert len(persisted) == 1 and persisted[0]["run_id"] == admitted.json()["run_id"]
        run_id = persisted[0]["run_id"]
        with restored.state.session_factory.begin() as db:
            row = db.get(storage.Run, run_id)
            row, state = storage.current(db, run_id, row.payload["owner"])
            owner_id = state["owner"]
            due = datetime.fromisoformat(start["inputs"]["arrival_at"]) - timedelta(minutes=45)
            engine.advance(state, storage.registry(), storage.catalog(db), due,
                           grants=storage.device_grants(db, [owner_id]))
            storage.save(row, state.copy())
        inbox = f"devices/{owner_device}/dispatches"
        dispatch = client.get(f"/v1/{inbox}", headers=actor).json()["dispatches"][0]
        path = f"{inbox}/{dispatch['dispatch_id']}"
        wire = {key: dispatch[key] for key in ("protocol_version", "run_id", "dispatch_id", "device_id",
                "graph_revision", "node_id", "node_epoch", "attempt", "execution_key")}
        stamp = due.isoformat()
        ack = {**wire, "kind": "ack", "message_id": str(uuid4()), "accepted_at": stamp}
        assert post(client, path + "/ack", actor, ack).status_code == 200
        result = {**wire, "kind": "result", "message_id": str(uuid4()), "status": "succeeded", "finished_at": stamp,
                  "outputs": {"receipt_ref": dispatch["dispatch_id"]}, "evidence_refs": []}
        assert post(client, path + "/result", actor, result).status_code == 422
        evidence = {"id": str(uuid4()), "kind": "USER_REPORTED", "run_id": run_id,
                    "execution_key": dispatch["execution_key"], "observed_at": stamp,
                    "summary": {"operation": "local.notice.remind@1"}}
        assert post(client, path + "/evidence", actor, evidence).status_code == 201
        result["evidence_refs"] = [evidence["id"]]
        assert post(client, path + "/result", actor, result).status_code == 422
        read_back = client.get(f"/v1/workflow-runs/{run_id}", headers=actor).json()
        remind = next(node for node in read_back["nodes"] if node["node_id"] == "remind")
        assert remind["status"] == "ACKNOWLEDGED" and "receipt_kind" not in remind


def test_sqlite_worker_wakes_for_offset_datetime_and_persists_dispatch(tmp_path):
    app = create_app(f"sqlite:///{tmp_path / 'worker-offset.db'}")
    with TestClient(app) as client:
        owner = account(client, "offset-owner")
        goal_id = post(client, "goals", owner, {"title": "有时区的提醒"}).json()["id"]
        device_id = str(uuid4())
        assert post(client, "devices", owner, {"device_id": device_id,
                    "capabilities": ["local.notice.remind@1"], "notification_permission": True}).status_code == 201
        now = datetime.now(UTC)
        offset = timezone(timedelta(hours=8))
        with app.state.session_factory.begin() as db:
            goal = client.get(f"/v1/goals/{goal_id}", headers=owner).json()
            actor = goal["participants"][0]["id"]
            catalog = storage.catalog(db)
            graph = catalog[("mobility.departure", 2)]
            arrival = (now + timedelta(minutes=44)).astimezone(offset)
            state = engine.make_run(graph, {"arrival_at": arrival.isoformat(), "journey_min": 30, "buffer_min": 15},
                                    actor, [actor], goal_id)
            engine.advance(state, storage.registry(), catalog, now - timedelta(minutes=2),
                           grants=storage.device_grants(db, [actor]))
            assert state["nodes"]["wait_time"]["status"] == "WAITING"
            row = storage.Run(id=state["run_id"], goal_id=goal_id)
            storage.save(row, state)
            db.add(row)
        storage.tick(app.state.session_factory)
        dispatches = client.get(f"/v1/devices/{device_id}/dispatches", headers=owner).json()["dispatches"]
        assert [dispatch["node_id"] for dispatch in dispatches] == ["remind"]


def test_model_output_cannot_supply_personal_fields_for_a_draft(tmp_path, monkeypatch):
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    monkeypatch.setenv("FABRIC_DEEPSEEK_KEY_FILE", str(tmp_path / "configured.key"))
    (tmp_path / "configured.key").write_text("test-key", encoding="utf-8")
    monkeypatch.setattr(deepseek, "rewrite", lambda _: {"normalized": "明日上午11点提醒我购买一辆自行车",
                                                       "reply": "我已经为你保存了提醒"})
    with TestClient(create_app(f"sqlite:///{tmp_path / 'models.db'}")) as client:
        actor = account(client, "model-owner")
        response = client.post("/v1/assistant/turn", headers=actor, json={
            "text": "协助我想一下", "now": datetime.now(UTC).isoformat(), "use_model": True,
        })
        assert response.status_code == 200, response.text
        body = response.json()
        assert body["action"] is None and body["draft"] is None
        assert "自行车" not in body["text"] and "已经为你保存" not in body["text"]


def test_missing_adapter_cannot_be_advertised_as_runnable(tmp_path, monkeypatch):
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    monkeypatch.delitem(capabilities.ADAPTERS, "cloud.travel.driving_route@1")
    with TestClient(create_app(f"sqlite:///{tmp_path / 'adapter.db'}")) as client:
        actor = account(client, "adapter-owner")
        catalog = client.get("/v1/workflow-definitions", headers=actor).json()
        entries = {row["id"]: row["availability"] for row in catalog}
        assert entries["spending.compare"]["status"] == "unavailable"
        assert entries["travel.weekend"]["status"] == "unavailable"


def test_production_taskbridge_requires_advertised_executor_and_reads_back_real_state(tmp_path, monkeypatch):
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    with TestClient(create_app(f"sqlite:///{tmp_path / 'bridge.db'}")) as client:
        actor = account(client, "computer-owner")
        code = client.post("/v1/taskbridge/pairings", headers=actor, json={"kind": "windows"}).json()["code"]
        reply = client.post("/v1/taskbridge/devices/pair", json={"code": code, "name": "验收设备"})
        assert reply.status_code == 201
        device = reply.json()
        task = {"request_id": str(uuid4()), "device_id": device["id"], "filename": "evidence.blend"}
        assert client.post("/v1/taskbridge/tasks", headers=actor, json=task).status_code == 409
        assert client.get("/v1/taskbridge/tasks", headers=actor).json() == []
        worker = {"Authorization": "Bearer " + device["token"]}
        report = {"capabilities": {"platform": "windows", "agent_version": "test", "actions": ["blend.lookup"]}}
        claim = "/v1/taskbridge/worker/claim"
        assert client.post(claim, headers=worker, json=report).json() == {"job": None}
        queued = client.post("/v1/taskbridge/tasks", headers=actor, json=task)
        assert queued.status_code == 201 and queued.json()["status"] == "CREATED"
        job = client.post(claim, headers=worker, json=report).json()["job"]
        assert job["kind"] == "lookup" and queued.json()["id"] == job["id"]
        candidate = {"path": "evidence.blend", "sha256": "a" * 64, "size_bytes": 101}
        assert client.post("/v1/taskbridge/worker/tasks/" + job["id"] + "/candidates",
                           headers=worker, json={"lease": job["lease"], "candidates": [candidate]}).status_code == 200
        path = "/v1/taskbridge/tasks/" + job["id"]
        located = client.get(path, headers=actor).json()
        assert located["status"] == "APPROVAL_REQUIRED" and located["receipt"] is None
        approval = {"candidate_id": located["candidates"][0]["id"], "frame": 1, "expected_revision": located["revision"]}
        response = client.post(path + "/approve", headers=actor, json=approval)
        assert response.status_code == 409 and "Blender" in response.json()["detail"]
        assert client.get(path, headers=actor).json() == located
