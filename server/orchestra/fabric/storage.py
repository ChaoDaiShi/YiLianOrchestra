from copy import deepcopy
from datetime import UTC, datetime
from json import loads
from os import environ
from pathlib import Path

from jsonschema import Draft202012Validator, FormatChecker
from sqlalchemy import JSON, Boolean, DateTime, ForeignKey, Integer, String, Text, select
from sqlalchemy.orm import Mapped, mapped_column

from ..storage import Base
from ..traffic import AMAP_CONNECTION_DETAIL, amap_key
from . import capabilities, engine
from .compiler import ContractError, is_literal, subflow_depth, validate_flow

CONTRACTS = Path(environ.get("FABRIC_CONTRACTS", Path(__file__).resolve().parents[3] / "contracts" / "fabric"))

# Files in examples/ are fixtures unless an exact revision has been released here.
# Historical versions resolve pinned subflows in existing runs only.
RELEASED = {
    ("collaboration.activity", 1): "04-collaboration.activity.json",
    ("mobility.departure", 2): "07-mobility.departure-v2.json",
    ("spending.compare", 2): "08-spending.compare-v2.json",
    ("travel.routes", 2): "09-travel.routes-v2.json",
    ("travel.weekend", 2): "09-travel.weekend-v2.json",
}
HISTORICAL = {
    ("schedule.daily", 1): "01-schedule.daily.json",
    ("spending.compare", 1): "02-spending.compare.json",
    ("mobility.departure", 1): "03-mobility.departure.json",
    ("travel.weekend", 1): "05-travel.weekend.json",
    ("travel.routes", 1): "06-travel.routes.subflow.json",
}
OPTIONAL_ROUTE = {("spending.compare", 2), ("travel.weekend", 2)}
SUBFLOWS = {("travel.routes", 2)}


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
    notification_permission: Mapped[bool | None] = mapped_column(Boolean)


class Evidence(Base):
    __tablename__ = "fabric_evidence"
    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    run_id: Mapped[str] = mapped_column(ForeignKey("fabric_runs.id"), index=True)
    dispatch_id: Mapped[str] = mapped_column(String(36), index=True)
    payload: Mapped[dict] = mapped_column(JSON)


def catalog(db, *, production=False):
    definitions = {} if production else {
        (item.id, item.version): item.payload for item in db.scalars(select(Definition))
    }
    for key, filename in (HISTORICAL | RELEASED).items():
        graph = read(CONTRACTS / "examples" / filename)
        if key != graph_key(graph):
            raise RuntimeError(f"Workflow file {filename} does not match registered revision {key}")
        definitions[key] = graph
    return definitions


def graph_key(graph):
    return graph["id"], graph["definition_version"]


def authorized_device_capabilities(device):
    return {name for name in device.capabilities if
            name != "local.notice.remind@1" or device.notification_permission}


def device_grants(db, actor_ids):
    result = {actor_id: set() for actor_id in actor_ids}
    for device in db.scalars(select(Device).where(Device.actor.in_(actor_ids))):
        result[device.actor].update(authorized_device_capabilities(device))
    return result


def dependencies(graph, definitions, specs, *, child=False):
    key = graph_key(graph)
    subflow_depth(definitions, key)
    validate_schema("workflow.schema.json", graph)
    validate_flow(graph, definitions, specs)
    for node in graph["nodes"]:
        if node["kind"] == "call":
            name = node["capability"]
            if child and specs[name]["placement"] == "local":
                raise ContractError("子流程内的本机派发暂未接入客户端。")
            yield name
        elif child and (node["kind"] == "approval" or node["kind"] == "wait" and node.get("mode") == "event"):
            raise ContractError("子流程内的独立审批与用户信号暂未接入客户端。")
        elif node["kind"] == "subflow":
            ref = node["definition"]
            yield from dependencies(definitions[(ref["id"], ref["version"])], definitions, specs, child=True)


def capability_availability(name, spec, grants):
    if spec.get("deprecated") or not (capabilities.supports(name) or name in engine.DEVICE_CAPABILITIES):
        return {"status": "unavailable", "reason": f"当前版本未接入能力 {name}。"}
    if name == "local.notice.remind@1" and name not in grants:
        return {"status": "unavailable", "reason": engine.NOTICE_CONNECTION_DETAIL}
    if name == "cloud.travel.driving_route@1" and not amap_key():
        return {"status": "unavailable", "reason": AMAP_CONNECTION_DETAIL}
    return {"status": "available"}


