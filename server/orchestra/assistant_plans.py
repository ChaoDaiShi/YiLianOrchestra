"""Reviewable assistant plans over existing typed executors."""

from copy import deepcopy
from json import dumps
from typing import Literal
from uuid import UUID, uuid4

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field, TypeAdapter, ValidationError
from sqlalchemy import BigInteger, ForeignKey, JSON, String, select, update
from sqlalchemy.orm import Mapped, mapped_column

from . import capability_hub, deepseek, lifeatlas, taskbridge, taskbridge_routes, traffic
from .api import Actor, Database, meter_model
from .fabric import engine, routes as fabric
from .fabric.storage import Run, snapshot
from .storage import Base, execute_once


router = APIRouter(prefix="/v1/assistant", tags=["Assistant plans"])
ToolName = Literal["knowledge.search", "knowledge.situations", "choices.compare", "route.driving", "bridge.lookup", "bridge.render", "fabric.start", "mcp.read"]


class Plan(Base):
    __tablename__ = "assistant_plans"
    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    revision: Mapped[int]
    payload: Mapped[dict] = mapped_column(JSON)
    created_at: Mapped[int] = mapped_column(BigInteger)


class StrictBody(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)


class Knowledge(StrictBody):
    query: str = Field(min_length=1, max_length=120)


class Situations(StrictBody):
    topic: lifeatlas.Topic | None = None


class Quote(StrictBody):
    name: str = Field(min_length=1, max_length=80)
    price_minor: int = Field(ge=0, le=1_000_000_000)
    minutes: int | None = Field(default=None, ge=0, le=100_000)


class Compare(StrictBody):
    offers: list[Quote] = Field(min_length=2, max_length=12)
    budget_minor: int | None = Field(default=None, ge=0, le=1_000_000_000)


class Route(StrictBody):
    origin: str = Field(min_length=1, max_length=100)
    destination: str = Field(min_length=1, max_length=100)
    city: str = Field(default="", max_length=60)


class BridgeLookup(StrictBody):
    device_id: UUID
    filename: str
    size_bytes: int | None = None


class BridgeRender(StrictBody):
    task_id: UUID
    candidate_id: UUID
    frame: int = Field(ge=0, le=taskbridge.MAX_FRAME)
    expected_revision: int = Field(ge=1)


class McpRead(StrictBody):
    source_id: str = Field(min_length=1, max_length=120)
    tool: str = Field(min_length=1, max_length=160)
    arguments: dict


class ResultRef(StrictBody):
    step: int = Field(ge=0, le=5)
    output: Literal["task_id", "items"]


class ProposedStep(StrictBody):
    tool: ToolName
    arguments: dict = Field(default_factory=dict)
    depends_on: list[int] | None = None
    bindings: dict[str, ResultRef] = Field(default_factory=dict)


class CreatePlan(StrictBody):
    intent: str = Field(min_length=2, max_length=1000)
    model_consent: bool = False
    steps: list[ProposedStep] | None = Field(default=None, min_length=1, max_length=6)


class Advance(StrictBody):
    expected_revision: int = Field(ge=1)
    approve: Literal[True]
    arguments: dict | None = None
    step_index: int | None = Field(default=None, ge=0, le=5)
    request_id: UUID | None = None


class Revise(StrictBody):
    expected_revision: int = Field(ge=1)
    steps: list[ProposedStep] = Field(min_length=1, max_length=6)
    mode: Literal["replace_pending", "append"] = "replace_pending"


class Cancel(StrictBody):
    expected_revision: int = Field(ge=1)


class Pause(Cancel):
    paused: bool


TOOLS = {
    "knowledge.search": ("检索知涟公共知识", Knowledge, "当前有效的知识版本与来源"),
    "knowledge.situations": ("按问题查知涟知识", Situations, "审核状态和条目版本"),
    "choices.compare": ("比较已提供的报价", Compare, "按本人提交的报价、预算和可选耗时复算"),
    "route.driving": ("查询高德驾车路线", Route, "高德返回的距离、用时和查询时间"),
    "bridge.lookup": ("在已授权 Windows 目录查找工程", BridgeLookup, "涟桥候选与后续可核验 PNG"),
    "bridge.render": ("核对所选工程并批准渲染", BridgeRender, "原任务候选、Windows 渲染回执与 PNG 摘要"),
    "fabric.start": ("启动已登记的共享工作流", fabric.Start, "涟序运行、节点状态与证据"),
    "mcp.read": ("调用已授权的 MCP 只读工具", McpRead, "上游请求 ID 与实际工具结果"),
}
OUTPUT_TYPES = {"bridge.lookup": {"task_id": "uuid"}, "knowledge.search": {"items": "array"}}

