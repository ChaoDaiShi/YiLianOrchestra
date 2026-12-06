from datetime import datetime

from fastapi.testclient import TestClient
import pytest
from orchestra.api import create_app
from orchestra.assistant import turn
from orchestra.traffic import parse_amap_route


NOW = datetime.fromisoformat("2026-12-05T20:00:00+08:00")


def test_order_draft_asks_for_shipping_before_confirm():
    incomplete = turn("帮我下单2盒茶叶，单价38元，商家茶叶店", None, NOW)
    assert incomplete["action"] is None and "运费" in incomplete["text"]
    completed = turn("运费6元，链接 https://example.com/checkout", incomplete["draft"], NOW)
    assert completed["action"]["kind"] == "order"
    assert completed["action"]["data"]["total_minor"] == 8200


def test_new_purchase_starts_a_new_review_and_edits_keep_its_details():
    first = turn("帮我下单2盒茶叶，单价38元，运费6元，商家茶叶店，链接 https://example.com/tea", None, NOW)
    second = turn("我要购买1瓶果汁，单价12元，商家果汁店", first["draft"], NOW)
    assert second["action"] is None and "运费" in second["text"]
    edited = turn("改成3瓶，包邮", second["draft"], NOW)
    assert edited["action"]["data"] == {
        "title": "果汁", "merchant": "果汁店", "quantity": 3, "unit_minor": 1200,
        "shipping_minor": 0, "total_minor": 3600, "checkout_url": None,
    }


@pytest.mark.parametrize("query", [
    "现在开车从天府广场到成都东站大概多久？",
    "天府广场到成都东站现在堵不堵？",
    "从天府广场到成都东站的实时路况，城市：成都",
])
def test_chat_routes_natural_driving_queries_to_the_same_live_provider(monkeypatch, query):
    calls = []

    def driving(origin, destination, city):
        calls.append((origin, destination, city))
        return {"minutes": 21, "distance_meters": 5400, "coverage_meters": 580,
                "slow_meters": 480, "roads": ["甲路"], "fetched_at": NOW.isoformat(),
                "navigation": "https://uri.amap.com/navigation"}

    monkeypatch.setattr("orchestra.traffic.driving", driving)
    answer = turn(query, None, NOW)
    assert answer["action"]["kind"] == "traffic_refresh"
    refreshed = turn(answer["action"]["data"]["query"], answer["draft"], NOW)
    assert "当前驾车预计 21 分钟" in refreshed["text"]
    assert calls == [("天府广场", "成都东站", "成都" if "城市" in query else "")] * 2


def test_persist_payment_pending_and_replay(tmp_path):
    payload = dict(title="茶叶", merchant="测试店", quantity=2, unit_minor=3800,
                   shipping_minor=600, total_minor=8200, checkout_url="https://example.com/checkout")
    with TestClient(create_app(f"sqlite:///{tmp_path / 'orders.db'}")) as c:
        identity = c.post("/v1/sessions", json={"display_name":"qa"}, headers={"Idempotency-Key":"identity"}).json()
        headers = {"Authorization":"Bearer " + identity["token"], "Idempotency-Key":"order"}
        wrong = c.post("/v1/assistant/orders", json={**payload, "total_minor":8100}, headers=headers)
        assert wrong.status_code == 422
        response = c.post("/v1/assistant/orders", json=payload, headers=headers)
        assert response.status_code == 201, response.text
        order = response.json()
        assert order["status"] == "awaiting_merchant"
        assert c.post("/v1/assistant/orders", json=payload, headers=headers).json()["id"] == order["id"]
        other = c.post("/v1/assistant/orders", json={**payload, "quantity":1, "total_minor":4400}, headers=headers)
        assert other.status_code == 409
        outsider = c.post("/v1/sessions", json={"display_name":"guest"}, headers={"Idempotency-Key":"guest"}).json()
        foreign = {"Authorization":"Bearer " + outsider["token"], "Idempotency-Key":"report-foreign"}
        endpoint = "/v1/assistant/orders/" + order["id"] + "/report"
        assert c.get("/v1/assistant/orders",headers=foreign).json() == []
        assert c.post(endpoint, json={}, headers=foreign).status_code == 404
        reported = c.post(endpoint, json={"merchant_ref":"user-reported"}, headers={**headers,"Idempotency-Key":"status"})
        assert reported.status_code == 200 and reported.json()["status"] == "merchant_reported"


def test_amap_route_reduces_actual_reported_conditions():
    route = parse_amap_route({"status":"1","route":{"paths":[{
        "distance":"5400","cost":{"duration":"1260"},"steps":[{
            "road_name":"甲路","tmcs":[{"tmc_status":"拥堵","tmc_distance":"480"},{"tmc_status":"畅通","tmc_distance":"100"}],
        }],
    }]}}, NOW)
    assert route["minutes"] == 21 and route["slow_meters"] == 480
    assert route["coverage_meters"] == 580
