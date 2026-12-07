"""Verify an actual AMap response and a reloaded Fabric run against an isolated production API."""
from argparse import ArgumentParser
from json import dumps
from uuid import uuid4

from live_collaboration import call


def verify(base):
    build = call(base, "GET", "/v1/build-info")
    assert build["environment"] == "production", build
    account = {"handle": "p0-map-" + uuid4().hex[:16], "password": uuid4().hex}
    author = call(base, "POST", "/v1/accounts/register", {**account, "display_name": "路线验收"}, expected=201)
    token = author["token"]
    assert call(base, "GET", "/v1/workflow-runs", token=token) == []
    definitions = call(base, "GET", "/v1/workflow-definitions", token=token)
    definition = next(row for row in definitions if row["id"] == "spending.compare" and row["definition_version"] == 2)
    assert definition["availability"]["status"] == "available", definition["availability"]

    goal = call(base, "POST", "/v1/goals", {"title": "路线和报价读回验收"}, token=token, expected=201)
    run = call(base, "POST", "/v1/workflow-runs", {
        "goal_id": goal["id"], "definition": {"id": "spending.compare", "version": 2},
        "inputs": {
            "intent": dumps({"offers": [{"name": "报价 A", "price_minor": 4350},
                                        {"name": "报价 B", "price_minor": 2650}]}),
            "origin": "30.6586,104.0647", "destination": "30.6452,104.0387",
            "budget_minor": 3000, "currency": "CNY",
        },
    }, token=token, expected=201)
    assert run["state"] == "SUCCEEDED", run
    costs = run["outputs"]["ranking"]
    assert [(row["price_minor"], row["within_budget"]) for row in costs] == [(2650, True), (4350, False)]
    route_node = next(row for row in run["nodes"] if row["node_id"] == "route")
    assert route_node["receipt_kind"] == "PROVIDER_OBSERVED", route_node
    route = route_node["outputs"]["route"]
    assert route["status"] == "available" and route["provider"] == "高德地图", route
    assert route["distance_meters"] > 0 and route["duration_min"] > 0 and route["fetched_at"], route
    login = call(base, "POST", "/v1/accounts/login", {**account, "device_name": "路线读回"})
    stored = call(base, "GET", f"/v1/workflow-runs/{run['run_id']}", token=login["token"])
    assert stored == run
    print(f"PASS AMap PROVIDER_OBSERVED {route['distance_meters']} m / {route['duration_min']} min "
          f"at {route['fetched_at']}; request, ranking, receipt and route recovered from the API; SHA {build['commit_sha']}")


if __name__ == "__main__":
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True, help="URL of the isolated test API with an AMap adapter configured")
    verify(parser.parse_args().base.rstrip("/"))