FORM_LABELS = {
    "query": "知识关键词", "topic": "知识主题", "offers": "候选报价", "budget_minor": "预算（元，选填）",
    "origin": "起点", "destination": "终点", "city": "城市（选填）", "device_id": "执行电脑",
    "filename": "工程文件名", "size_bytes": "文件大小（字节，选填）", "candidate_id": "工程候选", "frame": "帧号",
}


def tool_catalog(db, actor, production):
    devices = db.scalars(select(taskbridge.Device).where(taskbridge.Device.user_id == actor.id)).all()
    now = taskbridge.clock()
    reasons = {
        "route.driving": None if traffic.amap_key() else traffic.AMAP_CONNECTION_DETAIL,
        "bridge.lookup": None if any(taskbridge.device_online(device, now) and taskbridge.can_execute(device, "blend.lookup")
                                      for device in devices) else "请配对 Windows 代理，设置授权目录并启动代理。",
        "bridge.render": None if any(taskbridge.device_online(device, now) and taskbridge.can_execute(device, "blend.render.preview")
                                      for device in devices) else "请启动已安装 Blender 的 Windows 代理。",
        "fabric.start": None if any(item["availability"]["status"] != "unavailable" for item in
                                      fabric.storage.discover(db, actor.id, production=production).values()) else "暂无可运行的共享流程。",
        "mcp.read": None if any(source.auth_file is None or capability_hub.token_for(source) for source in
                                  capability_hub.sources_for(actor)[1]) else "请由管理员配置并授权只读 MCP 来源。",
    }
    return [{"id": ident, "label": title, "schema": model.model_json_schema(), "verification": proof,
             "availability": "unavailable" if reasons.get(ident) else ("available" if ident == "knowledge.search" else "configured"),
             "reason": reasons.get(ident), "authorization": "确认本步骤后执行"}
            for ident, (title, model, proof) in TOOLS.items()]


@router.get("/tools")
def tools(db: Database, actor: Actor, request: Request):
    return tool_catalog(db, actor, request.app.state.production)


def draft_steps(steps, prior=()):
    result = []
    for step in steps:
        _, fields, _ = TOOLS[step.tool]
        previous = [*prior, *result]
        index = len(previous)
        dependencies = step.depends_on if step.depends_on is not None else ([index - 1] if index else [])
        if len(dependencies) != len(set(dependencies)) or any(not 0 <= ref < index for ref in dependencies):
            raise HTTPException(422, "执行依赖必须引用不重复的前置步骤。")
        if set(step.arguments) - set(fields.model_fields) or set(step.arguments) & set(step.bindings):
            raise HTTPException(422, "工具参数包含当前契约未声明的字段。")
        properties = fields.model_json_schema()["properties"]
        for field, ref in step.bindings.items():
            if ref.step not in dependencies or field not in properties:
                raise HTTPException(422, "输入绑定必须引用已声明的依赖和参数。")
            output_type = OUTPUT_TYPES.get(previous[ref.step]["tool"], {}).get(ref.output)
            target_type = properties[field].get("format") or properties[field].get("type")
            if not output_type or output_type != target_type:
                raise HTTPException(422, "前置输出与后续输入的类型不兼容。")
        if step.tool == "bridge.render" and step.bindings.get("task_id") is None:
            raise HTTPException(422, "渲染必须绑定当前计划的真实查找任务。")
        result.append({**step.model_dump(mode="json"), "depends_on": dependencies,
                       "state": "WAITING_APPROVAL", "result": None, "error": None})
    return result


