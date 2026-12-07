import gzip
import hashlib
import json
from datetime import UTC, datetime, timedelta
from io import BytesIO
from urllib.parse import parse_qs

import pytest
from fastapi.testclient import TestClient

from orchestra import cinema_live
from orchestra.api import create_app


NOW = datetime(2026, 12, 6, 9, 0, tzinfo=UTC)
ROOT = "/v1/cinema-live"
SCHEDULE = {
    "cinema_id": 8106,
    "standard_id": "51020201",
    "hall_name": "2号厅",
    "film_id": "9001",
    "film_name": "城市拾光",
    "show_time": "2026-12-06 19:15:00",
    "price": "33.05",
    "original_price": "41.20",
    "show_version_type": "国语 2D",
    "show_id": "fixture-001",
}


class Response(BytesIO):
    def __init__(self, rows, *, timestamp=NOW, code=200, compressed=False):
        body = json.dumps({"code": code, "msg": "", "time": int(timestamp.timestamp()), "data": rows}).encode()
        self.headers = {"Content-Encoding": "gzip"} if compressed else {}
        super().__init__(gzip.compress(body) if compressed else body)


@pytest.fixture
def client(monkeypatch, tmp_path):
    monkeypatch.setenv("YINGLEXING_APP_ID", "unit-partner")
    monkeypatch.setenv("YINGLEXING_APP_SECRET", "unit-test-only")
    monkeypatch.setattr(cinema_live, "now", lambda: NOW)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'cinema.db'}")) as client:
        yield client


def test_without_credentials_returns_unconfigured_without_network(client, monkeypatch):
    monkeypatch.delenv("YINGLEXING_APP_SECRET")

    def forbidden(*args, **kwargs):
        pytest.fail("requests must not be made when no partner credential is configured")

    monkeypatch.setattr(cinema_live, "urlopen", forbidden)
    result = client.get(ROOT + "/showtimes", params={"cinema_id": "51020201"})
    assert result.status_code == 200
    assert result.json()["status"] == "unconfigured"
    assert result.json()["items"] == []


def test_official_signed_form_normalizes_available_schedule(client, monkeypatch):
    def upstream(request, timeout):
        assert request.full_url == "https://api.yinglexing.com/openapi/getPlanList"
        assert request.get_method() == "POST"
        assert request.get_header("Content-type") == "application/x-www-form-urlencoded"
        form = parse_qs(request.data.decode())
        expected = f"app_id=unit-partner&standard_id=51020201&time={int(NOW.timestamp())}&app_secret=unit-test-only"
        assert form == {
            "app_id": ["unit-partner"], "time": [str(int(NOW.timestamp()))], "standard_id": ["51020201"],
            "sign": [hashlib.md5(expected.encode(), usedforsecurity=False).hexdigest().upper()],
        }
        return Response([SCHEDULE, {**SCHEDULE, "show_id": "elapsed", "show_time": "2026-12-06 16:00:00"}],
                        timestamp=NOW - timedelta(seconds=20), compressed=True)

    monkeypatch.setattr(cinema_live, "urlopen", upstream)
    result = client.get(ROOT + "/showtimes", params={"cinema_id": "51020201", "film": "拾光"}).json()
    assert result["status"] == "fresh"
    assert result["updated_at"] == "2026-12-06T08:59:40Z"
    assert result["valid_until"] == "2026-12-06T09:04:40Z"
    assert result["items"] == [{
        "cinema_id": "51020201", "provider_cinema_id": "8106", "showtime_id": "fixture-001",
        "film_id": "9001", "film": "城市拾光", "starts_at": "2026-12-06T19:15:00+08:00",
        "hall_name": "2号厅", "format": "国语 2D", "price_minor": 4120, "settlement_price_minor": 3305,
        "currency": "CNY", "price_unit": "fen", "book_url": None,
    }]


def test_stale_response_is_unavailable_and_filtered_live_response_is_no_matches(client, monkeypatch):
    monkeypatch.setattr(cinema_live, "urlopen", lambda *_, **__: Response([SCHEDULE], timestamp=NOW - timedelta(minutes=6)))
    route = ROOT + "/showtimes"
    params = {"cinema_id": "51020201", "film": "尚未排期"}
    stale = client.get(route, params=params).json()
    assert stale["status"] == "unavailable" and stale["items"] == []
    monkeypatch.setattr(cinema_live, "urlopen", lambda *_, **__: Response([SCHEDULE]))
    available = client.get(route, params=params).json()
    assert available["status"] == "no_matches" and available["items"] == []


def test_missing_public_list_price_does_not_use_settlement(client, monkeypatch):
    row = {key: value for key, value in SCHEDULE.items() if key != "original_price"}
    monkeypatch.setattr(cinema_live, "urlopen", lambda *_, **__: Response([row]))
    result = client.get(ROOT + "/showtimes", params={"cinema_id": "51020201"}).json()
    assert result["status"] == "fresh"
    assert result["items"][0]["price_minor"] is None
    assert result["items"][0]["settlement_price_minor"] == 3305


def test_validity_ends_at_the_first_returned_showtime(client, monkeypatch):
    row = {**SCHEDULE, "show_time": "2026-12-06 17:01:00"}
    monkeypatch.setattr(cinema_live, "urlopen", lambda *_, **__: Response([row]))
    result = client.get(ROOT + "/showtimes", params={"cinema_id": "51020201"}).json()
    assert datetime.fromisoformat(result["valid_until"]) == NOW + timedelta(minutes=1)


def test_rejected_partner_response_does_not_emit_upstream_message(client, monkeypatch):
    monkeypatch.setattr(cinema_live, "urlopen", lambda *_, **__: Response("internal fixture", code=404))
    response = client.get(ROOT + "/showtimes", params={"cinema_id": "51020201"})
    assert response.json()["status"] == "unavailable"
    assert "internal fixture" not in response.text
    assert "unit-test-only" not in response.text


def test_cinema_directory_lookup_returns_standard_id_for_selected_city(client, monkeypatch):
    def upstream(request, timeout):
        assert request.full_url == "https://api.yinglexing.com/openapi/getCinemaList"
        assert set(parse_qs(request.data.decode())) == {"app_id", "sign", "time"}
        return Response([
            {"standard_id": 51020201, "cinema_id": 8106, "cinema_name": "成都一号影院", "region_name": "成都市",
             "city_id": 510, "address": "测试路1号"},
            {"standard_id": 50010101, "cinema_id": 9000, "cinema_name": "重庆一号影院", "region_name": "重庆市",
             "city_id": 500, "address": "测试路2号"},
        ])

    monkeypatch.setattr(cinema_live, "urlopen", upstream)
    result = client.get(ROOT + "/cinemas", params={"city": " 成都 "}).json()
    assert result["status"] == "fresh"
    assert result["items"] == [{"cinema_id": "51020201", "provider_cinema_id": "8106", "name": "成都一号影院",
                               "city": "成都市", "address": "测试路1号"}]
