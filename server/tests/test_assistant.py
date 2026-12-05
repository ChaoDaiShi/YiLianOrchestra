from datetime import datetime

from fastapi.testclient import TestClient

from orchestra.api import create_app
from orchestra.assistant import turn


NOW = datetime.fromisoformat("2026-12-05T10:00:00+08:00")


def test_schedule_collects_time_before_proposing_write():
    first = turn("帮我安排项目会", None, NOW)
    assert first["draft"]["kind"] == "agenda" and first["action"] is None
    result = turn("明天下午三点，半小时", first["draft"], NOW)
    assert result["action"]["kind"] == "save"
    assert result["action"]["data"]["title"] == "项目会"
    assert result["action"]["data"]["start_at"].startswith("2026-12-06T15:00")
    assert result["action"]["data"]["end_at"].startswith("2026-12-06T15:30")


def test_comparison_and_departure_without_workspace():
    result = turn("比较汤面18元、套餐24元，预算20元", None, NOW)
    assert "汤面" in result["text"] and "超预算" in result["text"]
    route = turn("明天上午9点到机场，路上40分钟", None, NOW)
    assert "08:10" in route["text"] and route["action"]["kind"] == "departure"


def test_fresh_browser_can_plan_without_session(tmp_path):
    with TestClient(create_app(f"sqlite:///{tmp_path / 'assistant.db'}")) as c:
        result = c.post("/v1/assistant/turn", json={
            "text": "明天下午3点和大家开读书会，1小时",
            "now": NOW.isoformat(),
        })
        assert result.status_code == 200
        assert result.json()["action"]["kind"] == "share"
