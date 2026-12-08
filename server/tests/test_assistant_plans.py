from uuid import uuid4

from fastapi.testclient import TestClient

from orchestra.api import create_app
from orchestra import deepseek


def sign_in(client, prefix):
    response = client.post('/v1/accounts/register', json={
        'handle': prefix + uuid4().hex, 'display_name': prefix, 'password': uuid4().hex,
    })
    assert response.status_code == 201, response.text
    return {'Authorization': 'Bearer ' + response.json()['token']}


def test_approved_plan_uses_real_knowledge_and_private_storage(tmp_path):
    database = f'sqlite:///{tmp_path / "plans.sqlite3"}'
    with TestClient(create_app(database)) as client:
        actor, other = sign_in(client, 'a'), sign_in(client, 'b')
        route = '/v1/assistant/plans'
        assert client.get(route, headers=actor).json() == []
        body = {'intent': '查 IMAX 知识', 'steps': [{'tool': 'knowledge.search', 'arguments': {'query': 'IMAX'}}]}
        response = client.post(route, headers=actor, json=body)
        assert response.status_code == 201, response.text
        plan = response.json()
        assert plan['steps'][0]['state'] == 'WAITING_APPROVAL'
        path = route + '/' + plan['id']
        assert client.get(path, headers=other).status_code == 404
        completed = client.post(path + '/advance', headers=actor, json={'expected_revision': 1, 'approve': True}).json()
        assert completed['steps'][0]['state'] == 'VERIFIED'
        assert any(item['id'] for item in completed['steps'][0]['result']['items'])
        assert client.post(path + '/advance', headers=actor, json={'expected_revision': 1, 'approve': True}).status_code == 409
    with TestClient(create_app(database)) as client:
        assert client.get(path, headers=actor).json() == completed
        step = {'tool': 'knowledge.search', 'arguments': {'query': 'Dolby'}}
        revised = client.post(path + '/revise', headers=actor,
                              json={'expected_revision': 2, 'mode': 'append', 'steps': [step]}).json()
        assert [node['state'] for node in revised['steps']] == ['VERIFIED', 'WAITING_APPROVAL']
        assert revised['steps'][1]['depends_on'] == [0]
        paused = client.post(path + '/pause', headers=actor, json={'expected_revision': 3, 'paused': True}).json()
        assert paused['paused']
        assert client.post(path + '/advance', headers=actor, json={'expected_revision': 4, 'approve': True}).status_code == 409
        cancelled = client.post(path + '/cancel', headers=actor, json={'expected_revision': 4}).json()
        assert cancelled['cancelled'] and cancelled['steps'][1]['state'] == 'CANCELLED'


def test_model_can_propose_registered_actions_only(tmp_path, monkeypatch):
    monkeypatch.setattr(deepseek, 'key', lambda: 'test')
    def completion(system, *_args, **_kwargs):
        assert 'json' in system.lower()
        return {'steps': [{'tool': 'shell', 'arguments': {}}]}
    monkeypatch.setattr(deepseek, 'complete_json', completion)
    with TestClient(create_app(f'sqlite:///{tmp_path / "model.sqlite3"}')) as client:
        actor = sign_in(client, 'model')
        route = '/v1/assistant/plans'
        denied = client.post(route, headers=actor, json={'intent': '自行操作电脑', 'model_consent': True})
        assert denied.status_code == 422
        assert client.get(route, headers=actor).json() == []