def model_steps(body, db, actor, production):
    if not body.model_consent:
        raise HTTPException(422, "请添加步骤，或明确允许将本次描述发给 DeepSeek。")
    if not deepseek.key():
        raise HTTPException(503, deepseek.CONNECTION_DETAIL)
    catalog = [entry for entry in tool_catalog(db, actor, production) if entry["availability"] != "unavailable"]
    meter_model(db, actor, "assistant.plan")
    reply = deepseek.complete_json(
        "按用户目标排序选择工具。只输出 JSON，结构为 {\"steps\":[{\"tool\":\"工具ID\",\"arguments\":{}}]}。"
        "只填原文明确给出的参数。不要发明任务、设备、来源、账号或执行结果。找不到工具则返回空 steps。"
        + dumps(catalog, ensure_ascii=False), body.intent, max_tokens=1800,
    )
    if reply is None:
        raise HTTPException(503, "DeepSeek 未返回计划，可以手动添加步骤。")
    try:
        proposed = TypeAdapter(list[ProposedStep]).validate_python(reply.get("steps"))
    except ValidationError as error:
        raise HTTPException(422, "模型计划不符合已登记的工具契约。") from error
    available = {item["id"] for item in catalog}
    if not 1 <= len(proposed) <= 6 or any(step.tool not in available for step in proposed):
        raise HTTPException(422, "模型未找到可用的步骤，请明确目标或连接所需能力。")
    return proposed


def owner_plan(db, actor, plan_id):
    row = db.scalar(select(Plan).where(Plan.id == str(plan_id), Plan.user_id == actor.id))
    if row is None:
        raise HTTPException(404, "找不到该计划。")
    return row


COMPLETED = {"VERIFIED", "INTERNAL_COMPLETED"}
APPROVABLE = {"WAITING_APPROVAL", "WAITING_PARAMETERS", "FAILED"}


def bound_arguments(step, steps):
    return {
        field: (steps[ref["step"]]["result"] or {}).get(ref["output"])
        for field, ref in step.get("bindings", {}).items()
    }


def read_executor(db, step, owner, split_lookup):
    result = step["result"]
    if step["tool"] in {"bridge.lookup", "bridge.render"}:
        task = db.get(taskbridge.Task, result["task_id"])
        if task is None or task.user_id != owner:
            step.update(state="UNKNOWN", error="原执行器记录不可读取。")
            return
        status = task.status
        expired = status == "ACKNOWLEDGED" and (task.lease_until or 0) < taskbridge.clock()
        result["executor_state"] = "UNKNOWN" if expired else status
        if split_lookup and task.candidates:
            step["state"] = "VERIFIED"
            result["candidates"] = task.candidates
        elif status == "VERIFIED" and task.receipt:
            step["state"] = "VERIFIED"
            result["receipt"] = task.receipt
        elif expired or status in {"FAILED", "UNKNOWN", "CANCELLED"}:
            step.update(state=result["executor_state"], error=task.error or ("已接收，等待可核验回执。" if expired else None))
    elif step["tool"] == "fabric.start":
        run = db.get(Run, result["run_id"])
        if run:
            view = snapshot(run.payload, owner)
            result["executor_state"] = view["state"]
            if view["state"] == "SUCCEEDED":
                step["state"] = "INTERNAL_COMPLETED"
                result["nodes"] = view["nodes"]
            elif view["state"] in {"FAILED", "BLOCKED", "CANCELLED"}:
                step["state"] = view["state"]


def form_for(db, step, steps, owner):
    title, contract, verification = TOOLS[step["tool"]]
    schema = contract.model_json_schema()
    properties = schema["properties"]
    bound = bound_arguments(step, steps)
    defaults, choices = {}, {}
    if step["tool"] == "bridge.render" and bound.get("task_id"):
        task = db.get(taskbridge.Task, str(bound["task_id"]))
        if task and task.user_id == owner and task.status == "APPROVAL_REQUIRED":
            defaults["expected_revision"] = task.revision
            choices["candidate_id"] = [{"value": item["id"], "label": item["path"], "sha256": item["sha256"],
                                         "size_bytes": item["size_bytes"]} for item in task.candidates]
    hidden = {*bound, "expected_revision"} if step["tool"] == "bridge.render" else set(bound)
    return {"title": title, "verification": verification, "defaults": defaults, "choices": choices,
            "fields": [{"name": name, "label": FORM_LABELS.get(name, value.get("title", name)), "schema": value,
                        "required": name in schema.get("required", [])} for name, value in properties.items() if name not in hidden]}


