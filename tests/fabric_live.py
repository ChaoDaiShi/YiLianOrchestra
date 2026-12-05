"""Acceptance against the packaged Fabric API and scheduling container."""
import argparse
from datetime import UTC, datetime, timedelta
import json
from pathlib import Path
import time
from uuid import uuid4

from android_offline import seek, tap
from android_smoke import Device
from live_collaboration import call


def verify(options):
    base = options.base
    suffix = uuid4().hex[:6]

    def session(name):
        return call(base, "POST", "/v1/sessions", {"display_name": name + suffix}, expected=201)["token"]

    owner = session("发起人")
    guest = session("网页成员")
    goal = call(base, "POST", "/v1/goals", {"title": "联合验收 " + suffix}, token=owner, expected=201)
    goal_path = "/v1/goals/" + goal["id"]
    call(base, "POST", goal_path + "/join", {"expected_revision": 0, "invite_code": goal["invite_code"]}, token=guest)

    device = Device(options.adb, options.serial) if options.adb else None
    if device:
        device.start()
        tap(device, "目标")
        if "设置协作身份" in [node.get("text") for node in device.nodes()]:
            tap(device, "设置协作身份")
            device.input("FabricPhone" + suffix)
            tap(device, "创建身份")
        tap(device, "加入协作")
        device.input(goal["id"], "目标 ID")
        device.input(goal["invite_code"], "邀请码")
        tap(device, "加入目标")
        seek(device, "返回")
        tap(device, "返回")
    else:
        phone = session("测试成员")
        call(base, "POST", goal_path + "/join", {"expected_revision": 0, "invite_code": goal["invite_code"]}, token=phone)

    now = datetime.now(UTC)
    run = call(base, "POST", "/v1/workflow-runs", {
        "goal_id": goal["id"], "definition": {"id": "collaboration.activity", "version": 1},
        "inputs": {"window_start": (now + timedelta(hours=4)).isoformat(), "duration_min": 60,
                   "activity_ref": suffix, "deadline_at": (now + timedelta(hours=12)).isoformat()},
    }, token=owner, expected=201)
    path = "/v1/workflow-runs/" + run["run_id"]

    def latest():
        return call(base, "GET", path, token=owner)

    def command(action, token=owner, expected=200, **fields):
        return call(base, "POST", path + "/" + action, {"expected_revision": latest()["run_revision"], **fields},
                    token=token, expected=expected)

    for token in (owner, guest):
        command("evaluations/assess", token, acceptable=True)
    if device:
        tap(device, "流程")
        if "允许本机评估" in [n.get("text") for n in device.nodes()]:
            tap(device, "允许本机评估", scroll=True)
        else:
            tap(device, "取回工作流", scroll=True)
        seek(device, "评估候选时间", scroll=True)
        tap(device, "提交本机评估", scroll=True)
    else:
        command("evaluations/assess", phone, acceptable=True)

    for _ in range(25):
        state = latest()
        prompts = [node for node in state["nodes"] if node.get("approval_id")]
        if prompts:
            break
        time.sleep(1)
    assert prompts, state
    if device:
        # The bound, authenticated Android device already sent its evidence.
        timeline = call(base, "GET", path + "/events", token=owner)["events"]
        assert any(event["payload"].get("execution_key") for event in timeline)
        print("PASS Android device evaluated privately, submitted ACK and evidence", flush=True)
        if options.handoff:
            Path(options.handoff).write_text(json.dumps({"owner": owner, "guest": guest,
                "goal_id": goal["id"], "run_id": run["run_id"]}), encoding="utf8")
    approval = prompts[0]
    vote = "approvals/" + approval["approval_id"] + "/votes"
    for token in (owner, guest):
        command(vote, token, decision="approved", effect_digest=approval["effect_digest"])
    if device:
        tap(device, "取回工作流", scroll=True)
        tap(device, "批准工作流安排", scroll=True)
        for _ in range(12):
            if latest()["signals"]:
                break
            time.sleep(1)
    else:
        command(vote, phone, decision="approved", effect_digest=approval["effect_digest"])
    command("signals", expected=202, signal_id=str(uuid4()), kind="activity.completed", correlation=suffix, impact_keys=[])
    assert latest()["state"] == "SUCCEEDED" and latest()["outputs"]["completion"]["verify"]["evidence_ref"]
    print("PASS three independent sessions approved and finished the same workflow", flush=True)

    template_id = "test.timer." + suffix
    timer_goal = call(base, "POST", "/v1/goals", {"title": "计时验收 " + suffix}, token=owner, expected=201)
    call(base, "POST", "/v1/workflow-definitions", {
        "dsl_version": "1.0", "id": template_id, "definition_version": 1, "title": "持久等待验收",
        "authority": "shared", "entry": "wait", "inputs": {"deadline": {"type": "timestamp", "visibility": "shared"}},
        "outputs": {}, "nodes": [{"id": "wait", "kind": "wait", "mode": "until", "until": {"input": "deadline"}}], "edges": [],
    }, token=owner, expected=201)
    timer = call(base, "POST", "/v1/workflow-runs", {
        "goal_id": timer_goal["id"], "definition": {"id": template_id, "version": 1},
        "inputs": {"deadline": (datetime.now(UTC) + timedelta(seconds=4)).isoformat()},
    }, token=owner, expected=201)
    assert timer["state"] == "WAITING"
    for _ in range(12):
        time.sleep(1)
        settled = call(base, "GET", "/v1/workflow-runs/" + timer["run_id"], token=owner)
        if settled["state"] == "SUCCEEDED":
            print("PASS independent worker resumed a persisted timer", flush=True)
            break
    else:
        raise AssertionError(settled)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8184")
    parser.add_argument("--adb")
    parser.add_argument("--serial", default="emulator-5556")
    parser.add_argument("--handoff")
    verify(parser.parse_args())
