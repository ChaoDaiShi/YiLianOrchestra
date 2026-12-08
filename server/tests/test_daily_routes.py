from uuid import uuid4

from fastapi.testclient import TestClient

from orchestra.api import create_app
from orchestra import traffic


def test_daily_routes_preserve_provider_results_and_unavailable_modes(tmp_path, monkeypatch):
    monkeypatch.setattr(traffic, "amap_key", lambda: "isolated-adapter-test")

    def call(path, arguments, _key):
        assert arguments["origin"] == "116.400000,39.900000"
        assert arguments["destination"] == "116.410000,39.910000"
        if path.endswith("/walking"):
            return {"route": {"paths": [{"distance": "970", "cost": {"duration": "601"}}]}}
        if path.endswith("/bicycling"):
            return {"route": {"paths": []}}
        raise AssertionError(path)

    monkeypatch.setattr(traffic, "request_amap", call)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'daily.db'}")) as client:
        auth = client.post("/v1/accounts/register", json={
            "handle": "daily_" + uuid4().hex[:20], "display_name": "Route contract", "password": uuid4().hex,
        }).json()
        payload = {"origin": "116.40,39.90", "destination": "116.41,39.91", "modes": ["walking", "bicycling"]}
        assert client.post("/v1/daily/routes", json=payload).status_code == 401
        response = client.post("/v1/daily/routes", json=payload, headers={"Authorization": "Bearer " + auth["token"]})
        assert response.status_code == 200
        first, second = response.json()["routes"]
        assert first["minutes"] == 11 and first["distance_meters"] == 970
        assert first["status"] == "available" and first["navigation"].startswith("https://uri.amap.com/")
        assert second["status"] == "unavailable" and "minutes" not in second
