from copy import deepcopy
from datetime import UTC, datetime
from typing import Annotated, Literal
from uuid import NAMESPACE_URL, UUID, uuid5

from fastapi import APIRouter, Query, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy import select

from ..api import Actor, Command, Database, meter_model
from ..goals import role_for
from ..storage import Goal, Participant, execute_once
from . import engine, planner, repair, storage

router = APIRouter(prefix="/v1", tags=["涟序引擎"])


class Body(BaseModel):
    model_config = ConfigDict(extra="forbid")


class DefinitionRef(Body):
    id: str
    version: int = Field(gt=0)


class Start(Body):
    goal_id: UUID
    definition: DefinitionRef
    inputs: dict


class Revision(Body):
    expected_revision: int = Field(gt=0)


class Vote(Revision):
    decision: Literal["approved", "rejected"]
    effect_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    summary: str | None = None


class Evaluation(Revision):
    acceptable: bool = Field(strict=True)


class Control(Revision):
    command: Literal["pause", "resume", "cancel", "retry"]
    node_id: str | None = None


class Signal(Revision):
    signal_id: UUID
    kind: str
    correlation: str
    impact_keys: list[str]
    evidence_refs: list[UUID] = Field(default_factory=list)
    inputs: dict = Field(default_factory=dict)


class Preview(Revision):
    signal_id: UUID
    base_graph_revision: int = Field(gt=0)


class Repair(Revision):
    preview_id: UUID
    base_graph_revision: int = Field(gt=0)


class Bind(Body):
    device_id: UUID
    capabilities: list[str]
    notification_permission: bool = False


class Revoke(Body):
    grant_id: UUID
    scope_revision: Literal[1]


def error_handler(request, error):
    return JSONResponse(status_code=error.status, content={"code": error.code, "detail": str(error)})


def once(db, actor, command, operation):
    return execute_once(db, actor.id, command.key, command.path, command.payload, operation)


def owner_only(state, actor):
    if state["owner"] != actor.id:
        raise engine.FabricError("DENIED", "只有发起人可进行此操作", 403)


def running(state):
    if state["state"] in {"PAUSED", "CANCELLED", "SUCCEEDED", "REPAIR_PENDING"}:
        raise engine.FabricError("STATE_CONFLICT", "当前运行状态不允许推进")


def goal_for(db, goal_id, actor, lock=False):
    goal = db.get(Goal, str(goal_id), with_for_update=lock)
    if not goal or not role_for(goal, actor):
        raise engine.FabricError("GOAL_NOT_FOUND", "找不到共享目标", 404)
    return goal


def update(db, run_id, actor, command, expected, operation, *, allow_retired=False):
    def perform():
        row, state = storage.current(db, str(run_id), actor.id, lock=True)
        storage.revision(state, expected)
        if state.get("legacy_route_retired") and not allow_retired:
            raise engine.FabricError("RETIRED_DEFINITION", "该运行使用已停用的路线估算，请新建工作流。", 422)
        result = operation(state)
        storage.advance(db, state)
        storage.save(row, state)
        if result is None:
            return storage.snapshot(state, actor.id)
        if "run_revision" in result:
            result["run_revision"] = len(state["events"])
        return result

    return once(db, actor, command, perform)


@router.get("/workflow-capabilities")
def capabilities(db: Database, actor: Actor):
    grants = storage.device_grants(db, [actor.id])[actor.id]
    return {name: {**spec, "availability": storage.capability_availability(name, spec, grants)}
            for name, spec in storage.registry().items() if not spec.get("personal_only")}


class Suggestion(Body):
    intent: str = Field(min_length=2, max_length=500)
    use_model: bool = False


@router.post("/workflow-drafts")
def suggest(body: Suggestion, db: Database, actor: Actor, request: Request):
    catalog = storage.discover(db, actor.id, production=request.app.state.production)
    return planner.suggest(body.intent, catalog, lambda: meter_model(db, actor, "fabric.draft"), use_model=body.use_model)


@router.get("/workflow-definitions")
def definitions(db: Database, actor: Actor, request: Request):
    return list(storage.discover(db, actor.id, production=request.app.state.production).values())


@router.post("/workflow-definitions", status_code=201)
def publish(graph: dict, db: Database, actor: Actor, command: Command, request: Request):
    if request.app.state.production:
        raise engine.FabricError("DENIED", "正式环境仅启用通过发布流程的工作流版本。", 403)
    return once(db, actor, command, lambda: storage.publish(db, graph))


