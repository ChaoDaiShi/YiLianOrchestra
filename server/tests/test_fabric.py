from datetime import UTC, datetime, timedelta
import uuid

from fastapi.testclient import TestClient

from orchestra.api import create_app
from orchestra import traffic
from orchestra.fabric import capabilities, engine, storage


def post(client, path, data, token=None, key=None):
    headers = {"Idempotency-Key": key or str(uuid.uuid4())}
    if token:
        headers["Authorization"] = "Bearer " + token
    return client.post("/v1/" + path, json=data, headers=headers)


def test_fabric_approval_wait_signal_restart(tmp_path):
    url = f"sqlite:///{tmp_path / 'fabric.db'}"
    with TestClient(create_app(url)) as client:
        owner = post(client, "sessions", {"display_name": "发起人"}).json()["token"]
        guest = post(client, "sessions", {"display_name": "成员"}).json()["token"]
        goal = post(client, "goals", {"title": "周末"}, owner).json()
        assert post(client, f"goals/{goal['id']}/join", {"expected_revision": 0, "invite_code": goal["invite_code"]}, guest).status_code == 200
        assert client.get("/v1/workflow-definitions", headers={"Authorization": "Bearer " + owner}).status_code == 200
        now = datetime.now(UTC)
        request = {
            "goal_id": goal["id"], "definition": {"id": "collaboration.activity", "version": 1},
            "inputs": {"window_start": (now + timedelta(hours=1)).isoformat(), "duration_min": 60,
                       "activity_ref": "weekend", "deadline_at": (now + timedelta(days=1)).isoformat()},
        }
        created = post(client, "workflow-runs", request, owner, "fabric-create")
        assert created.status_code == 201, created.text
        state = created.json()
        assert state["state"] == "WAITING"
        assert post(client, "workflow-runs", request, owner, "fabric-create").json()["run_id"] == state["run_id"]
    with TestClient(create_app(url)) as client:
        resumed = client.get("/v1/workflow-runs/" + state["run_id"], headers={"Authorization": "Bearer " + guest})
        assert resumed.status_code == 200
        assert resumed.json()["nodes"] == state["nodes"]

        rid = "workflow-runs/" + state["run_id"]
        def read(token=owner):
            return client.get("/v1/" + rid, headers={"Authorization": "Bearer " + token}).json()

        def mutate(path, token=owner, **fields):
            return post(client, rid + "/" + path, {"expected_revision": read()["run_revision"], **fields}, token)

        guest_reply = mutate("evaluations/assess", guest, acceptable=True)
        assert guest_reply.status_code == 200
        contents = read()
        trigger = str(uuid.uuid4())
        assert mutate("signals", signal_id=trigger, kind="member.availability.changed", correlation="weekend",
                      impact_keys=["member.availability.changed"]).status_code == 202
        preview = mutate("repair-previews", signal_id=trigger, base_graph_revision=1).json()
        assert "plan" in preview["retained"] and "assess" in preview["affected"]
        assert mutate("repairs", preview_id=preview["preview_id"], base_graph_revision=1).status_code == 200
        updated = read()
        nodes = {node["node_id"]: node for node in updated["nodes"]}
        assert updated["graph_revision"] == 2 and nodes["assess"]["node_epoch"] == 2
        assert nodes["plan"]["node_epoch"] == 1
        assert nodes["plan"]["outputs"] == next(node["outputs"] for node in contents["nodes"] if node["node_id"] == "plan")

        device_id = str(uuid.uuid4())
        device = f"devices/{device_id}/dispatches"
        bound = post(client, "devices", {"device_id": device_id, "capabilities": ["local.schedule.evaluate@1"]}, owner)
        assert bound.status_code == 201
        assert client.get("/v1/" + device, headers={"Authorization": "Bearer " + guest}).status_code == 404
        dispatch = client.get("/v1/" + device, headers={"Authorization": "Bearer " + owner}).json()["dispatches"][0]
        path = device + "/" + dispatch["dispatch_id"]
        common = {key: dispatch[key] for key in (
            "protocol_version", "run_id", "dispatch_id", "device_id", "graph_revision",
            "node_id", "node_epoch", "attempt", "execution_key",
        )}
        stamp = datetime.now(UTC).isoformat()
        acknowledged = post(client, path + "/ack", {**common, "kind": "ack", "message_id": str(uuid.uuid4()), "accepted_at": stamp}, owner)
        assert acknowledged.status_code == 200, acknowledged.text
        pending = str(uuid.uuid4())
        receipt = post(client, path + "/evidence", {
            "id": pending, "execution_key": dispatch["execution_key"], "run_id": state["run_id"],
            "kind": "DEVICE_OBSERVED", "summary": {"operation": "local.schedule.evaluate@1"}, "observed_at": stamp,
        }, owner)
        assert receipt.status_code == 201, receipt.text
        result = {**common, "message_id": str(uuid.uuid4()), "kind": "result", "status": "succeeded",
                  "finished_at": stamp, "outputs": {"acceptable": True}, "evidence_refs": [pending]}
        first = post(client, path + "/result", result, owner, "fabric-device-result")
        assert first.status_code == 200, first.text
        assert post(client, path + "/result", result, owner, "fabric-device-result").json() == first.json()
        assert mutate("evaluations/assess", guest, acceptable=True).status_code == 200
        approval = next(node for node in read()["nodes"] if "approval_id" in node)
        vote_path = "approvals/" + approval["approval_id"] + "/votes"
        for voter in (owner, guest):
            reply = mutate(vote_path, voter, decision="approved", effect_digest=approval["effect_digest"])
            assert reply.status_code == 200, reply.text
        confirmed = read()
        assert confirmed["signals"] == [{"kind": "activity.completed", "correlation": "weekend"}]
        confirmation = next(node["outputs"] for node in confirmed["nodes"] if node["node_id"] == "share")
        assert confirmation["kind"] == "INTERNAL_CONFIRMATION"
        assert next(node for node in confirmed["nodes"] if node["node_id"] == "share")["receipt_kind"] == "INTERNAL_CONFIRMATION"
        report_id = str(uuid.uuid4())
        complete = mutate("signals", signal_id=report_id, kind="activity.completed", correlation="weekend", impact_keys=[])
        assert complete.status_code == 202, complete.text
        final = read()
        assert final["state"] == "SUCCEEDED"
        assert final["outputs"]["completion"]["verify"] == {"kind": "USER_REPORTED", "evidence_ref": report_id}
        assert next(node for node in final["nodes"] if node["node_id"] == "verify")["receipt_kind"] == "USER_REPORTED"
        timeline = client.get("/v1/" + rid + "/events", headers={"Authorization": "Bearer " + owner}).json()["events"]
        assert sum(event["payload"].get("execution_key") == dispatch["execution_key"] for event in timeline) == 1