def availability(graph, definitions, specs, grants):
    try:
        required = set(dependencies(graph, definitions, specs))
    except (ContractError, engine.FabricError):
        return {"status": "unavailable", "reason": "模板未通过当前运行时的契约校验。"}
    limited = None
    for name in sorted(required):
        status = capability_availability(name, specs[name], grants)
        if status["status"] == "unavailable":
            if (name == "cloud.travel.driving_route@1" and graph_key(graph) in OPTIONAL_ROUTE
                    and status["reason"] == AMAP_CONNECTION_DETAIL):
                limited = {"status": "limited", "reason": AMAP_CONNECTION_DETAIL}
            else:
                return status
    return limited or {"status": "available"}


def discover(db, actor_id, *, production=False):
    definitions = catalog(db, production=production)
    grants = device_grants(db, [actor_id])[actor_id]
    specs = registry()
    return {
        key: {**graph, "availability": availability(graph, definitions, specs, grants)}
        for key, graph in definitions.items()
        if key not in HISTORICAL and key not in SUBFLOWS and graph["authority"] == "shared"
    }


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
        specs = registry()
        names = set(dependencies(graph, definitions, specs))
    except ContractError as error:
        raise engine.FabricError("INVALID_GRAPH", str(error), 422) from error
    if graph["authority"] != "shared" or any(
        specs[name].get("deprecated") or not (capabilities.supports(name) or name in engine.DEVICE_CAPABILITIES)
        for name in names
    ):
        raise engine.FabricError("WORKFLOW_UNAVAILABLE", "工作流包含当前共享运行时未接入的能力。", 422)
    db.add(Definition(id=key[0], version=key[1], payload=graph))
    return {"definition": {"id": key[0], "version": key[1]}, "digest": engine.digest(graph)}


def validate_ports(ports, values):
    if set(ports) != set(values) or any(not is_literal(values[key], spec["type"]) for key, spec in ports.items()):
        raise engine.FabricError("INVALID_INPUT", "输入字段或类型与定义不匹配", 422)


def save(row, state):
    row.payload = state
    wake = engine.next_wake(state)
    row.wake_at = engine.instant(wake).astimezone(UTC) if wake else None


def current(db, run_id, actor, lock=False):
    row = db.get(Run, run_id, with_for_update=lock)
    if row is None or actor not in row.payload["members"]:
        raise engine.FabricError("RUN_NOT_FOUND", "找不到工作流", 404)
    return row, deepcopy(row.payload)


def revision(state, expected):
    if expected != len(state["events"]):
        raise engine.FabricError("STALE_REVISION", "工作流已更新，请刷新后重试")


def advance(db, state):
    engine.advance(state, registry(), catalog(db),
                   grants=device_grants(db, state["members"]))


def tick(factory):
    with factory.begin() as db:
        rows = db.scalars(select(Run).where(Run.wake_at <= datetime.now(UTC))
                          .order_by(Run.wake_at).limit(16).with_for_update(skip_locked=True)).all()
        if rows:
            for row in rows:
                state = deepcopy(row.payload)
                advance(db, state)
                save(row, state)


def snapshot(state, actor):
    rows = []
    for node in state["graph"]["nodes"]:
        item = state["nodes"][node["id"]]
        view = {key: item[key] for key in (
            "node_epoch", "status", "detail", "outputs", "receipt_kind", "operation_status",
        ) if key in item}
        view.update(node_id=node["id"], kind=node["kind"])
        if item.get("operation_status") == "unavailable":
            view["status"] = "UNAVAILABLE"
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
        **({"provenance": "LEGACY_TEMPLATE_FIELDS"} if state.get("legacy_template_fields") else
           {"provenance": "RETIRED_ROUTE_ESTIMATE"} if state.get("legacy_route_retired") else {}),
        "signals": [
            {"kind": node["signal"], "correlation": engine.resolve(node["correlation"], state)}
            for node in state["graph"]["nodes"] if node["kind"] == "wait" and node["mode"] == "event"
            and state["nodes"][node["id"]]["status"] == "WAITING"
        ] if state["owner"] == actor and state["state"] == "WAITING" else [],
    }
