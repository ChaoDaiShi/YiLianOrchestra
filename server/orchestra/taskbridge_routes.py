"""TaskBridge account and device API."""

import base64
from binascii import Error as Base64Error
from hashlib import sha256
from pathlib import PurePosixPath
from secrets import token_hex, token_urlsafe
from struct import unpack
from typing import Annotated
from uuid import UUID, uuid4
from zlib import crc32

from fastapi import APIRouter, Depends, HTTPException, Request, Response
from sqlalchemy import select, update

from .api import Actor, Bearer, Database, session_token
from .accounts import Profile, audit, open_session
from .schemas import SessionView
from .storage import User, execute_once
from . import taskbridge as bridge


router = APIRouter(prefix="/v1/taskbridge", tags=["TaskBridge"])


@router.post("/pairings", status_code=201, response_model=bridge.PairingView)
def issue_pairing(body: bridge.PairingRequest, db: Database, actor: Actor):
    code = token_hex(8).upper()
    expires_at = bridge.clock() + bridge.PAIRING_SECONDS
    db.add(bridge.Pairing(code_hash=bridge.code_hash(code), user_id=actor.id,
                          kind=body.kind, expires_at=expires_at))
    db.commit()
    return {"code": code, "expires_at": bridge.iso(expires_at)}


@router.post("/account/pair")
def pair_account(body: bridge.PairCode, request: Request, db: Database):
    owner = bridge.use_pairing(db, body.code, "account", bridge.clock())
    actor = db.get(User, owner)
    if db.get(Profile, owner) is not None:
        result = open_session(db, actor, "账号接续")
        audit(db, "session.pair", "accepted", owner)
        db.commit()
        return result
    if request.app.state.production:
        raise HTTPException(403, "正式环境的接续码须由已登录账号签发")
    db.commit()
    return {"user_id": owner, "display_name": actor.display_name,
            "token": session_token(request.app.state.session_secret, owner)}


@router.post("/devices/pair", status_code=201, response_model=bridge.PairedDevice)
def pair_device(body: bridge.PairDevice, db: Database):
    now = bridge.clock()
    owner = bridge.use_pairing(db, body.code, "windows", now)
    token = token_urlsafe(32)
    device = bridge.Device(id=str(uuid4()), user_id=owner, name=body.name,
                           token_hash=sha256(token.encode()).hexdigest(), last_seen_at=0,
                           capabilities=body.capabilities.model_dump(exclude_unset=True) if body.capabilities else None)
    db.add(device)
    db.commit()
    return {"id": device.id, "name": device.name, "token": token}


@router.get("/devices", response_model=list[bridge.DeviceView], response_model_exclude_unset=True)
def devices(db: Database, actor: Actor):
    now = bridge.clock()
    nodes = db.scalars(select(bridge.Device).where(bridge.Device.user_id == actor.id)
                       .order_by(bridge.Device.last_seen_at.desc(), bridge.Device.id))
    return [bridge.device_view(db, node, now) for node in nodes]


@router.post("/devices/{device_id}/revoke", response_model=bridge.DeviceView, response_model_exclude_unset=True)
def revoke_device(device_id: UUID, db: Database, actor: Actor):
    now = bridge.clock()
    device = db.scalar(select(bridge.Device).where(
        bridge.Device.id == str(device_id), bridge.Device.user_id == actor.id,
    ).with_for_update())
    if device is None:
        raise HTTPException(404, "找不到该设备")
    if device.revoked_at is None:
        device.revoked_at = now
        db.flush()
        tasks = db.scalars(select(bridge.Task).where(
            bridge.Task.device_id == device.id,
            bridge.Task.status.in_((*bridge.CANCELLABLE, "ACKNOWLEDGED")),
        )).all()
        for task in tasks:
            if task.status == "ACKNOWLEDGED":
                bridge.advance(db, task, "UNKNOWN", now, error="执行期间设备已撤销，产物状态未知")
            else:
                bridge.advance(db, task, "CANCELLED", now, error="设备已撤销")
    db.commit()
    return bridge.device_view(db, device, now)


def owner_task(db: Database, actor: Actor, task_id: UUID) -> bridge.Task:
    task = db.scalar(select(bridge.Task).where(
        bridge.Task.id == str(task_id), bridge.Task.user_id == actor.id,
    ))
    if task is None:
        raise HTTPException(404, "找不到该任务")
    return task


