import json
from datetime import date
from pathlib import Path

import jsonschema
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from orchestra import lifeatlas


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
    assert 15 <= len(body['items']) <= 30
    assert set(item['topic'] for item in body['items']) == {'cinema', 'traffic', 'digital', 'public_service'}
    assert all(item['sources'] for item in body['items'])

    response = client.get(ENDPOINT, params={'query': '密码', 'topic': 'digital', 'region': 'CN'})
    items = response.json()['items']
    assert items and all(item['topic'] == 'digital' and item['region'] in {'CN', 'global'} for item in items)
    assert client.get(ENDPOINT, params={'topic': 'public_service', 'region': 'US'}).json()['items'] == []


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
