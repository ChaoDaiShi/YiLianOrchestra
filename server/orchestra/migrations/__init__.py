from pathlib import Path

from alembic import command
from alembic.config import Config
from alembic.migration import MigrationContext
from alembic.script import ScriptDirectory
from sqlalchemy.engine import Engine


def _config():
    config = Config()
    config.set_main_option("script_location", str(Path(__file__).resolve().parent))
    return config


def upgrade_database(engine: Engine) -> None:
    config = _config()
    with engine.begin() as connection:
        # sqlite3 legacy transaction mode does not start transactions on DDL.
        if connection.dialect.name == "sqlite" and not connection.connection.driver_connection.in_transaction:
            connection.exec_driver_sql("BEGIN")
        config.attributes["connection"] = connection
        command.upgrade(config, "head")


def current_revisions(engine: Engine) -> tuple[str, ...]:
    with engine.connect() as connection:
        return MigrationContext.configure(connection).get_current_heads()


def require_current_revision(engine: Engine) -> None:
    expected = tuple(ScriptDirectory.from_config(_config()).get_heads())
    current = current_revisions(engine)
    if current != expected:
        raise RuntimeError(
            f"Database migration required: current {current or 'unversioned'}, expected {expected}. "
            "Run python -m orchestra.migrations upgrade before starting the service."
        )