@router.get("/workflow-runs")
def list_runs(db: Database, actor: Actor):
    query = select(storage.Run).join(Participant, Participant.goal_id == storage.Run.goal_id)
    rows = db.scalars(query.where(Participant.user_id == actor.id))
    return [storage.snapshot(row.payload, actor.id) for row in rows if actor.id in row.payload["members"]]


@router.post("/workflow-runs", status_code=201)
def start(body: Start, db: Database, actor: Actor, command: Command, request: Request):
    def create():
        goal = goal_for(db, body.goal_id, actor, lock=True)
        if role_for(goal, actor) != "owner":
            raise engine.FabricError("DENIED", "只有目标发起人能启动工作流", 403)
        if db.scalar(select(storage.Run).where(storage.Run.goal_id == goal.id)):
            raise engine.FabricError("RUN_EXISTS", "此目标已有工作流")
        definitions = storage.catalog(db, production=request.app.state.production)
        key = (body.definition.id, body.definition.version)
        graph = definitions.get(key)
        if graph is None or graph["authority"] != "shared":
            raise engine.FabricError("INVALID_DEFINITION", "请选用已发布的共享模板", 422)
        if engine.legacy_departure(graph):
            raise engine.FabricError("RETIRED_DEFINITION", engine.LEGACY_DEPARTURE_DETAIL, 422)
        if key in storage.HISTORICAL or key in storage.SUBFLOWS:
            raise engine.FabricError("INVALID_DEFINITION", "当前版本未开放此工作流。", 422)
        members = [p.user_id for p in goal.participants]
        grants = storage.device_grants(db, members)
        specs = storage.registry()
        status = storage.availability(graph, definitions, specs, grants[actor.id])
        if status["status"] == "unavailable":
            raise engine.FabricError("WORKFLOW_UNAVAILABLE", status["reason"], 422)
        storage.validate_ports(graph["inputs"], body.inputs)
        state = engine.make_run(graph, body.inputs, actor.id, members, goal.id)
        engine.advance(state, specs, definitions, grants=grants)
        row = storage.Run(id=state["run_id"], goal_id=goal.id)
        storage.save(row, state)
        db.add(row)
        return storage.snapshot(state, actor.id)

    return once(db, actor, command, create)


@router.get("/workflow-runs/{run_id}")
def read_run(run_id: UUID, db: Database, actor: Actor):
    _, state = storage.current(db, str(run_id), actor.id)
    return storage.snapshot(state, actor.id)


Page = Annotated[int, Query(ge=1, le=100)]
After = Annotated[int, Query(ge=0)]


@router.get("/workflow-runs/{run_id}/events")
def events(run_id: UUID, db: Database, actor: Actor, after: After = 0, limit: Page = 50):
    _, state = storage.current(db, str(run_id), actor.id)
    rows = state["events"][after:after + limit]
    return {"events": rows, "next_after": rows[-1]["event_seq"] if rows else after,
            "last_event_seq": len(state["events"])}


@router.post("/workflow-runs/{run_id}/commands")
def control(run_id: UUID, body: Control, db: Database, actor: Actor, command: Command):
    def change(state):
        owner_only(state, actor)
        current = state["state"]
        if body.command == "pause" and current in {"WAITING", "READY", "RUNNING", "BLOCKED"}:
            state["state"] = "PAUSED"
        elif body.command == "resume" and current == "PAUSED":
            state["state"] = "RUNNING"
        elif body.command == "cancel" and current not in {"CANCELLED", "SUCCEEDED"}:
            state["state"] = "CANCELLED"
        elif body.command == "retry" and current == "BLOCKED" and body.node_id:
            node, item = engine.find_node(state, body.node_id)
            if item["status"] != "FAILED":
                raise engine.FabricError("RECOVERY_REQUIRED", "只有结果明确失败的节点可重试")
            attempt = item.get("attempt", 1) + 1
            maximum = node.get("retry", {}).get("max_attempts", 1)
            if attempt > maximum:
                raise engine.FabricError("RETRY_LIMIT", "该节点已达到定义中的尝试上限")
            state["nodes"][node["id"]] = {**engine.new_node(item["node_epoch"]), "attempt": attempt}
            state["state"] = "RUNNING"
        else:
            raise engine.FabricError("STATE_CONFLICT", "当前状态不允许该命令")
        engine.record(state, "RUN_COMMAND", command=body.command)

    return update(db, run_id, actor, command, body.expected_revision, change, allow_retired=body.command == "cancel")


