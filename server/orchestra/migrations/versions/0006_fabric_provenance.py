"""Require renewed reminder grants and retire generated straight-line route results."""

from datetime import UTC, datetime, timedelta
from json import loads
from re import fullmatch

import sqlalchemy as sa
from alembic import op

revision = "0006_fabric_provenance"
down_revision = "0005_life_twin_summary"
branch_labels = None
depends_on = None

LEGACY_GRAPHS = {"spending.compare", "travel.weekend", "travel.routes", "mobility.departure"}
LEGACY_BASIS = "坐标直线估算，按 25 km/h 换算"
RETIRED_ROUTE = {"status": "unavailable", "reason": "这是已停用的旧版直线估算。请重新查询真实道路路线。"}
EXAMPLE_QUOTE = {"title": "午餐", "offers": [
    {"name": "米饭套餐", "price_minor": 2400}, {"name": "汤面", "price_minor": 1800},
]}
EXAMPLE_REF = r"(?:activity|route)-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"


def matches_legacy_form(run):
    # Early Web clients copied these complete combinations from their sample button.
    # Preserve the original input since a matching combination is not proof of authorship.
    graph = run["graph"]
    if graph["definition_version"] != 1:
        return False
    fields = run.get("inputs", {})
    same_places = fields.get("origin") == "30.6570,104.0667" and fields.get("destination") == "30.6710,104.0820"
    if graph["id"] == "spending.compare" and same_places and fields.get("budget_minor") == 3500 and fields.get("currency") == "CNY":
        try:
            return loads(fields.get("intent", "")) == EXAMPLE_QUOTE
        except (ValueError, TypeError):
            return False
    if graph["id"] == "mobility.departure" and same_places:
        return bool(fullmatch(EXAMPLE_REF, fields.get("route_ref", "")))
    if graph["id"] == "collaboration.activity" and fields.get("duration_min") == 60 and fullmatch(EXAMPLE_REF, fields.get("activity_ref", "")):
        try:
            interval = datetime.fromisoformat(fields["deadline_at"]) - datetime.fromisoformat(fields["window_start"])
            return interval == timedelta(hours=23)
        except (KeyError, ValueError, TypeError):
            return False
    return False


def retire_route(value):
    if isinstance(value, dict):
        if value.get("basis") == LEGACY_BASIS:
            return RETIRED_ROUTE.copy()
        if isinstance(value.get("route"), dict) and value["route"].get("basis") == LEGACY_BASIS:
            # Depart-at and feasibility were also synthesized by that adapter.
            return {key: retire_route(item) for key, item in value.items() if key not in {"depart_at", "feasible"}}
        return {key: retire_route(item) for key, item in value.items()}
    if isinstance(value, list):
        return [retire_route(item) for item in value]
    return value


def retire_run(run):
    graph = run["graph"]
    if graph["id"] not in LEGACY_GRAPHS or graph["definition_version"] != 1:
        return False
    changed = False
    outputs = retire_route(run["outputs"])
    if outputs != run["outputs"]:
        run["legacy_route_outputs"] = run["outputs"]
        run["outputs"] = outputs
        changed = True
    for node in run["nodes"].values():
        if "child" in node:
            changed = retire_run(node["child"]) or changed
        previous = node.get("outputs", {})
        outputs = retire_route(previous)
        if outputs != previous:
            node["legacy_route_outputs"] = previous
            node.update(outputs=outputs, operation_status="unavailable", detail=RETIRED_ROUTE["reason"])
            changed = True
    if changed:
        run["legacy_route_retired"] = True
        if run["state"] not in {"SUCCEEDED", "CANCELLED"}:
            run["state"] = "BLOCKED"
    return changed


def normalize_sqlite_wake(payload, stored):
    if stored is None or payload["state"] not in {"WAITING", "BLOCKED"}:
        return {}
    deadlines = [
        datetime.fromisoformat(node["expires_at"])
        for node in payload["nodes"].values()
        if node["status"] in {"WAITING", "DISPATCHED", "ACKNOWLEDGED"} and node.get("expires_at")
    ]
    if not deadlines:
        return {}
    due = min(deadlines)
    utc = due.astimezone(UTC)
    if stored == due.replace(tzinfo=None) and stored != utc.replace(tzinfo=None):
        return {"wake_at": utc}
    return {}


def upgrade():
    op.add_column("fabric_devices", sa.Column("notification_permission", sa.Boolean(), nullable=True))
    runs = sa.table("fabric_runs", sa.column("id", sa.String(36)), sa.column("payload", sa.JSON()),
                    sa.column("wake_at", sa.DateTime(timezone=True)))
    connection = op.get_bind()
    provenance = {}
    for row in connection.execute(sa.select(runs)):
        matched = matches_legacy_form(row.payload)
        retired = retire_run(row.payload)
        changes = {}
        if matched:
            row.payload["legacy_template_fields"] = True
        if matched or retired:
            provenance[row.id] = ("LEGACY_TEMPLATE_FIELDS" if matched else "RETIRED_ROUTE_ESTIMATE", retired)
            changes["payload"] = row.payload
        if retired:
            changes["wake_at"] = None
        elif connection.dialect.name == "sqlite":
            changes.update(normalize_sqlite_wake(row.payload, row.wake_at))
        if changes:
            connection.execute(runs.update().where(runs.c.id == row.id).values(**changes))
    if not provenance:
        return
    replies = sa.table("idempotency_records", sa.column("scope", sa.String(36)), sa.column("key", sa.Text()),
                       sa.column("response", sa.JSON()))
    for row in connection.execute(sa.select(replies)):
        if not isinstance(row.response, dict) or row.response.get("run_id") not in provenance:
            continue
        label, retired = provenance[row.response["run_id"]]
        response = retire_route(row.response) if retired else row.response.copy()
        response["provenance"] = label
        if retired:
            for node, old in zip(response.get("nodes", []), row.response.get("nodes", [])):
                if node.get("outputs") != old.get("outputs"):
                    node.update(status="UNAVAILABLE", operation_status="unavailable", detail=RETIRED_ROUTE["reason"])
            if response.get("state") not in {"SUCCEEDED", "CANCELLED"}:
                response["state"] = "BLOCKED"
        connection.execute(replies.update().where(replies.c.scope == row.scope, replies.c.key == row.key)
                           .values(response=response))