def test_consumption_and_travel_remain_usable_without_road_data(tmp_path, monkeypatch):
    monkeypatch.delenv("FABRIC_AMAP_KEY", raising=False)
    monkeypatch.delenv("FABRIC_AMAP_KEY_FILE", raising=False)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'scenarios.db'}")) as client:
        token = post(client, "sessions", {"display_name": "自测"}).json()["token"]
        common = {"origin": "30.65,104.06", "destination": "30.66,104.08", "budget_minor": 3500}
        for name, inputs, expected_output in (
            ("spending.compare", {**common, "currency": "CNY", "intent": '{"offers":[{"name":"午餐","price_minor":1600}]}'}, "ranking"),
            ("travel.weekend", common, "itinerary"),
        ):
            goal = post(client, "goals", {"title": name}, token).json()
            result = post(client, "workflow-runs", {"goal_id": goal["id"], "definition": {"id": name, "version": 2}, "inputs": inputs}, token)
            assert result.status_code == 201, result.text
            state = result.json()
            assert state["state"] == "SUCCEEDED" and state["outputs"][expected_output]
            queried = next(node["outputs"] for node in state["nodes"] if node["node_id"] == "route")
            assert set(queried) == {"route"}
            assert queried["route"]["status"] == "unavailable"
            assert next(node for node in state["nodes"] if node["node_id"] == "route")["status"] == "UNAVAILABLE"
            assert "reason" in queried["route"]
            assert "duration_min" not in queried["route"] and "distance_km" not in queried["route"]
            if name == "travel.weekend":
                assert state["outputs"]["itinerary"]["state"] == "待补路线"


