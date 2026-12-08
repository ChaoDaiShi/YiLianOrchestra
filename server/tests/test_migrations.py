from datetime import UTC, datetime
from os import environ

import pytest
from alembic.autogenerate import compare_metadata
from alembic.migration import MigrationContext
from sqlalchemy import JSON, Column, ForeignKey, Integer, MetaData, String, Table, Text, create_engine, event, inspect
from sqlalchemy.orm import Session

from orchestra import accounts, orders, personal_sync, taskbridge
from orchestra.fabric import storage as fabric_storage
from orchestra.migrations import require_current_revision, upgrade_database
from orchestra.storage import Base, Goal, IdempotencyRecord, ServiceSetting, User

LEGACY_TABLES = {
    "assistant_purchase_reviews", "fabric_definitions", "fabric_devices", "fabric_evidence",
    "fabric_runs", "goal_participants", "idempotency_records", "service_settings",
    "shared_goals", "taskbridge_artifacts", "taskbridge_devices", "taskbridge_pairings",
    "taskbridge_tasks", "users",
}
PRODUCT_TABLES = {"account_audit", "account_profiles", "account_sessions", "account_usage", "personal_model_sync",
                  "life_twin_summary_sync", "assistant_plans"}


@pytest.fixture(params=["sqlite", "postgresql"])
def migration_engine(request, tmp_path):
    if request.param == "sqlite":
        url = f"sqlite:///{tmp_path / 'migrations.db'}"
    else:
        url = environ.get("TEST_MIGRATION_DATABASE_URL")
        if not url:
            pytest.skip("Requires an empty isolated PostgreSQL database")
    engine = create_engine(url)
    try:
        yield engine
    finally:
        engine.dispose()


