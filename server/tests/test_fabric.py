from datetime import UTC, datetime, timedelta
import uuid

from fastapi.testclient import TestClient

from orchestra.api import create_app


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
        assert read()["signals"] == [{"kind": "activity.completed", "correlation": "weekend"}]
        complete = mutate("signals", signal_id=str(uuid.uuid4()), kind="activity.completed", correlation="weekend", impact_keys=[])
        assert complete.status_code == 202, complete.text
        final = read()
        assert final["state"] == "SUCCEEDED"
        assert final["outputs"]["completion"]["verify"]["evidence_ref"]
        timeline = client.get("/v1/" + rid + "/events", headers={"Authorization": "Bearer " + owner}).json()["events"]
        assert sum(event["payload"].get("execution_key") == dispatch["execution_key"] for event in timeline) == 1


def test_consumption_and_travel_templates(tmp_path):
    with TestClient(create_app(f"sqlite:///{tmp_path / 'scenarios.db'}")) as client:
        token = post(client, "sessions", {"display_name": "自测"}).json()["token"]
        common = {"origin": "30.65,104.06", "destination": "30.66,104.08", "budget_minor": 3500}
        for name, inputs, expected_output in (
            ("spending.compare", {**common, "currency": "CNY", "intent": '{"offers":[{"name":"午餐","price_minor":1600}]}'}, "ranking"),
            ("travel.weekend", common, "itinerary"),
        ):
            goal = post(client, "goals", {"title": name}, token).json()
            result = post(client, "workflow-runs", {"goal_id": goal["id"], "definition": {"id": name, "version": 1}, "inputs": inputs}, token)
            assert result.status_code == 201, result.text
            assert result.json()["state"] == "SUCCEEDED" and result.json()["outputs"][expected_output]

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
