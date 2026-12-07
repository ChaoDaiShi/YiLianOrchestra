from os import environ

import pytest
from alembic.autogenerate import compare_metadata
from alembic.migration import MigrationContext
from sqlalchemy import Column, ForeignKey, Integer, MetaData, String, Table, Text, create_engine, event, inspect
from sqlalchemy.orm import Session

from orchestra import accounts, orders, personal_sync, taskbridge
from orchestra.fabric import storage as fabric_storage
from orchestra.migrations import require_current_revision, upgrade_database
from orchestra.storage import Base, Goal, ServiceSetting, User

LEGACY_TABLES = {
    "assistant_purchase_reviews", "fabric_definitions", "fabric_devices", "fabric_evidence",
    "fabric_runs", "goal_participants", "idempotency_records", "service_settings",
    "shared_goals", "taskbridge_artifacts", "taskbridge_devices", "taskbridge_pairings",
    "taskbridge_tasks", "users",
}
PRODUCT_TABLES = {"account_audit", "account_profiles", "account_sessions", "account_usage", "personal_model_sync",
                  "life_twin_summary_sync"}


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
    for name in LEGACY_TABLES - {"taskbridge_devices"}:
        Base.metadata.tables[name].to_metadata(legacy)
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
            ServiceSetting(name="session_signing_key", value="a" * 64),
        ])
        db.flush()
        db.execute(legacy_device.insert().values(id="legacy-device", user_id="legacy-user", name="旧设备",
                                                 token_hash="old-device-hash", last_seen_at=123))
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
