from fastapi.testclient import TestClient

from orchestra.api import create_app


def test_build_info_identifies_the_running_candidate(monkeypatch, tmp_path):
    sha = "63a853d52487f99ea6ce53848454529a2534f0fe"
    monkeypatch.setenv("ORCHESTRA_BUILD_SHA", sha)
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    app = create_app(f"sqlite:///{tmp_path / 'candidate.sqlite3'}")
    with TestClient(app) as client:
        response = client.get("/v1/build-info")
        assert response.status_code == 200
        assert response.json() == {
            "commit_sha": sha,
            "environment": "production",
            "version": "1.4.0",
            "protocol": {"min": 1, "max": 1},
        }
        assert client.get("/openapi.json").json()["info"]["version"] == "1.4.0"


def test_build_info_reports_unstamped_sources(monkeypatch, tmp_path):
    monkeypatch.delenv("ORCHESTRA_BUILD_SHA", raising=False)
    monkeypatch.setenv("ORCHESTRA_MODE", "development")
    with TestClient(create_app(f"sqlite:///{tmp_path / 'source.sqlite3'}")) as client:
        info = client.get("/v1/build-info").json()
        assert info["commit_sha"] is None
        assert info["environment"] == "development"


def test_test_environment_uses_production_account_rules(monkeypatch, tmp_path):
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    monkeypatch.setenv("ORCHESTRA_BUILD_ENV", "test")
    with TestClient(create_app(f"sqlite:///{tmp_path / 'test.sqlite3'}")) as client:
        assert client.get("/v1/build-info").json()["environment"] == "test"
        assert client.get("/v1/accounts/config").json()["mode"] == "production"


def test_explicit_incompatible_protocol_is_rejected_before_execution(tmp_path):
    with TestClient(create_app(f"sqlite:///{tmp_path / 'protocol.sqlite3'}")) as client:
        for headers in ({}, {"X-Orchestra-Protocol": "1"}):
            assert client.get("/v1/accounts/config", headers=headers).status_code == 200
        headers = {"X-Orchestra-Protocol": "2"}
        assert client.post("/v1/goals", headers=headers, json={"title": "blocked"}).status_code == 426
        assert client.get("/v1/build-info", headers=headers).status_code == 200


def test_readiness_checks_database_on_running_app(tmp_path):
    with TestClient(create_app(f"sqlite:///{tmp_path / 'ready.sqlite3'}")) as client:
        assert client.get("/ready").json() == {"status": "ready", "database": "available"}
