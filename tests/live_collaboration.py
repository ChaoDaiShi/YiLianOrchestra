"""Live contract check for a local YiLian ORCHESTRA server."""
import argparse
import json
import urllib.error
import urllib.request
import uuid


def call(base, method, path, body=None, *, token=None, key=None, expected=200):
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if method == "POST":
        headers["Content-Type"] = "application/json"
        headers["Idempotency-Key"] = key or str(uuid.uuid4())
    data = json.dumps(body).encode("utf-8") if body is not None else None
    request = urllib.request.Request(base + path, data, headers, method=method)
    try:
        response = urllib.request.urlopen(request, timeout=20)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        body = response.read()
        assert response.code == expected, (
            f"{method} {path}: expected {expected}, received {response.code}: {body[:400]!r}"
        )
        return json.loads(body)


def verify(base, reopen=None):
    assert call(base, "GET", "/health")["status"] == "ok"
    suffix = uuid.uuid4().hex[:6]
    accounts = [
        call(base, "POST", "/v1/sessions", {"display_name": f"验收{i}-{suffix}"}, expected=201)
        for i in range(1, 5)
    ]
    tokens = [account["token"] for account in accounts]
    title = {"title": f"周末活动 {suffix}"}
    create_key = str(uuid.uuid4())
    goal = call(base, "POST", "/v1/goals", title, token=tokens[0], key=create_key, expected=201)
    path = "/v1/goals/" + goal["id"]
    replay = call(base, "POST", "/v1/goals", title, token=tokens[0], key=create_key, expected=201)
    assert replay["id"] == goal["id"]
    call(base, "POST", "/v1/goals", {"title": "另一个标题"}, token=tokens[0], key=create_key, expected=409)
    call(base, "GET", path, expected=401)
    call(base, "GET", path, token=tokens[3], expected=404)
    invite = goal["invite_code"]

    for token in tokens[1:3]:
        guest = call(
            base, "POST", path + "/join",
            {"invite_code": invite, "expected_revision": 0}, token=token,
        )
        assert guest["invite_code"] is None
    goal = call(base, "GET", path, token=tokens[0])
    assert len(goal["participants"]) == 3

    def command(kind, actor=0, expected=200, **fields):
        nonlocal goal
        result = call(
            base, "POST", path + "/" + kind,
            {"expected_revision": goal["revision"], **fields}, token=tokens[actor], expected=expected,
        )
        if expected == 200:
            goal = result
        return result

    def slot(hour):
        return {
            "start_at": f"2027-01-09T{hour:02}:00:00+08:00",
            "end_at": f"2027-01-09T{hour + 1:02}:00:00+08:00",
        }

    command("plan", actor=1, expected=403, slots=[slot(9), slot(13)])
    first_revision = goal["revision"]
    command("plan", slots=[slot(9), slot(13)])
    assert goal["status"] == "PROPOSED" and goal["plan_revision"] == 1
    first, retained = [item["id"] for item in goal["candidates"]]
    call(
        base, "POST", path + "/evaluate",
        {"expected_revision": first_revision, "candidate_id": first, "acceptable": True},
        token=tokens[0], expected=409,
    )
    command("evaluate", actor=1, candidate_id=first, acceptable=False)
    owner_view = call(base, "GET", path, token=tokens[0])
    first_view = next(item for item in owner_view["candidates"] if item["id"] == first)
    assert first_view["my_evaluation"] is None and first_view["rejected_count"] == 1
    command("approve", expected=409, candidate_id=first)
    for actor in range(3):
        command("evaluate", actor=actor, candidate_id=first, acceptable=True)
        command("evaluate", actor=actor, candidate_id=retained, acceptable=True)
    for actor in range(3):
        command("approve", actor=actor, candidate_id=first)
    assert goal["status"] == "APPROVED" and goal["active_candidate_id"] == first
    command("events", candidate_id=first, reason="场馆关闭")
    assert goal["status"] == "REPLANNING"
    command("plan", slots=[slot(16), slot(18)])
    assert goal["status"] == "PROPOSED" and goal["plan_revision"] == 2
    preserved = next(item for item in goal["candidates"] if item["id"] == retained)
    assert not preserved["invalidated"] and preserved["accepted_count"] == 3
    assert preserved["approval_count"] == 0
    for actor in range(3):
        command("approve", actor=actor, candidate_id=retained)
    assert goal["status"] == "APPROVED" and goal["active_candidate_id"] == retained
    command("receipt", note="现场活动已完成", candidate_id=retained)
    guest_view = call(base, "GET", path, token=tokens[1])
    assert guest_view["status"] == "COMPLETED"
    assert guest_view["receipt"]["candidate_id"] == retained
    assert guest_view["receipt"]["note"] == "现场活动已完成"
    print(f"PASS {goal['id']} | three participants | two plan revisions | receipt read back")
    if reopen:
        reopen.write_text(json.dumps({"id": goal["id"], "token": tokens[1]}, indent=2))


def check_reopen(base, source):
    fixture = json.loads(source.read_text(encoding="utf-8"))
    goal = call(base, "GET", "/v1/goals/" + fixture["id"], token=fixture["token"])
    assert goal["status"] == "COMPLETED"
    assert goal["receipt"]["note"] == "现场活动已完成"
    assert len(goal["participants"]) == 3 and goal["plan_revision"] == 2
    print("PASS completed goal and receipt were recovered on the first read")

if __name__ == "__main__":
    from pathlib import Path
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="http://127.0.0.1:8174")
    persistence = parser.add_mutually_exclusive_group()
    persistence.add_argument("--reopen", type=Path, help="Write ephemeral credentials for restart check")
    persistence.add_argument("--check-reopen", type=Path, help="Read the saved receipt after a database restart")
    args = parser.parse_args()
    if args.check_reopen:
        check_reopen(args.base.rstrip("/"), args.check_reopen)
    else:
        verify(args.base.rstrip("/"), args.reopen)