def test_provider_failure_yields_a_route_without_invented_values(monkeypatch):
    def unavailable(*args):
        raise TimeoutError

    monkeypatch.setattr(traffic, "driving", unavailable)
    route = capabilities.invoke("cloud.travel.driving_route@1", {
        "origin": "成都市天府广场", "destination": "成都市火车东站",
    }, {}, datetime.now(UTC))["route"]
    assert route == {"status": "unavailable", "reason": "高德地图暂未返回可用的驾车路线。"}


def test_travel_workflow_uses_provider_distance_and_query_time(tmp_path, monkeypatch):
    requested = []

    def reply(path, params, key):
        requested.append((path, params))
        if path == "/v3/geocode/geo":
            return {"geocodes": [{"location": "104.06,30.65"}]}
        return {"route": {"paths": [{"distance": "9525", "cost": {"duration": "1240"}}]}}

    monkeypatch.setenv("FABRIC_AMAP_KEY", "unit-test")
    monkeypatch.delenv("FABRIC_AMAP_KEY_FILE", raising=False)
    monkeypatch.setattr(traffic, "request_amap", reply)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'qualified-route.db'}")) as client:
        token = post(client, "sessions", {"display_name": "路线验收"}).json()["token"]
        goal = post(client, "goals", {"title": "公开地点行程"}, token).json()
        before = datetime.now(UTC)
        result = post(client, "workflow-runs", {
            "goal_id": goal["id"], "definition": {"id": "travel.weekend", "version": 2},
            "inputs": {"origin": "成都市天府广场", "destination": "30.66,104.08", "budget_minor": 3500},
        }, token)
        assert result.status_code == 201, result.text
        route = result.json()["outputs"]["itinerary"]["route"]
        assert route["status"] == "available" and route["provider"] == "高德地图"
        assert route["distance_meters"] == 9525 and route["duration_min"] == 21
        assert before <= datetime.fromisoformat(route["fetched_at"]) <= datetime.now(UTC)
        assert route["navigation"].startswith("https://uri.amap.com/navigation?")
        assert requested[0] == ("/v3/geocode/geo", {"address": "成都市天府广场"})
        assert requested[1][0] == "/v5/direction/driving"
        assert requested[1][1]["destination"] == "104.080000,30.660000"


def test_legacy_departure_is_readable_and_cannot_dispatch_an_old_estimate(tmp_path):
    app = create_app(f"sqlite:///{tmp_path / 'legacy-departure.db'}")
    with TestClient(app) as client:
        session = post(client, "sessions", {"display_name": "历史工作流验收"}).json()
        token = session["token"]
        headers = {"Authorization": "Bearer " + token}
        goal = post(client, "goals", {"title": "历史出发"}, token).json()
        now = datetime.now(UTC)
        inputs = {"origin": "30.65,104.06", "destination": "30.66,104.08", "route_ref": "old",
                  "deadline_at": engine.iso(now + timedelta(hours=1))}
        result = post(client, "workflow-runs", {
            "goal_id": goal["id"], "definition": {"id": "mobility.departure", "version": 1}, "inputs": inputs,
        }, token)
        assert result.status_code == 422, result.text
        assert result.json()["code"] == "RETIRED_DEFINITION"

        device_id = str(uuid.uuid4())
        assert post(client, "devices", {"device_id": device_id, "capabilities": ["local.notice.remind@1"],
                                        "notification_permission": True}, token).status_code == 201
        with app.state.session_factory.begin() as db:
            graph = storage.catalog(db)[("mobility.departure", 1)]
            actor = session["user_id"]
            state = engine.make_run(graph, inputs, actor, [actor], goal["id"])
            historical = {"feasible": True, "depart_at": engine.iso(now - timedelta(seconds=1)),
                          "route": {"basis": "坐标直线估算，按 25 km/h 换算"}}
            state["nodes"]["route"].update(status="SUCCEEDED", outputs=historical)
            state["nodes"]["check"].update(status="SUCCEEDED", outcome="ready", outputs={})
            state["nodes"]["wait_time"].update(status="WAITING", expires_at=historical["depart_at"])
            state["state"] = "WAITING"
            row = storage.Run(id=state["run_id"], goal_id=goal["id"])
            storage.save(row, state)
            db.add(row)

        path = "/v1/workflow-runs/" + state["run_id"]
        read = client.get(path, headers=headers)
        assert read.status_code == 200, read.text
        assert next(n for n in read.json()["nodes"] if n["node_id"] == "route")["outputs"] == historical
        storage.tick(app.state.session_factory)
        assert client.get(f"/v1/devices/{device_id}/dispatches", headers=headers).json()["dispatches"] == []
        settled = client.get(path, headers=headers).json()
        assert settled["state"] == "BLOCKED"
        assert next(n for n in settled["nodes"] if n["node_id"] == "remind")["status"] == "SKIPPED"