@router.post("/workflow-runs/{run_id}/approvals/{approval_id}/votes")
def vote(run_id: UUID, approval_id: UUID, body: Vote, db: Database, actor: Actor, command: Command):
    def change(state):
        running(state)
        engine.vote(state, str(approval_id), actor.id, body.decision, body.effect_digest)
        item = next(item for item in state["nodes"].values() if item.get("approval_id") == str(approval_id))
        return {"approval_id": str(approval_id), "status": item.get("outcome") or "waiting", "run_revision": len(state["events"])}

    return update(db, run_id, actor, command, body.expected_revision, change)


@router.post("/workflow-runs/{run_id}/evaluations/{node_id}")
def evaluate(run_id: UUID, node_id: str, body: Evaluation, db: Database, actor: Actor, command: Command):
    def change(state):
        running(state)
        node, item = engine.find_node(state, node_id)
        if node.get("capability") != "local.schedule.evaluate@1" or item["status"] not in {"ACKNOWLEDGED", "DISPATCHED"}:
            raise engine.FabricError("STATE_CONFLICT", "此节点没有等待可行性反馈")
        if actor.id not in item["subjects"] or actor.id in item["answers"]:
            raise engine.FabricError("DENIED", "该反馈不属于当前参与者", 403)
        if engine.instant(item["expires_at"]) <= datetime.now(UTC):
            raise engine.FabricError("STALE_NODE", "可行性节点已到期")
        engine.record(state, "NODE_EVALUATED", node_id=node_id, source="user")
        engine.device_answer(state, node, actor.id, {"acceptable": body.acceptable}, "USER_REPORTED")

    return update(db, run_id, actor, command, body.expected_revision, change)


@router.post("/workflow-runs/{run_id}/signals", status_code=202)
def signal(run_id: UUID, body: Signal, db: Database, actor: Actor, command: Command):
    def change(state):
        owner_only(state, actor)
        value = body.model_dump(mode="json", exclude={"expected_revision"})
        if any(item["signal_id"] == value["signal_id"] for item in state["signals"]):
            raise engine.FabricError("SIGNAL_EXISTS", "信号已登记")
        if body.inputs:
            storage.validate_ports(state["graph"]["inputs"], {**state["inputs"], **body.inputs})
        event = engine.record(state, "SIGNAL_ACCEPTED", signal_id=value["signal_id"], signal_kind=value["kind"])
        state["signals"].append({**value, "received_at": event["occurred_at"]})
        return {"signal_id": value["signal_id"], "event_seq": event["event_seq"]}

    return update(db, run_id, actor, command, body.expected_revision, change)


@router.post("/workflow-runs/{run_id}/repair-previews", status_code=202)
def preview(run_id: UUID, body: Preview, db: Database, actor: Actor, command: Command):
    def change(state):
        owner_only(state, actor)
        if state["graph_revision"] != body.base_graph_revision or state["state"] == "CANCELLED":
            raise engine.FabricError("STALE_REVISION", "请选择当前运行版本")
        triggering = next((item for item in state["signals"] if item["signal_id"] == str(body.signal_id)), None)
        if not triggering:
            raise engine.FabricError("SIGNAL_NOT_FOUND", "找不到触发事件", 404)
        return repair.preview(state, triggering, storage.registry())

    return update(db, run_id, actor, command, body.expected_revision, change)


@router.get("/workflow-runs/{run_id}/repair-previews/{preview_id}")
def read_preview(run_id: UUID, preview_id: UUID, db: Database, actor: Actor):
    _, state = storage.current(db, str(run_id), actor.id)
    item = state["previews"].get(str(preview_id))
    if item is None:
        raise engine.FabricError("PREVIEW_NOT_FOUND", "找不到修复预览", 404)
    return {key: value for key, value in item.items() if key != "changes"}


@router.post("/workflow-runs/{run_id}/repairs")
def apply(run_id: UUID, body: Repair, db: Database, actor: Actor, command: Command):
    def change(state):
        owner_only(state, actor)
        item = state["previews"].get(str(body.preview_id))
        if not item or state["graph_revision"] != body.base_graph_revision or state["state"] == "CANCELLED":
            raise engine.FabricError("STALE_REVISION", "修复预览已过期")
        repair.apply(state, item, storage.registry())

    return update(db, run_id, actor, command, body.expected_revision, change)