@router.post("/tasks", status_code=201, response_model=bridge.TaskView)
def submit_task(body: bridge.CreateTask, db: Database, actor: Actor, request: Request):
    return execute_once(
        db, actor.id, "taskbridge:" + str(body.request_id), "/v1/taskbridge/tasks", body.model_dump(mode="json"),
        lambda: bridge.task_view(bridge.create_task(db, actor.id, body, bridge.clock(),
                                                   allow_legacy=not request.app.state.production)),
    )


@router.get("/tasks", response_model=list[bridge.TaskView])
def tasks(db: Database, actor: Actor):
    rows = db.scalars(select(bridge.Task).where(bridge.Task.user_id == actor.id)
                      .order_by(bridge.Task.created_at.desc(), bridge.Task.id).limit(100)).all()
    bridge.expire(db, rows, bridge.clock())
    db.commit()
    return [bridge.task_view(task) for task in rows]


@router.get("/tasks/{task_id}", response_model=bridge.TaskView)
def read_task(task_id: UUID, db: Database, actor: Actor):
    task = owner_task(db, actor, task_id)
    bridge.expire(db, [task], bridge.clock())
    db.commit()
    return bridge.task_view(task)


@router.post("/tasks/{task_id}/approve", response_model=bridge.TaskView)
def approve_task(task_id: UUID, body: bridge.ApproveTask, db: Database, actor: Actor, request: Request):
    task = authorize_render(task_id, body, db, actor, request.app.state.production)
    db.commit()
    return bridge.task_view(task)


def authorize_render(task_id, body, db, actor, production):
    task = owner_task(db, actor, task_id)
    candidate_id = str(body.candidate_id)
    if task.selected and task.selected["id"] == candidate_id and task.frame == body.frame:
        return task
    if task.revision != body.expected_revision or task.status != "APPROVAL_REQUIRED":
        raise HTTPException(409, "任务已更新或当前无法批准")
    selected = next((candidate for candidate in task.candidates if candidate["id"] == candidate_id), None)
    if selected is None:
        raise HTTPException(422, "请从当前候选中选择工程")
    device = db.get(bridge.Device, task.device_id, with_for_update=True)
    now = bridge.clock()
    bridge.require_executor(device, "blend.render.preview", allow_legacy=not production)
    if production and not bridge.device_online(device, now):
        raise HTTPException(409, "Windows 代理离线。请启动代理并确认在线后重新批准渲染。")
    bridge.advance(db, task, "AUTHORIZED", now, selected=selected, frame=body.frame)
    return task


@router.post("/tasks/{task_id}/cancel", response_model=bridge.TaskView)
def cancel_task(task_id: UUID, body: bridge.Revision, db: Database, actor: Actor):
    task = owner_task(db, actor, task_id)
    if task.status == "CANCELLED":
        return bridge.task_view(task)
    if task.revision != body.expected_revision or task.status not in bridge.CANCELLABLE:
        raise HTTPException(409, "任务已更新或已经开始执行")
    bridge.advance(db, task, "CANCELLED", bridge.clock(), error="操作者取消任务")
    db.commit()
    return bridge.task_view(task)


@router.post("/tasks/{task_id}/retry-lookup", response_model=bridge.TaskView)
def retry_lookup(task_id: UUID, body: bridge.Revision, db: Database, actor: Actor, request: Request):
    task = owner_task(db, actor, task_id)
    if task.revision != body.expected_revision or not bridge.can_retry_lookup(task):
        raise HTTPException(409, "任务已更新或当前不需要重新查找")
    device = db.get(bridge.Device, task.device_id, with_for_update=True)
    if device is None or device.revoked_at is not None:
        raise HTTPException(409, "Windows 设备已撤销")
    bridge.require_executor(device, "blend.lookup", allow_legacy=not request.app.state.production)
    bridge.advance(db, task, "CREATED", bridge.clock(), error=None, lease=None, lease_until=None)
    db.commit()
    return bridge.task_view(task)


@router.get("/tasks/{task_id}/artifact", response_class=Response,
            responses={200: {"content": {"image/png": {"schema": {"type": "string", "format": "binary"}}}}})
def get_artifact(task_id: UUID, db: Database, actor: Actor):
    task = owner_task(db, actor, task_id)
    artifact = db.get(bridge.Artifact, task.id) if task.status == "VERIFIED" else None
    if artifact is None:
        raise HTTPException(404, "暂无已核验的预览结果")
    return Response(artifact.png, media_type="image/png", headers={
        "ETag": '"' + task.receipt["output"]["sha256"] + '"',
        "Cache-Control": "private, no-store",
        "Content-Disposition": 'inline; filename="taskbridge-preview.png"',
    })


