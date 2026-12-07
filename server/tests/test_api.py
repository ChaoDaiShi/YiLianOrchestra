from concurrent.futures import ThreadPoolExecutor
from os import environ
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient


def create_client(database_url):
    from orchestra.api import create_app

    return TestClient(create_app(database_url))


@pytest.fixture
def database_url(tmp_path):
    return environ.get("TEST_DATABASE_URL") or f"sqlite:///{tmp_path / 'orchestra.db'}"


def post(client, path, body, user=None, key=None):
    headers = {"Idempotency-Key": key or str(uuid4())}
    if user:
        headers["Authorization"] = f"Bearer {user['token']}"
    return client.post(f"/v1/{path}", json=body, headers=headers)


def success(response, status=200):
    assert response.status_code == status, response.text
    return response.json()


def read(client, path, user):
    return client.get(f"/v1/{path}", headers={"Authorization": f"Bearer {user['token']}"})


def account(client, name):
    return success(post(client, "sessions", {"display_name": name}), 201)


def command(client, route, goal, user, **body):
    return post(client, f"goals/{goal['id']}/{route}", {"expected_revision": goal["revision"], **body}, user)


def new_goal(client, owner):
    return success(post(client, "goals", {"title": "周末活动"}, owner), 201)


def join(client, goal, member):
    return post(client, f"goals/{goal['id']}/join", {"expected_revision": 0, "invite_code": goal["invite_code"]}, member)


def slot(start_hour):
    return {
        "start_at": f"2026-12-06T{start_hour:02d}:00:00+08:00",
        "end_at": f"2026-12-06T{start_hour + 1:02d}:00:00+08:00",
    }


def candidate(goal, candidate_id):
    return next(item for item in goal["candidates"] if item["id"] == candidate_id)


def test_health_auth_and_sessions_survive_restart(database_url):
    with create_client(database_url) as client:
        assert success(client.get("/health")) == {"status": "ok"}
        assert client.get("/v1/goals").status_code == 401
        assert client.post("/v1/sessions", json={"display_name": "林一"}).status_code == 422
        key = str(uuid4())
        user = success(post(client, "sessions", {"display_name": "林一"}, key=key), 201)
        assert set(user) == {"user_id", "display_name", "token"}
        assert post(client, "sessions", {"display_name": "新名"}, key=key).status_code == 409
        assert post(client, "sessions", {"display_name": " 林一 "}, key=key).status_code == 409
        goal_key = str(uuid4())
        goal = success(post(client, "goals", {"title": "新目标"}, user, goal_key), 201)
    with create_client(database_url) as client:
        assert success(post(client, "sessions", {"display_name": "林一"}, key=key), 201) == user
        assert success(read(client, f"goals/{goal['id']}", user)) == goal
        assert success(post(client, "goals", {"title": "新目标"}, user, goal_key), 201) == goal