@router.post("/devices", status_code=201)
def bind(body: Bind, db: Database, actor: Actor, command: Command):
    def change():
        if set(body.capabilities) - engine.DEVICE_CAPABILITIES:
            raise engine.FabricError("UNSUPPORTED_DEVICE", "当前设备适配器未注册该能力", 422)
        if "local.notice.remind@1" in body.capabilities and not body.notification_permission:
            raise engine.FabricError("DEVICE_PERMISSION_REQUIRED", engine.NOTICE_CONNECTION_DETAIL, 422)
        key = str(body.device_id)
        device = db.get(storage.Device, key)
        if device and device.actor != actor.id:
            raise engine.FabricError("DENIED", "设备已绑定其他身份", 403)
        if device:
            device.capabilities = body.capabilities
            device.notification_permission = body.notification_permission
        else:
            db.add(storage.Device(id=key, actor=actor.id, capabilities=body.capabilities,
                                  notification_permission=body.notification_permission))
        return {"device_id": key, "state": "bound"}

    return once(db, actor, command, change)


def device_for(db, device_id, actor):
    device = db.get(storage.Device, str(device_id))
    if device is None or device.actor != actor.id or not device.capabilities:
        raise engine.FabricError("DEVICE_NOT_FOUND", "设备未绑定或已撤销", 404)
    return device


def collect_dispatches(state, device, actor):
    now = datetime.now(UTC)
    for node in state["graph"]["nodes"]:
        if node.get("capability") not in device.capabilities:
            continue
        # A previously acknowledged dispatch can finish after an upgrade.
        item = state["nodes"][node["id"]]
        if (node["capability"] not in storage.authorized_device_capabilities(device)
                and actor.id not in item.get("dispatches", {})):
            continue
        message = engine.pending(state, node, actor.id, device.id, now)
        if message:
            yield node, {
                **message, "message_id": str(uuid5(NAMESPACE_URL, message["dispatch_id"] + ":dispatch")),
                "issuer_subject_id": state["owner"], "participant_id": actor.id, "scope_revision": 1,
                "capability": node["capability"], "grant_refs": [device.id],
                "approval_refs": state["nodes"][node["id"]]["approval_refs"],
                "not_before": state["nodes"][node["id"]]["created_at"],
                "lease_expires_at": state["nodes"][node["id"]]["expires_at"],
                "args": state["nodes"][node["id"]]["args"],
            }


@router.get("/devices/{device_id}/dispatches")
def inbox(device_id: UUID, db: Database, actor: Actor, after: After = 0, limit: Page = 50):
    device = device_for(db, device_id, actor)
    rows = db.scalars(select(storage.Run).join(Participant, Participant.goal_id == storage.Run.goal_id)
                      .where(Participant.user_id == actor.id).order_by(storage.Run.id))
    pending = [value for row in rows if not engine.legacy_departure(row.payload["graph"])
               for _, value in collect_dispatches(row.payload, device, actor)]
    return {"dispatches": pending[after:after+limit], "next_after": after + min(limit, len(pending[after:]))}


def wire_change(db, actor, command, device_id, dispatch_id, run_id, callback):
    def perform():
        device = device_for(db, device_id, actor)
        row, state = storage.current(db, run_id, actor.id, lock=True)
        running(state)
        for node, dispatch in collect_dispatches(state, device, actor):
            if dispatch["dispatch_id"] == str(dispatch_id):
                result = callback(state, node, dispatch)
                storage.advance(db, state)
                storage.save(row, state)
                return result
        raise engine.FabricError("STALE_NODE", "派发已过期或已处理")

    return once(db, actor, command, perform)


def match_wire(message, dispatch, kind):
    storage.validate_schema("node-message.schema.json", message)
    keys = ("run_id", "device_id", "dispatch_id", "graph_revision", "node_id", "node_epoch", "attempt", "execution_key")
    if message["kind"] != kind or any(message[key] != dispatch[key] for key in keys):
        raise engine.FabricError("STALE_NODE", "消息与当前派发不匹配")


@router.post("/devices/{device_id}/dispatches/{dispatch_id}/ack")
def ack(device_id: UUID, dispatch_id: UUID, message: dict, db: Database, actor: Actor, command: Command):
    storage.validate_schema("node-message.schema.json", message)
    def receive(state, node, dispatch):
        match_wire(message, dispatch, "ack")
        item = state["nodes"][node["id"]]
        item.setdefault("dispatches", {})[actor.id] = dispatch
        item["status"] = "ACKNOWLEDGED"
        engine.record(state, "NODE_ACKED", node_id=node["id"])
        return {"dispatch_id": str(dispatch_id), "node_state": item["status"]}

    return wire_change(db, actor, command, device_id, dispatch_id, message["run_id"], receive)


