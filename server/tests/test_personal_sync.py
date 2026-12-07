from base64 import b64encode
from concurrent.futures import ThreadPoolExecutor
from os import environ
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.orm import Session

from orchestra.api import create_app
from orchestra.migrations import upgrade_database
from orchestra.personal_sync import LifeTwinSummarySync, PersonalSync


SYNC = "/v1/personal-model/sync"
LIFE_TWIN_SYNC = "/v1/life-twin/summary-sync"
ACCOUNT_PASSWORD = "synthetic-sync-test-password"


def encoded(value):
    return b64encode(value).decode("ascii")


def envelope(data=b"mock opaque ciphertext with tag"):
    return {"alg": "A256GCM-PBKDF2-SHA256", "salt": encoded(b"s" * 16),
            "nonce": encoded(b"n" * 12), "ciphertext": encoded(data)}


def account(client):
    response = client.post("/v1/accounts/register", json={
        "handle": "sync_" + uuid4().hex, "password": ACCOUNT_PASSWORD, "display_name": "同步测试",
    })
    assert response.status_code == 201, response.text
    return {"Authorization": "Bearer " + response.json()["token"]}


@pytest.fixture(params=["sqlite", "postgresql"])
def sync_database(request, tmp_path, monkeypatch):
    if request.param == "postgresql":
        database = environ.get("TEST_DATABASE_URL")
        if not database:
            pytest.skip("Requires an isolated PostgreSQL test database")
    else:
        database = f"sqlite:///{tmp_path / 'personal-sync.db'}"
    engine = create_engine(database)
    try:
        upgrade_database(engine)
    finally:
        engine.dispose()
    monkeypatch.setenv("ORCHESTRA_MODE", "production")
    return database


@pytest.fixture
def sync_client(sync_database):
    with TestClient(create_app(sync_database)) as client:
        yield client


@pytest.mark.parametrize("path", [SYNC, LIFE_TWIN_SYNC])
def test_ciphertext_versions_are_private_and_deletion_retains_revision(sync_client, path):
    client = sync_client
    assert client.get(path).status_code == 401
    owner, other = account(client), account(client)
    empty = {"revision": 0, "envelope": None, "updated_at": None}
    assert client.get(path, headers=owner).json() == empty
    original = envelope(b"original cipher and tag")
    created = client.put(path, headers=owner, json={"expected_revision": 0, "envelope": original})
    assert created.status_code == 200, created.text
    snapshot = created.json()
    assert snapshot["revision"] == 1 and snapshot["envelope"] == original and snapshot["updated_at"]
    assert client.get(path, headers=owner).json() == snapshot
    assert client.get(path, headers=other).json() == empty
    unrelated = LIFE_TWIN_SYNC if path == SYNC else SYNC
    assert client.get(unrelated, headers=owner).json() == empty

    stale = client.put(path, headers=owner, json={"expected_revision": 0, "envelope": envelope()})
    assert stale.status_code == 409
    assert client.get(path, headers=owner).json() == snapshot
    deleted = client.request("DELETE", path, headers=owner, json={"expected_revision": 1})
    assert deleted.status_code == 200, deleted.text
    tombstone = deleted.json()
    assert tombstone["revision"] == 2 and tombstone["envelope"] is None
    assert client.get(path, headers=owner).json() == tombstone
    assert client.request("DELETE", path, headers=owner, json={"expected_revision": 1}).status_code == 409
    assert client.put(path, headers=owner, json={"expected_revision": 1, "envelope": original}).status_code == 409
    restored = client.put(path, headers=owner, json={"expected_revision": 2, "envelope": original})
    assert restored.status_code == 200, restored.text
    assert restored.json()["revision"] == 3 and restored.json()["envelope"] == original


def test_concurrent_writes_with_one_revision_only_accept_one(sync_client):
    owner = account(sync_client)
    choices = (envelope(b"first ciphertext and tag"), envelope(b"second ciphertext and tag"))
    with ThreadPoolExecutor(max_workers=2) as executor:
        results = list(executor.map(
            lambda item: sync_client.put(SYNC, headers=owner, json={"expected_revision": 0, "envelope": item}),
            choices,
        ))
    assert sorted(response.status_code for response in results) == [200, 409]
    winner = next(response.json() for response in results if response.status_code == 200)
    assert sync_client.get(SYNC, headers=owner).json() == winner


@pytest.mark.parametrize(("path", "export_key", "table"), [
    (SYNC, "personal_model", PersonalSync),
    (LIFE_TWIN_SYNC, "life_twin_summary", LifeTwinSummarySync),
])
def test_ciphertext_survives_restart_and_is_removed_when_the_account_is_deleted(sync_database, path, export_key, table):
    with TestClient(create_app(sync_database)) as client:
        owner = account(client)
        created = client.put(path, headers=owner, json={"expected_revision": 0, "envelope": envelope()})
        assert created.status_code == 200, created.text
        expected = created.json()
    with TestClient(create_app(sync_database)) as restarted:
        assert restarted.get(path, headers=owner).json() == expected
        exported = restarted.get("/v1/accounts/export", headers=owner).json()
        assert exported[export_key] == {"revision": expected["revision"], "envelope": expected["envelope"]}
        removed = restarted.request("DELETE", "/v1/accounts/me", headers=owner,
                                    json={"password": ACCOUNT_PASSWORD, "confirm": True})
        assert removed.status_code == 204, removed.text
        assert restarted.get(path, headers=owner).status_code == 401
    engine = create_engine(sync_database)
    try:
        with Session(engine) as db:
            assert db.get(table, exported["account"]["id"]) is None
    finally:
        engine.dispose()


def test_sync_rejects_plaintext_fields_and_invalid_cipher_lengths(tmp_path, monkeypatch):
    monkeypatch.setenv("ORCHESTRA_MODE", "development")
    with TestClient(create_app(f"sqlite:///{tmp_path / 'personal-validation.db'}")) as client:
        trial = client.post("/v1/sessions", headers={"Idempotency-Key": str(uuid4())},
                            json={"display_name": "试用身份"}).json()
        assert client.get(SYNC, headers={"Authorization": "Bearer " + trial["token"]}).status_code == 403
        owner = account(client)
        valid = envelope()
        cases = [
            {**valid, "alg": "plaintext"},
            {**valid, "salt": encoded(b"s" * 15)},
            {**valid, "nonce": encoded(b"n" * 11)},
            {**valid, "ciphertext": encoded(b"c" * 15)},
            {**valid, "ciphertext": "ab-c_def"},
            {**valid, "password": "transmission-is-not-needed"},
            envelope(b"c" * (1024 * 1024 + 1)),
        ]
        for item in cases:
            assert client.put(SYNC, headers=owner, json={"expected_revision": 0, "envelope": item}).status_code == 422
        maximum = envelope(b"c" * (1024 * 1024))
        response = client.put(SYNC, headers=owner, json={"expected_revision": 0, "envelope": maximum})
        assert response.status_code == 200, response.text[:1000]
        assert client.get(SYNC, headers=owner).json()["envelope"] == maximum