def test_versioned_upgrade_preserves_legacy_data(migration_engine):
    engine = migration_engine
    assert inspect(engine).get_table_names() == []

    # The last release created its tables directly and had no schema marker.
    legacy = MetaData()
    for name in LEGACY_TABLES - {"taskbridge_devices", "fabric_devices"}:
        Base.metadata.tables[name].to_metadata(legacy)
    fabric_device = Table(
        "fabric_devices", legacy,
        Column("id", String(36), primary_key=True),
        Column("actor", String(36), ForeignKey("users.id"), nullable=False, index=True),
        Column("capabilities", JSON, nullable=False),
    )
    legacy_device = Table(
        "taskbridge_devices", legacy,
        Column("id", String(36), primary_key=True),
        Column("user_id", String(36), ForeignKey("users.id"), nullable=False, index=True),
        Column("name", Text(), nullable=False),
        Column("token_hash", String(64), nullable=False, unique=True),
        Column("last_seen_at", Integer(), nullable=False),
        Column("revoked_at", Integer(), nullable=True),
    )
    legacy.create_all(engine)
    with Session(engine) as db, db.begin():
        db.add_all([
            User(id="legacy-user", display_name="旧账号", token_hash="legacy-hash"),
            Goal(id="legacy-goal", title="旧目标", revision=3, invite_code="old-invite", state={"state": "saved"}),
            Goal(id="offset-goal", title="仍在等待", revision=1, invite_code="offset-invite", state={"state": "saved"}),
            ServiceSetting(name="session_signing_key", value="a" * 64),
        ])
        db.flush()
        db.execute(legacy_device.insert().values(id="legacy-device", user_id="legacy-user", name="旧设备",
                                                 token_hash="old-device-hash", last_seen_at=123))
        db.execute(fabric_device.insert().values(id="legacy-notice", actor="legacy-user",
                                                  capabilities=["local.schedule.evaluate@1", "local.notice.remind@1"]))
        old_route = {"basis": "坐标直线估算，按 25 km/h 换算", "distance_km": 8, "duration_min": 19}
        old_outputs = {"route": old_route, "depart_at": "2026-12-08T02:00:00+08:00", "feasible": True}
        db.add(fabric_storage.Run(id="legacy-run", goal_id="legacy-goal", payload={
            "graph": {"id": "mobility.departure", "definition_version": 1},
            "inputs": {"origin": "30.6570,104.0667", "destination": "30.6710,104.0820",
                       "route_ref": "route-0faf552b-55b3-4b88-a5ac-297e8cfcc002"},
            "state": "WAITING", "outputs": old_outputs,
            "nodes": {"route": {"status": "SUCCEEDED", "outputs": old_outputs}},
        }))
        db.add(IdempotencyRecord(scope="legacy-user", key="route-create", request_hash="a" * 64,
                                 response={"run_id": "legacy-run", "state": "WAITING", "outputs": old_outputs,
                                           "nodes": [{"node_id": "route", "status": "SUCCEEDED", "outputs": old_outputs}]}))
        local = datetime.fromisoformat("2026-12-08T02:00:00+08:00")
        offset_payload = {"graph": {"id": "mobility.departure", "definition_version": 2},
                          "state": "WAITING", "outputs": {},
                          "nodes": {"wait_time": {"status": "WAITING", "expires_at": local.isoformat()}}}
        db.add(fabric_storage.Run(id="offset-run", goal_id="offset-goal", payload=offset_payload, wake_at=local))
        db.add(taskbridge.Task(id="legacy-task", user_id="legacy-user", device_id="legacy-device",
                               filename="legacy.blend", status="VERIFIED", revision=2, candidates=[],
                               events=[{"name": "旧回执"}], created_at=100, updated_at=123))
        db.flush()
        db.add(taskbridge.Artifact(task_id="legacy-task", png=b"\x89PNG\r\n\x1a\n"))

    with pytest.raises(RuntimeError, match="migration"):
        require_current_revision(engine)
    upgrade_database(engine)
    upgrade_database(engine)
    require_current_revision(engine)
    assert set(inspect(engine).get_table_names()) == LEGACY_TABLES | PRODUCT_TABLES | {"alembic_version"}
    with Session(engine) as db:
        user = db.get(User, "legacy-user")
        assert user.token_hash == "legacy-hash"
        assert user.display_name == "旧账号"
        assert db.get(Goal, "legacy-goal").state == {"state": "saved"}
        assert db.get(ServiceSetting, "session_signing_key").value == "a" * 64
        assert db.get(taskbridge.Device, "legacy-device").capabilities is None
        assert db.get(taskbridge.Task, "legacy-task").events == [{"name": "旧回执"}]
        assert db.get(taskbridge.Artifact, "legacy-task").png == b"\x89PNG\r\n\x1a\n"
        device = db.get(fabric_storage.Device, "legacy-notice")
        assert device.capabilities == ["local.schedule.evaluate@1", "local.notice.remind@1"]
        assert fabric_storage.authorized_device_capabilities(device) == {"local.schedule.evaluate@1"}
        restored = db.get(fabric_storage.Run, "legacy-run").payload
        assert restored["state"] == "BLOCKED"
        assert restored["legacy_template_fields"]
        assert restored["nodes"]["route"]["outputs"]["route"]["status"] == "unavailable"
        assert "depart_at" not in restored["outputs"]
        assert restored["legacy_route_outputs"] == old_outputs
        replay = db.get(IdempotencyRecord, ("legacy-user", "route-create")).response
        assert replay["state"] == "BLOCKED"
        assert replay["outputs"] == restored["outputs"]
        assert replay["nodes"][0]["status"] == "UNAVAILABLE"
        scheduled = db.get(fabric_storage.Run, "offset-run")
        wake = scheduled.wake_at
        if wake.tzinfo is None:
            wake = wake.replace(tzinfo=UTC)
        assert wake.astimezone(UTC) == local.astimezone(UTC)
        assert scheduled.payload == offset_payload


def test_versioned_bootstrap_on_empty_database(tmp_path):
    engine = create_engine(f"sqlite:///{tmp_path / 'empty.db'}")
    try:
        upgrade_database(engine)
        require_current_revision(engine)
        assert set(inspect(engine).get_table_names()) == LEGACY_TABLES | PRODUCT_TABLES | {"alembic_version"}
        with engine.connect() as connection:
            assert compare_metadata(MigrationContext.configure(connection), Base.metadata) == []
    finally:
        engine.dispose()


def test_sqlite_bootstrap_rolls_back_ddl_when_interrupted(tmp_path):
    engine = create_engine(f"sqlite:///{tmp_path / 'interrupted.db'}")

    def interrupt(_connection, _cursor, statement, *_):
        if statement.lstrip().startswith("CREATE TABLE account_profiles"):
            raise RuntimeError("simulated migration interruption")

    event.listen(engine, "before_cursor_execute", interrupt)
    try:
        with pytest.raises(RuntimeError, match="simulated migration interruption"):
            upgrade_database(engine)
        assert inspect(engine).get_table_names() == []
        event.remove(engine, "before_cursor_execute", interrupt)
        upgrade_database(engine)
        require_current_revision(engine)
    finally:
        engine.dispose()