def plan_view(db, row):
    payload = deepcopy(row.payload)
    steps = payload["steps"]
    split_lookups = {step["bindings"]["task_id"]["step"] for step in steps
                     if step["tool"] == "bridge.render" and step.get("bindings", {}).get("task_id")}
    for index, step in enumerate(steps):
        step.setdefault("depends_on", [index - 1] if index else [])
        step["label"] = TOOLS[step["tool"]][0]
        if step["state"] == "SUBMITTED":
            read_executor(db, step, row.user_id, index in split_lookups)
    for index, step in enumerate(steps):
        if row.payload["steps"][index]["state"] == "SUBMITTED" or step["state"] not in APPROVABLE:
            continue
        if not all(steps[index]["state"] in COMPLETED for index in step["depends_on"]):
            step["state"] = "WAITING_DEPENDENCIES"
            continue
        form = form_for(db, step, steps, row.user_id)
        step["form"] = form
        if step["state"] == "WAITING_APPROVAL" and any(field["required"] and step["arguments"].get(field["name"]) is None
                                                      for field in form["fields"]):
            step["state"] = "WAITING_PARAMETERS"
    return {"id": row.id, "revision": row.revision, **payload}


@router.get("/plans")
def list_plans(db: Database, actor: Actor):
    rows = db.scalars(select(Plan).where(Plan.user_id == actor.id).order_by(Plan.created_at.desc(), Plan.id).limit(50))
    return [plan_view(db, row) for row in rows]


@router.get("/plans/{plan_id}")
def read_plan(plan_id: UUID, db: Database, actor: Actor):
    return plan_view(db, owner_plan(db, actor, plan_id))


@router.post("/plans", status_code=201)
def create_plan(body: CreatePlan, db: Database, actor: Actor, request: Request):
    proposed = body.steps if body.steps is not None else model_steps(body, db, actor, request.app.state.production)
    result = persist_plan(db, actor, body.intent, proposed, "USER_CREATED" if body.steps is not None else "MODEL_PROPOSED")
    db.commit()
    return result


def persist_plan(db, actor, intent, proposed, source):
    row = Plan(id=str(uuid4()), user_id=actor.id, revision=1, created_at=taskbridge.clock(), payload={
        "intent": intent, "steps": draft_steps(proposed), "cancelled": False, "paused": False, "source": source,
    })
    db.add(row)
    return plan_view(db, row)


def claim_revision(db, row, expected):
    if row.payload["cancelled"] or row.revision != expected:
        raise HTTPException(409, "计划已更新或取消，请重新读取。")
    if db.execute(update(Plan).where(Plan.id == row.id, Plan.revision == expected).values(revision=expected + 1)).rowcount != 1:
        raise HTTPException(409, "计划已更新，请重新读取。")


def execute_tool(tool, arguments, db, actor, request):
    if tool == "knowledge.search":
        catalog = lifeatlas.search_knowledge(arguments.query, None, None)
        return "VERIFIED", {"items": [item.model_dump(mode="json") for item in catalog.items
                                     if item.availability == "available"][:10], "source": "LifeAtlas"}
    if tool == "knowledge.situations":
        return "VERIFIED", {**lifeatlas.current_situations(arguments.topic).model_dump(mode="json"), "source": "LifeAtlas"}
    if tool == "choices.compare":
        offers = sorted(arguments.offers, key=lambda quote: (quote.price_minor, quote.minutes is None, quote.minutes or 0))
        return "INTERNAL_COMPLETED", {
            "source": "USER_PROVIDED", "budget_minor": arguments.budget_minor,
            "ranking": [{**quote.model_dump(), "within_budget": arguments.budget_minor is None or quote.price_minor <= arguments.budget_minor}
                        for quote in offers],
        }
    if tool == "route.driving":
        return "VERIFIED", traffic.driving(arguments.origin, arguments.destination, arguments.city)
    if tool == "bridge.lookup":
        values = taskbridge.CreateTask(request_id=uuid4(), **arguments.model_dump())
        device = db.get(taskbridge.Device, str(values.device_id))
        if device is None or device.user_id != actor.id or not taskbridge.device_online(device, taskbridge.clock()):
            raise HTTPException(409, "所选 Windows 代理当前不可用，请重新核对设备。")
        task = taskbridge.create_task(db, actor.id, values, taskbridge.clock())
        return "SUBMITTED", {"task_id": task.id, "executor_state": task.status}
    if tool == "bridge.render":
        approval = taskbridge.ApproveTask(candidate_id=arguments.candidate_id, frame=arguments.frame,
                                         expected_revision=arguments.expected_revision)
        task = taskbridge_routes.authorize_render(arguments.task_id, approval, db, actor, request.app.state.production)
        return "SUBMITTED", {"task_id": task.id, "executor_state": task.status}
    if tool == "fabric.start":
        # Uses the same owner, permission and availability checks as the Fabric route.
        run = fabric.create_run(arguments, db, actor, request.app.state.production)
        return "SUBMITTED", {"run_id": run["run_id"], "executor_state": run["state"]}
    response = capability_hub.call_tool(arguments.source_id,
                                       capability_hub.Call(tool=arguments.tool, arguments=arguments.arguments), actor)
    if response["status"] != "available":
        raise HTTPException(409, response.get("message", "MCP 未返回可用结果。"))
    return "VERIFIED", response


