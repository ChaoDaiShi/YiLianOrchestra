import json
from datetime import date
from pathlib import Path
from uuid import uuid4

import jsonschema
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from orchestra import lifeatlas
from orchestra.api import create_app


TODAY = date(2026, 12, 7)
ENDPOINT = '/v1/lifeatlas/knowledge'


@pytest.fixture
def client(monkeypatch, tmp_path):
    monkeypatch.setenv('LIFEATLAS_LIBRARY_DB', str(tmp_path / 'public-knowledge.db'))
    monkeypatch.setattr(lifeatlas, 'utc_today', lambda: TODAY, raising=False)
    app = FastAPI()
    app.include_router(lifeatlas.router)
    with TestClient(app) as api:
        yield api


def test_seed_directory_and_filters(client):
    response = client.get(ENDPOINT)
    assert response.status_code == 200
    body = response.json()
    schema = Path(__file__).resolve().parents[2] / 'contracts/lifeatlas/knowledge.schema.json'
    jsonschema.validate(body, json.loads(schema.read_text(encoding='utf-8')))
    assert len(body['items']) >= 15
    assert len({item['id'] for item in body['items']}) == len(body['items'])
    assert set(item['topic'] for item in body['items']) == {
        'cinema', 'traffic', 'digital', 'public_service', 'home_life', 'learning_work', 'social', 'health',
    }
    assert all(item['sources'] for item in body['items'])

    response = client.get(ENDPOINT, params={'query': '密码', 'topic': 'digital', 'region': 'CN'})
    items = response.json()['items']
    assert items and all(item['topic'] == 'digital' and item['region'] in {'CN', 'global'} for item in items)
    assert client.get(ENDPOINT, params={'topic': 'public_service', 'region': 'US'}).json()['items'] == []


def test_new_topics_have_actionable_low_risk_knowledge_and_unreviewed_high_risk_metadata(client):
    for topic in ('home_life', 'learning_work', 'social', 'health'):
        response = client.get(ENDPOINT, params={'topic': topic, 'region': 'CN'})
        assert response.status_code == 200
        available = [card for card in response.json()['items'] if card['availability'] == 'available']
        assert available and all(card['risk'] == 'low' and card['applies_when'] and card['sources'] for card in available)

    for knowledge_id in ('home.smoke-alarm.role', 'health.medication.prescriber'):
        card = client.get(f'{ENDPOINT}/{knowledge_id}').json()
        assert card['risk'] == 'high' and card['availability'] == 'needs_review'
        assert card['version']['status'] == 'in_review' and card['version']['reviewer'] is None
        assert card['sources'] and card['details'] is None and card['steps'] == []


def test_user_correction_is_versioned_private_and_disposed_by_maintainer(tmp_path, monkeypatch, capsys):
    from orchestra.lifeatlas_registry import KnowledgeRegistry, ReviewError, main

    library = tmp_path / 'lifeatlas.db'
    monkeypatch.setenv('LIFEATLAS_LIBRARY_DB', str(library))
    monkeypatch.setattr(lifeatlas, 'utc_today', lambda: TODAY)
    article_id = 'learning.spaced-review'
    api = create_app(f'sqlite:///{tmp_path / "accounts.db"}')
    with TestClient(api) as client:
        def identity(name):
            session = client.post('/v1/sessions', json={'display_name': name}, headers={'Idempotency-Key': str(uuid4())})
            return {'Authorization': 'Bearer ' + session.json()['token']}

        author, stranger = identity('纠错提交者'), identity('其他读者')
        path = f'{ENDPOINT}/{article_id}/corrections'
        payload = {'revision': 1, 'category': 'scope', 'description': '建议补充材料自动重复出现时的适用边界。'}
        headers = {**author, 'Idempotency-Key': str(uuid4())}
        assert client.post(path, json=payload, headers={'Idempotency-Key': str(uuid4())}).status_code in {401, 403}
        assert client.get(path, headers=author).json() == {'items': []}
        submitted = client.post(path, json=payload, headers=headers)
        assert submitted.status_code == 201, submitted.text
        correction = submitted.json()
        assert correction['knowledge_id'] == article_id and correction['revision'] == 1 and correction['status'] == 'pending'
        assert client.post(path, json=payload, headers=headers).json() == correction
        assert client.post(path, json={**payload, 'description': '不同的说明'}, headers=headers).status_code == 409
        assert client.get(path, headers=stranger).json() == {'items': []}
        assert client.post(path, json={**payload, 'revision': 99},
                           headers={**author, 'Idempotency-Key': str(uuid4())}).status_code == 409
        assert 'corrections' not in client.get(f'{ENDPOINT}/{article_id}').json()

        monkeypatch.setattr('sys.argv', ['lifeatlas_registry', 'corrections', '--status', 'pending'])
        main()
        assert json.loads(capsys.readouterr().out)[0]['id'] == correction['id']

        # A successful correction records the replacement that actually passed editorial review.
        registry = KnowledgeRegistry(library, baselines=lifeatlas.seed_knowledge())
        article, _ = registry.inspect(article_id, 1)
        replacement = article.model_copy(update={'revision': 2, 'applies_when': '适用于资料未被日常学习反复覆盖时。'})
        registry.add(replacement, '补充适用边界')
        registry.submit(article_id, 2)
        with pytest.raises(ReviewError):
            registry.decide_correction(correction['id'], 'resolved', reviewer='fixture-reviewer', reason='尚未发布', revision=2)
        registry.approve(article_id, 2, reviewer='fixture-reviewer', change_reason='按教育指南复核')
        registry.publish(article_id, 2, today=TODAY)
        monkeypatch.setattr('sys.argv', ['lifeatlas_registry', 'decide-correction', correction['id'], 'resolved',
                                       '--reviewer', 'fixture-reviewer', '--reason', '第2版补充适用边界', '--revision', '2'])
        main()
        decision = json.loads(capsys.readouterr().out)
        assert decision['status'] == 'resolved' and decision['resolution_revision'] == 2
        assert client.get(path, headers=author).json()['items'][0]['decision_reason'] == '第2版补充适用边界'
        assert client.get(f'{ENDPOINT}/{article_id}').json()['version']['revision'] == 2