def test_three_people_can_replan_and_record_a_receipt(database_url):
    with create_client(database_url) as client:
        owner = account(client, "林一")
        member = account(client, "周二")
        third = account(client, "许三")
        goal = new_goal(client, owner)
        path = f"goals/{goal['id']}"
        assert goal["status"] == "CREATED" and goal["revision"] == 1 and goal["plan_revision"] == 0
        assert success(read(client, "goals", member)) == []
        assert read(client, path, member).status_code == 404
        assert command(client, "join", goal, member, invite_code="wrong").status_code == 404
        assert success(join(client, goal, member))["invite_code"] is None
        assert success(join(client, goal, third))["invite_code"] is None
        assert len(success(read(client, "goals", third))) == 1
        goal = success(read(client, path, owner))
        assert [person["role"] for person in goal["participants"]] == ["owner", "member", "member"]
        assert command(client, "plan", goal, member, slots=[slot(9), slot(11)]).status_code == 403
        assert command(client, "plan", goal, owner, slots=[slot(9), slot(9)]).status_code == 422
        numeric_slot = {"start_at": 1796526000, "end_at": 1796529600}
        assert command(client, "plan", goal, owner, slots=[slot(9), numeric_slot]).status_code == 422
        goal = success(command(client, "plan", goal, owner, slots=[slot(9), slot(11)]))
        assert goal["status"] == "PROPOSED" and goal["plan_revision"] == 1
        discarded, retained = [item["id"] for item in goal["candidates"]]
        assert command(client, "approve", goal, owner, candidate_id=retained).status_code == 409

        key = str(uuid4())
        payload = {"expected_revision": goal["revision"], "candidate_id": discarded, "acceptable": False}
        vote = success(post(client, f"{path}/evaluate", payload, member, key))
        assert candidate(vote, discarded)["my_evaluation"] is False
        assert candidate(vote, discarded)["rejected_count"] == 1
        assert candidate(success(read(client, path, owner)), discarded)["my_evaluation"] is None
        assert post(client, f"{path}/evaluate", {**payload, "acceptable": True}, member, key).status_code == 409
        assert post(client, f"{path}/evaluate", payload, third).status_code == 409
        assert success(post(client, f"{path}/evaluate", payload, member, key)) == vote

        extra_private_input = {"expected_revision": vote["revision"], "candidate_id": retained, "acceptable": True, "busy_windows": [slot(9)]}
        assert post(client, f"{path}/evaluate", extra_private_input, third).status_code == 422
        goal = vote
        for user in (owner, member, third):
            goal = success(command(client, "evaluate", goal, user, candidate_id=retained, acceptable=True))
        goal = success(command(client, "approve", goal, owner, candidate_id=retained))
        goal = success(command(client, "events", goal, owner, candidate_id=discarded, reason="场地时间变化"))
        assert goal["status"] == "REPLANNING" and candidate(goal, discarded)["invalidated"]
        goal = success(command(client, "plan", goal, owner, slots=[slot(14)]))
        assert goal["plan_revision"] == 2 and candidate(goal, retained)["accepted_count"] == 3
        assert candidate(goal, retained)["approval_count"] == 0
        replacement = next(item["id"] for item in goal["candidates"] if item["id"] not in {discarded, retained})

        for user in (owner, member, third):
            goal = success(command(client, "approve", goal, user, candidate_id=retained))
        assert goal["status"] == "APPROVED" and goal["active_candidate_id"] == retained
        goal = success(command(client, "events", goal, owner, candidate_id=replacement, reason="备用场地关闭"))
        assert goal["status"] == "APPROVED" and goal["active_candidate_id"] == retained
        assert command(client, "receipt", goal, member, candidate_id=retained, note="完成").status_code == 403
        assert command(client, "receipt", goal, owner, candidate_id=discarded, note="完成").status_code == 409
        goal = success(command(client, "receipt", goal, owner, candidate_id=retained, note="本次活动已完成"))
        assert goal["status"] == "COMPLETED"
        assert goal["receipt"]["actor_id"] == owner["user_id"]
        assert goal["receipt"]["candidate_id"] == retained
        assert goal["receipt"]["note"] == "本次活动已完成"
        assert goal["receipt"]["kind"] == "USER_REPORTED"
        assert goal["events"][-1]["description"] == goal["receipt"]["note"]
        member_view = success(read(client, path, member))
        assert member_view["receipt"] == goal["receipt"] and member_view["invite_code"] is None

    with create_client(database_url) as client:
        assert success(read(client, path, member)) == member_view


def test_plans_freeze_participation_at_first_vote_and_can_lose_the_active_candidate(database_url):
    with create_client(database_url) as client:
        owner = account(client, "林一")
        member = account(client, "周二")
        late = account(client, "许三")
        goal = new_goal(client, owner)
        goal = success(command(client, "plan", goal, owner, slots=[slot(9), slot(11)]))
        goal = success(join(client, goal, member))
        chosen = goal["candidates"][0]["id"]
        goal = success(command(client, "evaluate", goal, owner, candidate_id=chosen, acceptable=True))
        owner_goal = success(read(client, f"goals/{goal['id']}", owner))
        assert join(client, owner_goal, late).status_code == 409
        for user in (member,):
            goal = success(command(client, "evaluate", goal, user, candidate_id=chosen, acceptable=True))
        for user in (owner, member):
            goal = success(command(client, "approve", goal, user, candidate_id=chosen))
        assert goal["status"] == "APPROVED"
        goal = success(command(client, "events", goal, owner, candidate_id=chosen, reason="原场地取消"))
        assert goal["status"] == "REPLANNING" and goal["active_candidate_id"] is None
        assert command(client, "receipt", goal, owner, candidate_id=chosen, note="完成").status_code == 409


def test_concurrent_updates_use_revision_and_idempotency(database_url):
    with create_client(database_url) as client:
        owner = account(client, "林一")
        member = account(client, "周二")
        goal = new_goal(client, owner)
        goal = success(join(client, goal, member))
        goal = success(command(client, "plan", goal, owner, slots=[slot(9), slot(11)]))
        path = f"goals/{goal['id']}/evaluate"
        body = {
            "expected_revision": goal["revision"],
            "candidate_id": goal["candidates"][0]["id"],
            "acceptable": True,
        }
        key = str(uuid4())

        with ThreadPoolExecutor(max_workers=3) as pool:
            first = pool.submit(post, client, path, body, owner, key)
            replay = pool.submit(post, client, path, body, owner, key)
            other = pool.submit(post, client, path, body, member)
        responses = [first.result(), replay.result(), other.result()]
        assert responses[0].status_code == responses[1].status_code
        assert responses[0].json() == responses[1].json()
        assert {responses[0].status_code, responses[2].status_code} == {200, 409}
        snapshot = success(read(client, f"goals/{goal['id']}", owner))
        assert snapshot["revision"] == goal["revision"] + 1
        assert snapshot["candidates"][0]["accepted_count"] == 1
