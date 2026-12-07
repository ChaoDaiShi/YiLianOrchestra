from copy import deepcopy
from datetime import UTC, datetime
from json import loads
from os import environ
from pathlib import Path

from jsonschema import Draft202012Validator, FormatChecker
from sqlalchemy import JSON, DateTime, ForeignKey, Integer, String, Text, select
from sqlalchemy.orm import Mapped, mapped_column

from ..storage import Base
from . import engine
from .compiler import ContractError, is_literal, subflow_depth, validate_flow

CONTRACTS = Path(environ.get("FABRIC_CONTRACTS", Path(__file__).resolve().parents[3] / "contracts" / "fabric"))


def read(path):
    return loads(path.read_text(encoding="utf8"))


class Definition(Base):
    __tablename__ = "fabric_definitions"
    id: Mapped[str] = mapped_column(Text, primary_key=True)
    version: Mapped[int] = mapped_column(Integer, primary_key=True)
    payload: Mapped[dict] = mapped_column(JSON)


class Run(Base):
    __tablename__ = "fabric_runs"
    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    goal_id: Mapped[str] = mapped_column(ForeignKey("shared_goals.id"), index=True, unique=True)
    payload: Mapped[dict] = mapped_column(JSON)
    wake_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), index=True)


class Device(Base):
    __tablename__ = "fabric_devices"
    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    actor: Mapped[str] = mapped_column(ForeignKey("users.id"), index=True)
    capabilities: Mapped[list] = mapped_column(JSON)


class Evidence(Base):
    __tablename__ = "fabric_evidence"
    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    run_id: Mapped[str] = mapped_column(ForeignKey("fabric_runs.id"), index=True)
    dispatch_id: Mapped[str] = mapped_column(String(36), index=True)
    payload: Mapped[dict] = mapped_column(JSON)


def catalog(db):
    paths = sorted((CONTRACTS / "examples").glob("0*-*.json"))
    paths.extend(sorted((CONTRACTS / "personal").glob("*.json")))
    built = [read(path) for path in paths]
    return {(doc["id"], doc["definition_version"]): doc for doc in [
        *built, *(item.payload for item in db.scalars(select(Definition))),
    ]}


def registry():
    return read(CONTRACTS / "capabilities.v1.json")["capabilities"]


def validate_schema(file, value):
    checker = Draft202012Validator(read(CONTRACTS / file), format_checker=FormatChecker())
    error = next(checker.iter_errors(value), None)
    if error:
        pointer = "/" + "/".join(map(str, error.absolute_path))
        raise engine.FabricError("INVALID_INPUT", f"{pointer}: {error.message}", 422)


def publish(db, graph):
    validate_schema("workflow.schema.json", graph)
    key = (graph["id"], graph["definition_version"])
    definitions = catalog(db)
    if key in definitions:
        raise engine.FabricError("DEFINITION_EXISTS", "此定义版本已经发布")
    definitions[key] = graph
    try:
        validate_flow(graph, definitions, registry())
        subflow_depth(definitions, key)
    except ContractError as error:
        raise engine.FabricError("INVALID_GRAPH", str(error), 422) from error
    db.add(Definition(id=key[0], version=key[1], payload=graph))
    return {"definition": {"id": key[0], "version": key[1]}, "digest": engine.digest(graph)}


def validate_ports(ports, values):
    if set(ports) != set(values) or any(not is_literal(values[key], spec["type"]) for key, spec in ports.items()):
        raise engine.FabricError("INVALID_INPUT", "输入字段或类型与定义不匹配", 422)


def save(row, state):
    row.payload = state
    wake = engine.next_wake(state)
    row.wake_at = engine.instant(wake) if wake else None


def current(db, run_id, actor, lock=False):
    row = db.get(Run, run_id, with_for_update=lock)
    if row is None or actor not in row.payload["members"]:
        raise engine.FabricError("RUN_NOT_FOUND", "找不到工作流", 404)
    return row, deepcopy(row.payload)


def revision(state, expected):
    if expected != len(state["events"]):
        raise engine.FabricError("STALE_REVISION", "工作流已更新，请刷新后重试")


def tick(factory):
    with factory.begin() as db:
        rows = db.scalars(select(Run).where(Run.wake_at <= datetime.now(UTC))
                          .order_by(Run.wake_at).limit(16).with_for_update(skip_locked=True)).all()
        if rows:
            definitions, capabilities = catalog(db), registry()
            for row in rows:
                state = deepcopy(row.payload)
                engine.advance(state, capabilities, definitions)
                save(row, state)


def snapshot(state, actor):
    rows = []
    for node in state["graph"]["nodes"]:
        item = state["nodes"][node["id"]]
        view = {key: item[key] for key in ("node_epoch", "status", "detail", "outputs") if key in item}
        view.update(node_id=node["id"], kind=node["kind"])
        if node["kind"] == "approval" and item["status"] == "WAITING":
            for field in ("approval_id", "effect_digest", "expires_at"):
                view[field] = item[field]
            view.update(summary=node["summary"], can_vote=actor in item["subjects"] and actor not in item["votes"],
                        votes=len(item["votes"]), required=len(item["subjects"]))
        if node.get("capability") == "local.schedule.evaluate@1" and item["status"] in {"DISPATCHED", "ACKNOWLEDGED"}:
            view["can_evaluate"] = actor in item["subjects"] and actor not in item["answers"]
            view["window"] = item["args"]
        rows.append(view)
    return {
        "run_id": state["run_id"], "goal_id": state["goal_id"], "state": state["state"],
        "run_revision": len(state["events"]), "graph_revision": state["graph_revision"],
        "last_event_seq": len(state["events"]), "nodes": rows,
        "definition": state["graph"]["id"], "title": state["graph"]["title"],
        "owner": state["owner"] == actor, "outputs": state["outputs"],
        "signals": [
            {"kind": node["signal"], "correlation": engine.resolve(node["correlation"], state)}
            for node in state["graph"]["nodes"] if node["kind"] == "wait" and node["mode"] == "event"
            and state["nodes"][node["id"]]["status"] == "WAITING"
        ] if state["owner"] == actor and state["state"] == "WAITING" else [],
    }