def current_device(db: Database, auth: Bearer) -> str:
    if auth is not None:
        token_hash = sha256(auth.credentials.encode()).hexdigest()
        device = db.execute(update(bridge.Device).where(
            bridge.Device.token_hash == token_hash, bridge.Device.revoked_at.is_(None),
        ).values(last_seen_at=bridge.clock()).returning(bridge.Device.id)).scalar_one_or_none()
        if device is not None:
            return device
    raise HTTPException(401, "设备未注册或已撤销", headers={"WWW-Authenticate": "Bearer"})


Worker = Annotated[str, Depends(current_device)]


@router.get("/worker/status", response_model=bridge.DeviceView, response_model_exclude_unset=True)
def worker_status(db: Database, auth: Bearer):
    device = db.scalar(select(bridge.Device).where(bridge.Device.token_hash == sha256(auth.credentials.encode()).hexdigest(),
                       bridge.Device.revoked_at.is_(None))) if auth is not None else None
    if device is None:
        raise HTTPException(401, "设备未注册或已撤销", headers={"WWW-Authenticate": "Bearer"})
    return bridge.device_view(db, device, bridge.clock())


def job_view(task: bridge.Task) -> dict:
    return {"job": {
        "id": task.id, "lease": task.lease,
        "kind": "lookup" if task.status == "LOCATING" else "render",
        "filename": task.filename, "size_bytes": task.size_bytes,
        "frame": task.frame, "selected": task.selected,
    }}


@router.post("/worker/claim", response_model=bridge.JobView)
def claim_job(db: Database, worker: Worker, request: Request, body: bridge.DeviceClaim | None = None):
    now = bridge.clock()
    device = db.get(bridge.Device, worker)
    if body is not None and body.capabilities is not None:
        device.capabilities = body.capabilities.model_dump(exclude_unset=True)
    pending = db.scalars(select(bridge.Task).where(
        bridge.Task.device_id == worker,
        bridge.Task.status.in_((*bridge.ACTIVE, "CREATED", "AUTHORIZED")),
    ).order_by(bridge.Task.created_at, bridge.Task.id)).all()
    bridge.expire(db, pending, now)
    existing = next((task for task in pending if task.status in bridge.ACTIVE), None)
    allow_legacy = not request.app.state.production

    def grant_for(task):
        action = "blend.lookup" if task.status in {"CREATED", "LOCATING"} else "blend.render.preview"
        return bridge.can_execute(device, action, allow_legacy=allow_legacy)

    if existing is not None:
        result = job_view(existing) if existing.status != "ACKNOWLEDGED" and grant_for(existing) else {"job": None}
    else:
        ready = next((task for task in pending if task.status in {"CREATED", "AUTHORIZED"} and grant_for(task)), None)
        if ready is None:
            result = {"job": None}
        else:
            status = "LOCATING" if ready.status == "CREATED" else "DISPATCHED"
            bridge.advance(db, ready, status, now, lease=str(uuid4()), lease_until=now + bridge.LEASE_SECONDS)
            result = job_view(ready)
    db.commit()
    return result


def worker_task(db: Database, worker: Worker, task_id: UUID, body: bridge.LeaseRequest) -> bridge.Task:
    task = db.scalar(select(bridge.Task).where(bridge.Task.id == str(task_id), bridge.Task.device_id == worker))
    if task is None:
        raise HTTPException(404, "找不到派发给此设备的任务")
    if task.lease != str(body.lease):
        raise HTTPException(409, "任务租约已更新")
    return task


def require_live(task: bridge.Task, phase: str, now: int):
    if task.status != phase or task.lease_until is None or task.lease_until < now:
        raise HTTPException(409, "任务状态已变化或租约过期")


@router.post("/worker/tasks/{task_id}/candidates", response_model=bridge.TaskView)
def submit_candidates(task_id: UUID, body: bridge.LookupResult, db: Database, worker: Worker):
    task = worker_task(db, worker, task_id, body)
    now = bridge.clock()
    if task.status in {"APPROVAL_REQUIRED", "AUTHORIZED", "FAILED"}:
        db.commit()
        return bridge.task_view(task)
    require_live(task, "LOCATING", now)
    names = set()
    candidates = []
    for item in body.candidates:
        path = PurePosixPath(item.path)
        key = str(path).casefold()
        if path.name.casefold() != task.filename.casefold() or key in names:
            raise HTTPException(422, "候选必须是互不重复的同名工程")
        names.add(key)
        candidates.append({"id": str(uuid4()), **item.model_dump()})
    if body.error or not candidates:
        bridge.advance(db, task, "FAILED", now, error=body.error or bridge.LOOKUP_NOT_FOUND)
    else:
        bridge.advance(db, task, "APPROVAL_REQUIRED", now, candidates=candidates)
    db.commit()
    return bridge.task_view(task)