def test_unreviewed_traffic_rule_exposes_metadata_without_teaching(client):
    item = client.get(f'{ENDPOINT}/traffic.pedestrian.signal').json()
    assert item['availability'] == 'needs_review'
    assert item['risk'] == 'high'
    assert item['summary'] is None and item['examples'] == [] and item['interactive_spec'] is None
    assert item['version']['reviewer'] is None


def test_knowledge_review_deadline_includes_utc_due_date(client, monkeypatch):
    path = f'{ENDPOINT}/cinema.imax.expanded-aspect-ratio'
    monkeypatch.setattr(lifeatlas, 'utc_today', lambda: date(2027, 6, 6), raising=False)
    current = client.get(path).json()
    assert current['availability'] == 'available' and current['details']
    monkeypatch.setattr(lifeatlas, 'utc_today', lambda: date(2027, 6, 7), raising=False)
    expired = client.get(path).json()
    assert expired['availability'] == 'needs_review' and expired['details'] is None
    assert expired['sources'] and expired['review_due'] == '2027-06-06'


def test_review_publish_replace_and_withdraw_persist(client, monkeypatch, tmp_path):
    from orchestra.lifeatlas_registry import KnowledgeRegistry, ReviewError

    path = tmp_path / 'governance.db'
    monkeypatch.setenv('LIFEATLAS_LIBRARY_DB', str(path))
    registry = KnowledgeRegistry(path)
    claim = next(item for item in lifeatlas.seed_knowledge() if item.id == 'traffic.pedestrian.signal')
    registry.add(claim, '新增人行横道条目')
    registry.submit(claim.id, claim.revision)
    with pytest.raises(ReviewError):
        registry.publish(claim.id, claim.revision, today=TODAY)
    registry.approve(claim.id, claim.revision, reviewer='test-human-reviewer', change_reason='与出处逐条对照')
    registry.publish(claim.id, claim.revision, today=TODAY)
    active = client.get(f'{ENDPOINT}/{claim.id}').json()
    assert active['availability'] == 'available'
    assert active['interactive_spec'] is not None
    assert active['version']['reviewer'] == 'test-human-reviewer'

    updated = claim.model_copy(update={'revision': claim.revision + 1, 'title': '复核后的标题'})
    registry.add(updated, '修订标题')
    registry.submit(updated.id, updated.revision)
    assert client.get(f'{ENDPOINT}/{claim.id}').json()['title'] == claim.title
    registry.approve(updated.id, updated.revision, reviewer='test-human-reviewer', change_reason='复核新版本')
    registry.publish(updated.id, updated.revision, today=TODAY)
    assert client.get(f'{ENDPOINT}/{claim.id}').json()['title'] == updated.title
    assert registry.history(claim.id)[0].status == 'deprecated'

    KnowledgeRegistry(path).retire(updated.id, updated.revision, 'withdrawn', '官方规则有更新')
    withdrawn = client.get(f'{ENDPOINT}/{claim.id}').json()
    assert withdrawn['availability'] == 'needs_review'
    assert withdrawn['summary'] is None and withdrawn['version']['status'] == 'withdrawn'


