import json
from datetime import date, datetime
from pathlib import Path
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from jsonschema import Draft202012Validator, FormatChecker

from orchestra.api import create_app
from orchestra import deepseek
from orchestra.assistant import turn
from orchestra.lifeatlas import cinema_catalog


NOW = datetime.fromisoformat("2026-12-05T10:00:00+08:00")


@pytest.mark.parametrize("use_model", [False, True])
def test_calendar_question_answers_verified_public_holidays_without_model_or_write(monkeypatch, use_model):
    def unexpected(*args, **kwargs):
        pytest.fail("An official holiday lookup must not call the language model")
    monkeypatch.setattr(deepseek, "rewrite", unexpected)
    saved = {"kind": "agenda", "data": {"title": "原日程草案"}}
    answer = turn("读取日历，告诉我明年的假期", saved, NOW, use_model=use_model)
    assert "2027" in answer["text"] and "2月5日至2月13日" in answer["text"]
    assert "1月31日" in answer["text"] and "10月9日" in answer["text"]
    assert answer["action"] is None and answer["draft"] is None
    assert "forestry.gov.cn" in answer["links"][0]["url"]


def test_holiday_year_and_private_calendar_scope_are_distinct():
    new_year = datetime.fromisoformat("2027-01-03T09:00:00+08:00")
    assert "2028" in turn("明年的假期有哪些", None, new_year)["text"]
    assert "未收录" in turn("明年的假期有哪些", None, new_year)["text"]
    answer = turn("读取我的手机日历，告诉我明年的假期", None, NOW, use_model=True)
    assert "个人日历" in answer["text"] and answer["action"] is None
    assert not answer["links"]


def test_explicit_model_use_returns_a_real_general_answer_instead_of_a_task_prompt(monkeypatch):
    monkeypatch.setattr(deepseek, "key", lambda: "test-configured")
    monkeypatch.setattr(deepseek, "complete_json",
        lambda *_args, **_kwargs: {"normalized": None, "reply": "光合作用利用光能合成有机物，细胞呼吸会分解有机物并释放能量。"})
    answer = turn("比较一下光合作用和呼吸作用", None, NOW, use_model=True)
    assert "光能" in answer["text"] and "释放能量" in answer["text"]
    assert answer["source"] == "deepseek" and answer["action"] is None
    previous = {"kind": "agenda", "data": {"title": "已有草案"}}
    answer = turn("解释一下光合作用和呼吸作用的差异", previous, NOW, use_model=True)
    assert "光能" in answer["text"] and answer["draft"] is None


def test_public_holiday_lookup_precedes_optional_model_planning_and_quota(tmp_path, monkeypatch):
    from orchestra import api, assistant_orchestration

    def unexpected(*args, **kwargs):
        pytest.fail("Holiday lookup must not plan execution or consume model quota")
    monkeypatch.setattr(api, "meter_model", unexpected)
    monkeypatch.setattr(assistant_orchestration, "model_steps", unexpected)
    with TestClient(create_app(f"sqlite:///{tmp_path / 'holidays.db'}")) as client:
        account = client.post("/v1/accounts/register", json={
            "handle": "holiday_" + uuid4().hex[:18], "display_name": "验收", "password": uuid4().hex,
        }).json()
        answer = client.post("/v1/assistant/turn", headers={"Authorization": "Bearer " + account["token"]}, json={
            "text": "调用工具查明年的法定假期", "now": NOW.isoformat(), "use_model": True, "plan_tools": True,
        })
        assert answer.status_code == 200
        assert "2027年" in answer.json()["text"] and "plan_id" not in answer.json()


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
