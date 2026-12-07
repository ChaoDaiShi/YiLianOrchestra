from os import environ

from fastapi.testclient import TestClient

from orchestra.api import create_app

from test_taskbridge import API, account, auth, new_device, payload


def start_lookup(client):
    owner = auth(account(client, "原位查找测试账号")["token"])
    device = new_device(client, owner)
    agent = auth(device["token"])
    result = client.post(API + "/tasks", json=payload(device["id"]), headers=owner)
    assert result.status_code == 201, result.text
    owner_task = f"{API}/tasks/{result.json()['id']}"
    worker_task = f"{API}/worker/tasks/{result.json()['id']}"
    job = client.post(API + "/worker/claim", headers=agent).json()["job"]
    assert job["kind"] == "lookup"
    return owner, agent, owner_task, worker_task, job


def test_owner_can_repeat_lookup_after_explicit_local_file_handoff(tmp_path):
    database = environ.get("TEST_DATABASE_URL") or f"sqlite:///{tmp_path / 'retry.db'}"
    with TestClient(create_app(database)) as client:
        owner, agent, owner_task, worker_task, job = start_lookup(client)
        old_lease = {"lease": job["lease"]}
        missed = client.post(worker_task + "/candidates", headers=agent, json={**old_lease, "candidates": []})
        assert missed.status_code == 200, missed.text
        task = missed.json()
        assert task["status"] == "FAILED" and task["can_retry_lookup"]

        rev = task["revision"]
        retry = owner_task + "/retry-lookup"
        stranger = auth(account(client, "另一个账号")["token"])
        assert client.post(retry, headers=stranger, json={"expected_revision": rev}).status_code == 404
        assert client.post(retry, headers=owner, json={"expected_revision": rev - 1}).status_code == 409
        requeued = client.post(retry, headers=owner, json={"expected_revision": rev})
        assert requeued.status_code == 200, requeued.text
        assert requeued.json()["id"] == task["id"]
        assert requeued.json()["status"] == "CREATED"
        assert requeued.json()["revision"] == rev + 1
        assert requeued.json()["error"] is None
        assert not requeued.json()["can_retry_lookup"]
        assert client.post(retry, headers=owner, json={"expected_revision": rev}).status_code == 409
        assert client.post(worker_task + "/candidates", headers=agent,
                           json={**old_lease, "candidates": []}).status_code == 409

        next_job = client.post(API + "/worker/claim", headers=agent).json()["job"]
        assert next_job["id"] == job["id"] and next_job["lease"] != job["lease"]
        result = client.post(worker_task + "/candidates", headers=agent, json={
            "lease": next_job["lease"],
            "candidates": [{"path": "已复制/CampusScene.blend", "size_bytes": 150, "sha256": "a" * 64}],
        })
        assert result.status_code == 200, result.text
        assert result.json()["status"] == "APPROVAL_REQUIRED"
        assert not result.json()["can_retry_lookup"]
        assert client.post(API + "/worker/claim", headers=agent).json()["job"] is None


def test_lookup_error_cannot_enter_file_handoff_path(tmp_path):
    database = f"sqlite:///{tmp_path / 'lookup-failure.db'}"
    with TestClient(create_app(database)) as client:
        owner, agent, owner_task, worker_task, job = start_lookup(client)
        result = client.post(worker_task + "/candidates", headers=agent, json={
            "lease": job["lease"], "candidates": [], "error": "FILESYSTEM_ERROR",
        })
        assert result.status_code == 200, result.text
        assert result.json()["status"] == "FAILED"
        assert not result.json()["can_retry_lookup"]
        refused = client.post(owner_task + "/retry-lookup", headers=owner,
                              json={"expected_revision": result.json()["revision"]})
        assert refused.status_code == 409