def test_already_dispatched_legacy_notice_requires_a_preexisting_ack():
    now = datetime.now(UTC)
    graph = {"id": "mobility.departure", "definition_version": 1, "nodes": [{"id": "remind"}]}
    run = engine.make_run(graph, {}, "owner", ["owner"], "goal")
    node = {"id": "remind", "capability": "local.notice.remind@1"}
    item = run["nodes"][node["id"]]
    item.update(status="DISPATCHED", created_at=engine.iso(now), expires_at=engine.iso(now + timedelta(minutes=15)),
                args={"message": "已到建议出发时间"}, subjects=["owner"])
    assert engine.pending(run, node, "owner", "device", now) is None
    item.update(status="ACKNOWLEDGED", dispatches={"owner": {"device_id": "device", "dispatch_id": "accepted"}})
    assert engine.pending(run, node, "owner", "device", now)["dispatch_id"] == "accepted"


def test_device_notice_success_requires_observation_for_its_dispatch(tmp_path):
    app = create_app(f"sqlite:///{tmp_path / 'notice-proof.db'}")
    with TestClient(app) as client:
        session = post(client, "sessions", {"display_name": "设备回执验收"}).json()
        token = session["token"]
        headers = {"Authorization": "Bearer " + token}
        device_id = str(uuid.uuid4())
        assert post(client, "devices", {"device_id": device_id, "capabilities": ["local.notice.remind@1"],
                                        "notification_permission": True}, token).status_code == 201
        goal = post(client, "goals", {"title": "设备提醒"}, token).json()
        arrival = datetime.now(UTC) + timedelta(hours=2)
        started = post(client, "workflow-runs", {"goal_id": goal["id"],
                       "definition": {"id": "mobility.departure", "version": 2},
                       "inputs": {"arrival_at": arrival.isoformat(), "journey_min": 30, "buffer_min": 15}}, token)
        assert started.status_code == 201, started.text
        run_id = started.json()["run_id"]
        with app.state.session_factory.begin() as db:
            row, state = storage.current(db, run_id, session["user_id"], lock=True)
            engine.advance(state, storage.registry(), storage.catalog(db), arrival - timedelta(minutes=45))
            storage.save(row, state)

        inbox = f"/v1/devices/{device_id}/dispatches"
        dispatch = client.get(inbox, headers=headers).json()["dispatches"][0]
        path = inbox.removeprefix("/v1/") + "/" + dispatch["dispatch_id"]
        wire = {key: dispatch[key] for key in ("protocol_version", "run_id", "dispatch_id", "device_id",
                                                "graph_revision", "node_id", "node_epoch", "attempt", "execution_key")}
        now = datetime.now(UTC).isoformat()
        assert post(client, path + "/ack", {**wire, "kind": "ack", "message_id": str(uuid.uuid4()),
                                          "accepted_at": now}, token).status_code == 200
        result = {**wire, "kind": "result", "status": "succeeded", "message_id": str(uuid.uuid4()),
                  "finished_at": now, "outputs": {"receipt_ref": dispatch["dispatch_id"]}, "evidence_refs": []}
        assert post(client, path + "/result", result, token).status_code == 422
        report = {"id": str(uuid.uuid4()), "run_id": run_id, "execution_key": dispatch["execution_key"],
                  "kind": "USER_REPORTED", "summary": {"operation": "local.notice.remind@1"}, "observed_at": now}
        assert post(client, path + "/evidence", report, token).status_code == 201
        assert post(client, path + "/result", {**result, "evidence_refs": [report["id"]]}, token).status_code == 422
        observation = {**report, "id": str(uuid.uuid4()), "kind": "SYSTEM_ACCEPTED"}
        assert post(client, path + "/evidence", observation, token).status_code == 201
        result["evidence_refs"] = [observation["id"]]
        false_ref = {**result, "outputs": {"receipt_ref": str(uuid.uuid4())}}
        assert post(client, path + "/result", false_ref, token).status_code == 422
        assert post(client, path + "/result", result, token).status_code == 200
        stored = client.get("/v1/workflow-runs/" + run_id, headers=headers).json()
        reminder = next(node for node in stored["nodes"] if node["node_id"] == "remind")
        assert reminder["receipt_kind"] == "SYSTEM_ACCEPTED"