@router.post("/worker/tasks/{task_id}/ack", response_model=bridge.TaskView)
def acknowledge(task_id: UUID, body: bridge.LeaseRequest, db: Database, worker: Worker):
    task = worker_task(db, worker, task_id, body)
    now = bridge.clock()
    if task.status == "ACKNOWLEDGED":
        require_live(task, "ACKNOWLEDGED", now)
    elif task.status not in {"VERIFIED", "FAILED"}:
        require_live(task, "DISPATCHED", now)
        bridge.advance(db, task, "ACKNOWLEDGED", now, lease_until=now + bridge.LEASE_SECONDS)
    db.commit()
    return bridge.task_view(task)


@router.post("/worker/tasks/{task_id}/heartbeat", response_model=bridge.LeaseView)
def heartbeat(task_id: UUID, body: bridge.LeaseRequest, db: Database, worker: Worker):
    task = worker_task(db, worker, task_id, body)
    now = bridge.clock()
    if task.status not in {"LOCATING", "ACKNOWLEDGED"}:
        raise HTTPException(409, "任务不在可续租的执行阶段")
    require_live(task, task.status, now)
    task.lease_until = now + bridge.LEASE_SECONDS
    db.commit()
    return {"lease_until": bridge.iso(task.lease_until)}


def verify_artifact(body: bridge.RenderResult, task: bridge.Task) -> bytes:
    if body.receipt is None or body.artifact_base64 is None:
        raise HTTPException(422, "需要完整的渲染回执与 PNG")
    receipt = body.receipt
    expected = {key: value for key, value in task.selected.items() if key != "id"}
    if receipt.frame != task.frame or receipt.source.model_dump() != expected:
        raise HTTPException(422, "回执中的资源或帧与批准内容不同")
    try:
        image = base64.b64decode(body.artifact_base64, validate=True)
    except (Base64Error, ValueError) as error:
        raise HTTPException(422, "PNG 编码无效") from error
    signature = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"
    terminator = b"\x00\x00\x00\x00IEND\xaeB`\x82"
    if not (45 <= len(image) <= bridge.ARTIFACT_LIMIT and image.startswith(signature) and image.endswith(terminator)):
        raise HTTPException(422, "预览 PNG 格式或大小不符合约定")
    out = receipt.output
    if (unpack("!II", image[16:24]) != (out.width, out.height)
            or len(image) != out.size_bytes or sha256(image).hexdigest() != out.sha256):
        raise HTTPException(422, "预览 PNG 与回执中的大小、尺寸或摘要不同")
    cursor = 8
    has_image_data = False
    while cursor + 12 <= len(image):
        chunk_size = int.from_bytes(image[cursor:cursor + 4], "big")
        payload_end = cursor + 8 + chunk_size
        chunk_end = payload_end + 4
        if chunk_end > len(image) or crc32(image[cursor + 4:payload_end]) != int.from_bytes(image[payload_end:chunk_end], "big"):
            break
        chunk_type = image[cursor + 4:cursor + 8]
        if chunk_type == b"IEND" and chunk_end == len(image) and has_image_data:
            return image
        has_image_data |= chunk_type == b"IDAT" and chunk_size > 0
        cursor = chunk_end
    raise HTTPException(422, "预览 PNG 缺少有效的图像块")


@router.post("/worker/tasks/{task_id}/result", response_model=bridge.TaskView)
def submit_result(task_id: UUID, body: bridge.RenderResult, db: Database, worker: Worker):
    task = worker_task(db, worker, task_id, body)
    now = bridge.clock()
    if task.status in {"VERIFIED", "FAILED"}:
        db.commit()
        return bridge.task_view(task)
    if task.status not in {"ACKNOWLEDGED", "UNKNOWN"}:
        raise HTTPException(409, "需要先确认已批准的执行派发")
    if body.error:
        bridge.advance(db, task, "FAILED", now, error=body.error)
    else:
        image = verify_artifact(body, task)
        db.add(bridge.Artifact(task_id=task.id, png=image))
        bridge.advance(db, task, "VERIFIED", now, error=None, receipt=body.receipt.model_dump())
    db.commit()
    return bridge.task_view(task)
