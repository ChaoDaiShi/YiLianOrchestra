from uuid import uuid4

from fastapi.testclient import TestClient

from orchestra.api import create_app


def bearer(token):
    return {"Authorization": f"Bearer {token}"}


def signup(client, handle="new_user", **extra):
    return client.post("/v1/accounts/register", json={
        "handle": handle, "password": "private long passphrase", "display_name": "新用户",
        "device_name": "测试设备", **extra,
    })


def test_production_account_sessions_rotate_and_revoke(tmp_path, monkeypatch):
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    url = f"sqlite:///{tmp_path / 'accounts.db'}"
    with TestClient(create_app(url)) as client:
        assert client.post("/v1/sessions", headers={"Idempotency-Key": str(uuid4())},
                           json={"display_name": "临时"}).status_code == 403
        created = signup(client)
        assert created.status_code == 201, created.text
        session = created.json()
        assert client.get("/v1/goals", headers=bearer(session["token"])).status_code == 200
        refresh = client.post("/v1/accounts/refresh", json={"refresh_token": session["refresh_token"]})
        assert refresh.status_code == 200, refresh.text
        current = refresh.json()
        assert current["token"] != session["token"] and current["session_id"] == session["session_id"]
        assert client.get("/v1/goals", headers=bearer(session["token"])).status_code == 401
        assert client.post("/v1/accounts/refresh", json={"refresh_token": session["refresh_token"]}).status_code == 401
        stranger = signup(client, "another_user").json()
        path = f"/v1/accounts/sessions/{current['session_id']}"
        assert client.delete(path, headers=bearer(stranger["token"])).status_code == 404
        assert client.delete(path, headers=bearer(current["token"])).status_code == 204
        assert client.get("/v1/goals", headers=bearer(current["token"])).status_code == 401


def test_trial_upgrade_preserves_shared_identity(tmp_path):
    with TestClient(create_app(f"sqlite:///{tmp_path / 'upgrade.db'}")) as client:
        dev = client.post("/v1/sessions", headers={"Idempotency-Key": str(uuid4())}, json={"display_name": "旧账号"}).json()
        credential = bearer(dev["token"])
        goal = client.post("/v1/goals", headers={**credential, "Idempotency-Key": str(uuid4())},
                           json={"title": "原有目标"})
        assert goal.status_code == 201
        result = client.post("/v1/accounts/register", headers=credential, json={
            "handle": "migrated_user", "password": "private long passphrase", "display_name": "正式账号",
            "device_name": "测试设备", "adopt_trial": True,
        })
        assert result.status_code == 201, result.text
        session = result.json()
        assert session["user_id"] == dev["user_id"]
        assert client.get("/v1/goals", headers=bearer(session["token"])).json()[0]["title"] == "原有目标"
        assert client.get("/v1/goals", headers=credential).status_code == 401


def test_model_quota_is_shared_and_account_scoped(tmp_path, monkeypatch):
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    monkeypatch.setenv("ORCHESTRA_MODEL_DAILY_LIMIT", "2")
    monkeypatch.setattr("orchestra.socialmirror.complete_json", lambda *args, **kwargs: {
        "clear_firm": "请确认交接时间。", "collaborative": "我们可以先确定交接时间。",
    })
    with TestClient(create_app(f"sqlite:///{tmp_path / 'quota.db'}")) as client:
        path = "/v1/socialmirror/suggestions"
        draft = {"draft": "请确认交接时间", "goal": "明确边界", "consent": True}
        assert client.post(path, json=draft).status_code == 401
        alice = bearer(signup(client, "quota_alice").json()["token"])
        bob = bearer(signup(client, "quota_bob").json()["token"])
        assert client.post(path, headers=alice, json=draft).status_code == 200
        turn = {"text": "查什么", "now": "2026-12-07T12:00:00+08:00", "use_model": True}
        monkeypatch.setattr("orchestra.deepseek.key", lambda: "test-configured")
        monkeypatch.setattr("orchestra.deepseek.rewrite", lambda *_: None)
        assert client.post("/v1/assistant/turn", headers=alice, json=turn).status_code == 200
        limit = client.post(path, headers=alice, json=draft)
        assert limit.status_code == 429 and int(limit.headers["Retry-After"]) > 0
        assert client.post(path, headers=bob, json=draft).status_code == 200


def test_recovery_revokes_old_sessions_and_rotates_code(tmp_path):
    with TestClient(create_app(f"sqlite:///{tmp_path / 'recovery.db'}")) as client:
        session = signup(client, "recovery_user").json()
        body = {"handle": "recovery_user", "recovery_code": session["recovery_code"],
                "password": "changed to a different secure passphrase", "device_name": "恢复设备"}
        recovery = client.post("/v1/accounts/recover", json=body)
        assert recovery.status_code == 200, recovery.text
        assert recovery.json()["recovery_code"] != body["recovery_code"]
        assert client.post("/v1/accounts/recover", json=body).status_code == 401
        assert client.get("/v1/goals", headers=bearer(session["token"])).status_code == 401


def test_account_export_and_deletion_do_not_expose_credentials(tmp_path):
    with TestClient(create_app(f"sqlite:///{tmp_path / 'privacy.db'}")) as client:
        invalid = client.post("/v1/accounts/register", json={
            "handle": "privacy_user", "display_name": "隐私验收", "password": "bad!example",
        })
        assert invalid.status_code == 422
        assert "bad!example" not in invalid.text
        session = signup(client, "privacy_user").json()
        auth = bearer(session["token"])
        export = client.get("/v1/accounts/export", headers=auth)
        assert export.status_code == 200
        assert export.json()["account"]["handle"] == "privacy_user"
        assert all(session[key] not in export.text for key in ("token", "refresh_token", "recovery_code"))
        removal = client.request("DELETE", "/v1/accounts/me", headers=auth, json={
            "password": "private long passphrase", "confirm": True,
        })
        assert removal.status_code == 204, removal.text
        assert client.get("/v1/accounts/export", headers=auth).status_code == 401
