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
            "version": client.get("/openapi.json").json()["info"]["version"],
        }


def test_build_info_reports_unstamped_sources(monkeypatch, tmp_path):
    monkeypatch.delenv("ORCHESTRA_BUILD_SHA", raising=False)
    monkeypatch.setenv("ORCHESTRA_MODE", "development")
    with TestClient(create_app(f"sqlite:///{tmp_path / 'source.sqlite3'}")) as client:
        info = client.get("/v1/build-info").json()
        assert info["commit_sha"] is None
        assert info["environment"] == "development"