def test_unsuccessful_first_edit_leaves_public_directory_readable(client, monkeypatch, tmp_path):
    from orchestra.lifeatlas_registry import KnowledgeRegistry, ReviewError

    path = tmp_path / 'still-readable.db'
    monkeypatch.setenv('LIFEATLAS_LIBRARY_DB', str(path))
    with pytest.raises(ReviewError):
        KnowledgeRegistry(path).submit('traffic.pedestrian.signal', 1)
    assert client.get(ENDPOINT).status_code == 200


def test_bundled_source_can_be_withdrawn_from_cinema_and_shared_search(client, monkeypatch, tmp_path):
    from orchestra.lifeatlas_registry import KnowledgeRegistry

    path = tmp_path / 'bundled-withdraw.db'
    monkeypatch.setenv('LIFEATLAS_LIBRARY_DB', str(path))
    registry = KnowledgeRegistry(path, baselines=lifeatlas.seed_knowledge())
    id = 'cinema.standard.digital-projection'
    claim, version = registry.inspect(id, 1)
    assert claim.details and version.status == 'published' and version.reviewer is None
    registry.retire(id, 1, 'withdrawn', '官方来源需要重新核验')
    item = client.get(f'{ENDPOINT}/{id}').json()
    assert item['availability'] == 'needs_review' and item['version']['status'] == 'withdrawn'
    cinema = client.get('/v1/lifeatlas/cinema').json()
    assert {option['id'] for option in cinema['options']} == {'imax', 'dolby_cinema', 'dolby_atmos'}


def test_situations_resolve_current_knowledge_without_teaching_unreviewed_rules(client, monkeypatch):
    path = '/v1/lifeatlas/situations'
    response = client.get(path)
    assert response.status_code == 200
    scenes = {item['id']: item for item in response.json()['items']}
    assert set(scenes) == {'cinema.compare', 'traffic.first-crossing', 'digital.share-photo',
                           'public-service.rail-assistance'}
    crossing = scenes['traffic.first-crossing']
    assert crossing['region'] == 'CN' and crossing['action'] is None
    assert crossing['articles']
    assert all(item['availability'] == 'needs_review' and 'summary' not in item
               for item in crossing['articles'])
    assert scenes['cinema.compare']['action'] == 'compare_cinema'
    for scene in scenes.values():
        for article in scene['articles']:
            detail = client.get(f"{ENDPOINT}/{article['id']}").json()
            assert article['availability'] == detail['availability']
            assert article['revision'] == detail['version']['revision']
    assert client.get(path, params={'topic': 'digital'}).json()['items'] == [scenes['digital.share-photo']]
    assert client.get(path, params={'topic': 'elsewhere'}).status_code == 422
    monkeypatch.setattr(lifeatlas, 'utc_today', lambda: date(2028, 1, 1))
    expired = client.get(path, params={'topic': 'cinema'}).json()['items'][0]
    assert expired['action'] is None
    assert all(article['availability'] == 'needs_review' for article in expired['articles'])


def test_situation_obeys_withdrawal_and_published_revision(client, tmp_path, monkeypatch):
    from orchestra.lifeatlas_registry import KnowledgeRegistry

    db = tmp_path / 'scene-versions.db'
    monkeypatch.setenv('LIFEATLAS_LIBRARY_DB', str(db))
    registry = KnowledgeRegistry(db, baselines=lifeatlas.seed_knowledge())
    id = 'digital.permission.photo-picker'
    claim, _ = registry.inspect(id, 1)
    updated = claim.model_copy(update={'revision': 2, 'title': '系统照片选择器：使用前核对'})
    registry.add(updated, '补充适用范围')
    registry.submit(id, 2)
    registry.approve(id, 2, reviewer='test-reviewer', change_reason='对照系统官方说明')
    registry.publish(id, 2, today=TODAY)

    def ref():
        result = client.get('/v1/lifeatlas/situations', params={'topic': 'digital'}).json()
        return next(item for item in result['items'][0]['articles'] if item['id'] == id)

    assert ref() == {'id': id, 'title': updated.title, 'availability': 'available', 'revision': 2}
    registry.retire(id, 2, 'withdrawn', '界面行为待复核')
    assert ref()['availability'] == 'needs_review'
    assert ref()['revision'] == 2
    assert client.get(f'{ENDPOINT}/{id}').json()['summary'] is None


def test_knowledge_is_not_usable_before_its_source_check(client, monkeypatch):
    monkeypatch.setattr(lifeatlas, 'utc_today', lambda: date(2026, 12, 6))
    card = client.get(f'{ENDPOINT}/digital.permission.photo-picker').json()
    assert card['availability'] == 'needs_review'
    assert card['summary'] is None