def test_natural_language_draft_does_not_create_runs(tmp_path, monkeypatch):
    monkeypatch.delenv("FABRIC_OLLAMA_URL", raising=False)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'draft.db'}")) as client:
        token = post(client, "sessions", {"display_name": "意图验收"}).json()["token"]
        response = post(client, "workflow-drafts", {"intent": "比较午餐，预算 35.50 元"}, token)
        assert response.status_code == 200, response.text
        data = response.json()
        assert data["source"] == "rules" and data["definition"]["id"] == "spending.compare"
        assert data["inputs"] == {"budget_minor": 3550, "currency": "CNY"}
        assert set(data["missing"]) == {"intent", "origin", "destination"}
        assert client.get("/v1/workflow-runs", headers={"Authorization": "Bearer " + token}).json() == []


def test_workflow_draft_uses_explicit_options_and_does_not_choose_among_multiple_goals(tmp_path, monkeypatch):
    monkeypatch.delenv("FABRIC_OLLAMA_URL", raising=False)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'own-input.db'}")) as client:
        token = post(client, "sessions", {"display_name": "自定义输入验收"}).json()["token"]
        request = post(client, "workflow-drafts", {"intent": "比较A4纸16元、和顺再生纸14.5元，预算20元"}, token)
        assert request.status_code == 200, request.text
        draft = request.json()
        assert draft["inputs"]["intent"] == "比较A4纸16元、和顺再生纸14.5元，预算20元"
        assert draft["missing"] == ["destination", "origin"]
        goal = post(client, "goals", {"title": "打印资料采购"}, token).json()
        started = post(client, "workflow-runs", {
            "goal_id": goal["id"], "definition": draft["definition"],
            "inputs": {**draft["inputs"], "origin": "23.1,113.3", "destination": "23.2,113.4"},
        }, token)
        assert started.status_code == 201, started.text
        assert [row["name"] for row in started.json()["outputs"]["ranking"]] == ["和顺再生纸", "A4纸"]
        other = post(client, "workflow-drafts", {"intent": "规划旅行，同时组织活动，预算1200元"}, token)
        assert other.status_code == 422
        assert "先选" in other.json()["detail"]


def test_new_departure_workflow_requires_real_timing_and_waits_until_computed_start(tmp_path, monkeypatch):
    monkeypatch.delenv("FABRIC_OLLAMA_URL", raising=False)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'departure.db'}")) as client:
        token = post(client, "sessions", {"display_name": "出发工作流"}).json()["token"]
        assert post(client, "devices", {"device_id": str(uuid.uuid4()), "capabilities": ["local.notice.remind@1"],
                                        "notification_permission": True}, token).status_code == 201
        goal = post(client, "goals", {"title": "去档案馆取资料"}, token).json()
        draft = post(client, "workflow-drafts", {"intent": "设置出发提醒，车程约45分钟，提前留15分钟"}, token).json()
        assert draft["definition"] == {"id": "mobility.departure", "version": 2}
        assert draft["inputs"] == {"journey_min": 45, "buffer_min": 15}
        assert draft["missing"] == ["arrival_at"]
        arrival = (datetime.now(UTC) + timedelta(hours=3)).replace(microsecond=0)
        response = post(client, "workflow-runs", {"goal_id": goal["id"], "definition": draft["definition"],
                         "inputs": {**draft["inputs"], "arrival_at": arrival.isoformat()}}, token)
        assert response.status_code == 201, response.text
        nodes = {item["node_id"]: item for item in response.json()["nodes"]}
        assert nodes["wait_time"]["status"] == "WAITING"
        assert nodes["depart"]["outputs"]["depart_at"] == (arrival - timedelta(hours=1)).isoformat()