@router.post("/plans/{plan_id}/advance")
def advance_plan(plan_id: UUID, body: Advance, db: Database, actor: Actor, request: Request):
    def advance():
        row = owner_plan(db, actor, plan_id)
        advance_step(db, row, actor, request, body)
        return {"plan_id": row.id}

    if body.request_id:
        execute_once(db, actor.id, "plan-step:" + str(body.request_id), f"/v1/assistant/plans/{plan_id}/advance",
                     body.model_dump(mode="json"), advance)
    else:
        advance()
        db.commit()
    return plan_view(db, owner_plan(db, actor, plan_id))


def advance_step(db, row, actor, request, body):
    if row.payload.get("paused"):
        raise HTTPException(409, "计划已暂停，请恢复后再批准步骤。")
    current = plan_view(db, row)
    position = body.step_index if body.step_index is not None else next(
        (index for index, step in enumerate(current["steps"]) if step["state"] in APPROVABLE), None)
    if position is None or position >= len(current["steps"]) or current["steps"][position]["state"] not in APPROVABLE:
        raise HTTPException(409, "当前没有可批准的下一步。")
    payload = deepcopy(row.payload)
    step = payload["steps"][position]
    if step["state"] == "SUBMITTED":
        raise HTTPException(409, "请先在原执行器中核对已派发任务，再修改计划。")
    arguments = step["arguments"] if body.arguments is None else body.arguments
    bindings = bound_arguments(step, current["steps"])
    if set(bindings) & set(arguments):
        raise HTTPException(422, "绑定的参数由前置步骤提供，不接受覆盖。")
    try:
        values = TOOLS[step["tool"]][1].model_validate({**arguments, **bindings})
    except ValidationError as error:
        raise HTTPException(422, "请补齐或更正工具所需参数。") from error
    claim_revision(db, row, body.expected_revision)
    step["arguments"] = values.model_dump(mode="json", exclude=set(bindings))
    try:
        with db.begin_nested():
            step["state"], step["result"] = execute_tool(step["tool"], values, db, actor, request)
            step["error"] = None
    except (HTTPException, engine.FabricError, traffic.TrafficUnavailable, OSError, ValidationError) as error:
        step.update(state="FAILED", result=None, error=str(getattr(error, "detail", str(error))))
    row.payload = payload


@router.post("/plans/{plan_id}/revise")
def revise_plan(plan_id: UUID, body: Revise, db: Database, actor: Actor):
    row = owner_plan(db, actor, plan_id)
    earlier = row.payload["steps"] if body.mode == "append" else [
        step for step in row.payload["steps"] if step["state"] in {"SUBMITTED", "VERIFIED", "INTERNAL_COMPLETED"}
    ]
    if body.mode == "replace_pending" and earlier != row.payload["steps"][:len(earlier)]:
        raise HTTPException(409, "现有执行结果依赖原步骤序号，请追加步骤或另建计划。")
    if len(earlier) + len(body.steps) > 6:
        raise HTTPException(422, "同一计划最多保留六个步骤。")
    claim_revision(db, row, body.expected_revision)
    row.payload = {**row.payload, "steps": earlier + draft_steps(body.steps, earlier)}
    db.commit()
    return plan_view(db, row)


@router.post("/plans/{plan_id}/pause")
def pause_plan(plan_id: UUID, body: Pause, db: Database, actor: Actor):
    row = owner_plan(db, actor, plan_id)
    claim_revision(db, row, body.expected_revision)
    row.payload = {**row.payload, "paused": body.paused}
    db.commit()
    return plan_view(db, row)


@router.post("/plans/{plan_id}/cancel")
def cancel_plan(plan_id: UUID, body: Cancel, db: Database, actor: Actor):
    row = owner_plan(db, actor, plan_id)
    claim_revision(db, row, body.expected_revision)
    payload = deepcopy(row.payload)
    for step in payload["steps"]:
        if step["state"] in {"WAITING_APPROVAL", "FAILED"}:
            step["state"] = "CANCELLED"
    row.payload = {**payload, "cancelled": True}
    db.commit()
    return plan_view(db, row)
