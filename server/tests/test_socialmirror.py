import json

from fastapi.testclient import TestClient

from orchestra import socialmirror
from orchestra.api import create_app


ENDPOINT = '/v1/socialmirror/suggestions'
DRAFT = '安排得太急了，我今天交不了。'
GOAL = '讲清时间限制，减少误会'


def client(tmp_path):
    return TestClient(create_app(f"sqlite:///{tmp_path / 'mirror.db'}"))


def test_requires_this_drafts_confirmation_before_calling_model(monkeypatch, tmp_path):
    def unexpected(*args, **kwargs):
        raise AssertionError('模型不应收到未经确认的草稿')

    monkeypatch.setattr(socialmirror, 'complete_json', unexpected)
    with client(tmp_path) as api:
        result = api.post(ENDPOINT, json={'draft': DRAFT, 'goal': GOAL})
    assert result.status_code == 403


def test_model_rewrites_keep_original_and_expose_two_distinct_styles(monkeypatch, tmp_path):
    def complete(prompt, content, *, max_tokens):
        assert '不能代用户作承诺' in prompt
        assert json.loads(content) == {'draft': DRAFT, 'goal': GOAL}
        return {
            'clear_firm': '这次安排时间太紧，我今天无法提交。',
            'collaborative': '今天的安排时间比较紧，我现在无法提交。我们能否再确认交付时间？',
            'sent': True,
        }

    monkeypatch.setattr(socialmirror, 'complete_json', complete)
    with client(tmp_path) as api:
        response = api.post(ENDPOINT, json={'draft': DRAFT, 'goal': GOAL, 'consent': True})
    assert response.status_code == 200
    answer = response.json()
    assert answer['original'] == DRAFT and answer['status'] == 'available'
    assert {option['style'] for option in answer['suggestions']} == {'clear_firm', 'collaborative'}
    assert all('sent' not in option for option in answer['suggestions'])


def test_missing_model_or_partial_result_preserves_original(monkeypatch, tmp_path):
    with client(tmp_path) as api:
        for completion in (
            None,
            {'clear_firm': '建议一'},
            {'clear_firm': 12, 'collaborative': '建议二'},
            {'clear_firm': '同一份建议', 'collaborative': '同一份建议'},
        ):
            monkeypatch.setattr(socialmirror, 'complete_json', lambda *args, **kwargs: completion)
            response = api.post(ENDPOINT, json={'draft': DRAFT, 'goal': GOAL, 'consent': True})
            data = response.json()
            assert data['status'] == 'unavailable'
            assert data['original'] == DRAFT and data['suggestions'] == []
