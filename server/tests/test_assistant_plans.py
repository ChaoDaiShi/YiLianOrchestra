from uuid import uuid4

from fastapi.testclient import TestClient

from orchestra.api import create_app
from orchestra import deepseek
from test_taskbridge import API, auth, new_device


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


def test_chat_creates_one_reviewable_plan_per_turn(tmp_path):
    with TestClient(create_app(f'sqlite:///{tmp_path / "chat.sqlite3"}')) as client:
        actor = sign_in(client, 'chat')
        body = {'text': '查询知涟 IMAX', 'now': '2026-12-08T15:00:00+08:00',
                'plan_tools': True, 'request_id': str(uuid4())}
        turn = client.post('/v1/assistant/turn', headers=actor, json=body).json()
        plan_id = turn['plan_id']
        assert client.post('/v1/assistant/turn', headers=actor, json=body).json()['plan_id'] == plan_id
        plan_path = '/v1/assistant/plans/' + plan_id
        plan = client.get(plan_path, headers=actor).json()
        assert plan['source'] == 'CHAT_PROPOSED' and plan['steps'][0]['result'] is None
        approval = {'expected_revision': plan['revision'], 'step_index': 0, 'approve': True, 'request_id': str(uuid4())}
        response = client.post(plan_path + '/advance', headers=actor, json=approval).json()
        assert response['steps'][0]['state'] == 'VERIFIED' and response['steps'][0]['result']['items']
        assert client.post(plan_path + '/advance', headers=actor, json=approval).json() == response
        assert len(client.get('/v1/assistant/plans', headers=actor).json()) == 1


def test_model_plan_replay_reads_saved_plan_without_a_second_provider_call(tmp_path, monkeypatch):
    monkeypatch.setattr(deepseek, 'key', lambda: 'test')
    calls = []

    def completion(_system, intent, **_kwargs):
        calls.append(intent)
        return {'steps': [{'tool': 'knowledge.search', 'arguments': {'query': 'IMAX'}}]}

    monkeypatch.setattr(deepseek, 'complete_json', completion)
    with TestClient(create_app(f'sqlite:///{tmp_path / "model-chat.sqlite3"}')) as client:
        owner = sign_in(client, 'model')
        body = {'text': '为 IMAX 知识整理一个工具步骤', 'now': '2026-12-08T15:00:00+08:00',
                'plan_tools': True, 'use_model': True, 'request_id': str(uuid4())}
        reply = client.post('/v1/assistant/turn', headers=owner, json=body).json()
        assert client.post('/v1/assistant/turn', headers=owner, json=body).json() == reply
        assert calls == [body['text']]
        plan = client.get('/v1/assistant/plans/' + reply['plan_id'], headers=owner).json()
        assert plan['source'] == 'MODEL_PROPOSED' and plan['steps'][0]['state'] == 'WAITING_APPROVAL'


def test_bound_render_id_comes_from_lookup_and_independent_step_can_proceed(tmp_path):
    with TestClient(create_app(f'sqlite:///{tmp_path / "graph.sqlite3"}')) as client:
        actor = sign_in(client, 'graph')
        device = new_device(client, actor)
        worker = auth(device['token'])
        caps = {'platform': 'windows', 'agent_version': '1.3', 'blender_version': '5.3.0',
                'actions': ['blend.lookup', 'blend.render.preview']}
        assert client.post(API + '/worker/claim', headers=worker, json={'capabilities': caps}).status_code == 200
        root = '/v1/assistant/plans'
        binding = {'task_id': {'step': 0, 'output': 'task_id'}}
        proposed = {'intent': '查找并渲染工程，同时阅读知涟', 'steps': [
            {'tool': 'bridge.lookup', 'arguments': {'device_id': device['id'], 'filename': 'Studio.blend'}},
            {'tool': 'bridge.render', 'bindings': binding},
            {'tool': 'knowledge.search', 'arguments': {'query': 'IMAX'}, 'depends_on': []},
        ]}
        created = client.post(root, headers=actor, json=proposed)
        assert created.status_code == 201, created.text
        plan = created.json(); path = root + '/' + plan['id']

        def approve(index, revision, args=None):
            body = {'step_index': index, 'expected_revision': revision, 'approve': True}
            if args is not None:
                body['arguments'] = args
            return client.post(path + '/advance', headers=actor, json=body)

        pending = approve(0, 1).json()
        assert pending['steps'][0]['state'] == 'SUBMITTED'
        assert approve(1, 2).status_code == 409
        independent = approve(2, 2).json()
        assert independent['steps'][2]['state'] == 'VERIFIED'
        lookup = client.post(API + '/worker/claim', headers=worker, json={}).json()['job']
        task_id = pending['steps'][0]['result']['task_id']
        assert lookup['id'] == task_id
        reply = client.post(API + f'/worker/tasks/{task_id}/candidates', headers=worker, json={
            'lease': lookup['lease'], 'candidates': [{'path': 'work/Studio.blend', 'size_bytes': 1, 'sha256': 'a' * 64}],
        }).json()
        render = client.get(path, headers=actor).json()['steps'][1]
        assert render['form']['choices']['candidate_id'][0]['value'] == reply['candidates'][0]['id']
        args = {'candidate_id': reply['candidates'][0]['id'], 'frame': 7, 'expected_revision': reply['revision']}
        assert approve(1, 3, {**args, 'task_id': str(uuid4())}).status_code == 422
        approved = approve(1, 3, args).json()
        assert approved['steps'][1]['state'] == 'SUBMITTED'
        job = client.post(API + '/worker/claim', headers=worker, json={}).json()['job']
        assert job['id'] == task_id and job['kind'] == 'render' and job['frame'] == 7


def test_binding_must_reference_a_compatible_declared_output(tmp_path):
    with TestClient(create_app(f'sqlite:///{tmp_path / "types.sqlite3"}')) as client:
        actor = sign_in(client, 'types')
        response = client.post('/v1/assistant/plans', headers=actor, json={
            'intent': '类型不匹配的计划', 'steps': [
                {'tool': 'knowledge.search'},
                {'tool': 'bridge.render', 'bindings': {'task_id': {'step': 0, 'output': 'items'}}},
            ],
        })
        assert response.status_code == 422
