import json
from datetime import date, datetime
from pathlib import Path
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from jsonschema import Draft202012Validator, FormatChecker

from orchestra.api import create_app
from orchestra.assistant import turn
from orchestra.lifeatlas import cinema_catalog


NOW = datetime.fromisoformat("2026-12-05T10:00:00+08:00")


def test_schedule_collects_time_before_proposing_write():
    first = turn("帮我安排项目会", None, NOW)
    assert first["draft"]["kind"] == "agenda" and first["action"] is None
    result = turn("明天下午三点，半小时", first["draft"], NOW)
    assert result["action"]["kind"] == "save"
    assert result["action"]["data"]["title"] == "项目会"
    assert result["action"]["data"]["start_at"].startswith("2026-12-06T15:00")
    assert result["action"]["data"]["end_at"].startswith("2026-12-06T15:30")


def test_schedule_collects_missing_end_instead_of_inventing_one():
    response = turn("帮我安排明天下午3点项目会", None, NOW)
    assert response["action"] is None
    assert "结束时间" in response["text"]
    completed = turn("半小时", response["draft"], NOW)
    assert completed["action"]["data"]["end_at"].startswith("2026-12-06T15:30")


def test_pending_tasks_is_a_read_and_vague_schedule_needs_a_title():
    assert turn("今天哪些任务还没完成", None, NOW)["action"] == {
        "kind": "pending", "data": {"day": "2026-12-05"},
    }
    draft = turn("帮我安排明天上午的事情", None, NOW)
    assert draft["action"] is None
    assert "叫什么" in draft["text"]
    reply = turn("校对出版原稿，上午9点，半小时", draft["draft"], NOW)
    assert reply["action"]["data"]["start_at"].startswith("2026-12-06T09:00")


def test_comparison_and_departure_without_workspace():
    result = turn("比较汤面18元、套餐24元，预算20元", None, NOW)
    assert "汤面" in result["text"] and "超预算" in result["text"]
    route = turn("明天上午9点到机场，路上40分钟", None, NOW)
    assert "08:10" in route["text"] and route["action"]["kind"] == "departure"


@pytest.mark.parametrize(("mode", "expected"), [("development", 200), ("production", 401)])
def test_browser_guest_planning_respects_environment(tmp_path, monkeypatch, mode, expected):
    monkeypatch.setenv("ORCHESTRA_MODE", mode)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'assistant.db'}")) as c:
        result = c.post("/v1/assistant/turn", json={
            "text": "明天下午3点和大家开读书会，1小时",
            "now": NOW.isoformat(),
        })
        assert result.status_code == expected
        if expected == 200:
            assert result.json()["action"]["kind"] == "share"


def test_cinema_question_uses_same_public_knowledge_as_catalog(tmp_path):
    with TestClient(create_app(f"sqlite:///{tmp_path / 'cinema.db'}")) as client:
        registered = client.post("/v1/accounts/register", json={
            "handle": "cinema_" + uuid4().hex[:20],
            "display_name": "Cinema test",
            "password": uuid4().hex,
        })
        assert registered.status_code == 201
        headers = {"Authorization": "Bearer " + registered.json()["token"]}
        turn_response = client.post("/v1/assistant/turn", headers=headers, json={
            "text": "普通厅、IMAX 和杜比影院有什么差异？",
            "now": NOW.isoformat(),
        })
        assert turn_response.status_code == 200
        answer = turn_response.json()
        assert answer["action"] is None
        assert answer["draft"] is None
        assert answer["cinema"]["pricing_status"] == "unavailable"
        assert {option["id"] for option in answer["cinema"]["options"]} == {
            "standard", "imax", "dolby_cinema", "dolby_atmos",
        }
        assert client.get("/v1/lifeatlas/cinema").json() == answer["cinema"]
        contract = Path(__file__).parents[2] / "contracts/lifeatlas/cinema.schema.json"
        schema = json.loads(contract.read_text(encoding="utf-8"))
        Draft202012Validator.check_schema(schema)
        Draft202012Validator(schema, format_checker=FormatChecker()).validate(answer["cinema"])


def test_cinema_format_in_reminder_keeps_existing_intent():
    answer = turn("明天上午九点提醒我买 IMAX 的票", None, NOW)
    assert answer["action"]["kind"] == "save"
    assert "cinema" not in answer


def test_cinema_question_takes_precedence_over_day_review():
    answer = turn("今天有什么影厅？IMAX 和普通厅怎么选？", None, NOW)
    assert "cinema" in answer
    assert answer["action"] is None


def test_public_catalog_excludes_cards_after_the_review_due_date():
    on_due_date = cinema_catalog(date(2027, 6, 6))
    assert len(on_due_date.options) == 4
    assert cinema_catalog(date(2027, 6, 7)).options == []


def test_travel_keeps_user_stops_and_requests_a_start_without_guessing_times():
    answer = turn("明天旅行，先去市档案馆再去独立书店", None, NOW)
    assert answer["draft"]["data"]["places"] == ["市档案馆", "独立书店"]
    assert answer["action"] is None
    assert "09:30" not in answer["text"]
    scheduled = turn("14:20 出发", answer["draft"], NOW)
    trip = scheduled["action"]["data"]
    assert trip["start_at"] == "2026-12-06T14:20:00+08:00"
    assert "end_at" not in trip
    assert "独立书店" in trip["details"]


def test_unrecognized_request_asks_for_the_goal_without_suggesting_a_canned_activity():
    answer = turn("我想处理一件事情", None, NOW)
    assert answer["action"] is None
    assert "想达成" in answer["text"]
    assert "读书会" not in answer["text"]