class Evidence(Body):
    run_id: UUID
    id: UUID
    execution_key: str
    kind: Literal["DEVICE_OBSERVED", "SYSTEM_ACCEPTED", "USER_REPORTED"]
    provider_ref: str | None = None
    summary: dict
    observed_at: datetime


@router.post("/devices/{device_id}/dispatches/{dispatch_id}/evidence", status_code=201)
def evidence(device_id: UUID, dispatch_id: UUID, body: Evidence, db: Database, actor: Actor, command: Command):
    def receive(state, node, dispatch):
        if body.execution_key != dispatch["execution_key"] or set(body.summary) - {"operation"}:
            raise engine.FabricError("INVALID_EVIDENCE", "回执字段或执行键不匹配", 422)
        if node["capability"] != body.summary.get("operation"):
            raise engine.FabricError("INVALID_EVIDENCE", "回执能力不匹配", 422)
        if body.kind == "SYSTEM_ACCEPTED" and node["capability"] != "local.notice.remind@1":
            raise engine.FabricError("INVALID_EVIDENCE", "系统受理回执只适用于通知动作", 422)
        db.add(storage.Evidence(id=str(body.id), run_id=str(body.run_id), dispatch_id=str(dispatch_id),
                                payload=body.model_dump(mode="json")))
        return {"evidence_id": str(body.id)}

    return wire_change(db, actor, command, device_id, dispatch_id, str(body.run_id), receive)


@router.post("/devices/{device_id}/dispatches/{dispatch_id}/result")
def result(device_id: UUID, dispatch_id: UUID, message: dict, db: Database, actor: Actor, command: Command):
    storage.validate_schema("node-message.schema.json", message)
    def receive(state, node, dispatch):
        match_wire(message, dispatch, "result")
        item = state["nodes"][node["id"]]
        if item.get("dispatches", {}).get(actor.id) != dispatch:
            raise engine.FabricError("ACK_REQUIRED", "请先确认接收派发")
        if message["status"] == "succeeded":
            storage.validate_ports(storage.registry()[node["capability"]]["outputs"], message["outputs"])
            evidence_kinds = {}
            for ref in message["evidence_refs"]:
                row = db.get(storage.Evidence, ref)
                if not row or row.dispatch_id != str(dispatch_id) or row.payload["execution_key"] != dispatch["execution_key"]:
                    raise engine.FabricError("INVALID_EVIDENCE", "需要当前派发的执行回执", 422)
                evidence_kinds[ref] = row.payload["kind"]
            if node["capability"] == "local.notice.remind@1":
                observations = {ref for ref, kind in evidence_kinds.items() if kind in {"SYSTEM_ACCEPTED", "DEVICE_OBSERVED"}}
                ref = message["outputs"]["receipt_ref"]
                if not observations or ref not in observations | {dispatch["execution_key"], dispatch["dispatch_id"]}:
                    raise engine.FabricError("INVALID_EVIDENCE", "提醒回执需要当前派发的系统通知受理记录", 422)
                receipt_kind = "SYSTEM_ACCEPTED"
            else:
                if "DEVICE_OBSERVED" not in evidence_kinds.values():
                    raise engine.FabricError("INVALID_EVIDENCE", "本机评估需要当前派发的设备记录", 422)
                receipt_kind = "DEVICE_OBSERVED"
            engine.record(state, "NODE_RESULT_RECORDED", node_id=node["id"],
                          execution_key=dispatch["execution_key"], evidence_refs=message["evidence_refs"],
                          evidence_kinds=evidence_kinds, receipt_kind=receipt_kind, status="succeeded")
            engine.device_answer(state, node, actor.id, message["outputs"], receipt_kind)
        else:
            item.update(status="UNKNOWN" if message["status"] == "unknown" else "FAILED", detail=message["error_code"])
            engine.record(state, "NODE_RESULT_RECORDED", node_id=node["id"], status=item["status"])
        return {"dispatch_id": str(dispatch_id), "node_state": item["status"]}

    return wire_change(db, actor, command, device_id, dispatch_id, message["run_id"], receive)


@router.post("/permissions/revoke")
def revoke(body: Revoke, db: Database, actor: Actor, command: Command):
    def change():
        device = device_for(db, body.grant_id, actor)
        device.capabilities = []
        device.notification_permission = False
        return {"grant_id": device.id, "scope_revision": 1, "state": "revoked"}

    return once(db, actor, command, change)
