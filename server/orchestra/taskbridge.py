"""Persistent private device tasks for Windows Blender execution."""

from datetime import UTC, datetime
from hashlib import sha256
from pathlib import PurePosixPath
from time import time
from typing import Literal
from uuid import UUID, uuid4

from fastapi import HTTPException
from pydantic import BaseModel, Field, field_validator
from sqlalchemy import BigInteger, ForeignKey, JSON, LargeBinary, String, Text, select, update
from sqlalchemy.orm import Mapped, Session, mapped_column

from .storage import Base, User

LEASE_SECONDS = 120
PRESENCE_SECONDS = 45
PAIRING_SECONDS = 600
ARTIFACT_LIMIT = 20 * 1024 * 1024
MAX_FRAME = 1048574
LOOKUP_NOT_FOUND = "授权目录内没有找到同名文件"
ACTIVE = ("LOCATING", "DISPATCHED", "ACKNOWLEDGED")
CANCELLABLE = ("CREATED", "LOCATING", "APPROVAL_REQUIRED", "AUTHORIZED", "DISPATCHED")


class Pairing(Base):
    __tablename__ = "taskbridge_pairings"

    code_hash: Mapped[str] = mapped_column(String(64), primary_key=True)
    user_id: Mapped[str] = mapped_column(ForeignKey(User.id), index=True)
    kind: Mapped[str] = mapped_column(String(10))
    expires_at: Mapped[int]
    consumed_at: Mapped[int | None]


class Device(Base):
    __tablename__ = "taskbridge_devices"

    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    user_id: Mapped[str] = mapped_column(ForeignKey(User.id), index=True)
    name: Mapped[str] = mapped_column(Text)
    token_hash: Mapped[str] = mapped_column(String(64), unique=True)
    last_seen_at: Mapped[int]
    revoked_at: Mapped[int | None]
    capabilities: Mapped[dict | None] = mapped_column(JSON)


class Task(Base):
    __tablename__ = "taskbridge_tasks"

    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    user_id: Mapped[str] = mapped_column(ForeignKey(User.id), index=True)
    device_id: Mapped[str] = mapped_column(ForeignKey(Device.id), index=True)
    filename: Mapped[str] = mapped_column(Text)
    size_bytes: Mapped[int | None] = mapped_column(BigInteger)
    status: Mapped[str] = mapped_column(String(24))
    revision: Mapped[int]
    candidates: Mapped[list] = mapped_column(JSON)
    selected: Mapped[dict | None] = mapped_column(JSON)
    frame: Mapped[int | None]
    error: Mapped[str | None] = mapped_column(Text)
    receipt: Mapped[dict | None] = mapped_column(JSON)
    events: Mapped[list] = mapped_column(JSON)
    lease: Mapped[str | None] = mapped_column(String(36))
    lease_until: Mapped[int | None]
    created_at: Mapped[int]
    updated_at: Mapped[int]


class Artifact(Base):
    __tablename__ = "taskbridge_artifacts"

    task_id: Mapped[str] = mapped_column(ForeignKey(Task.id), primary_key=True)
    png: Mapped[bytes] = mapped_column(LargeBinary)


class PairingRequest(BaseModel):
    kind: Literal["windows", "account"] = "windows"


class PairCode(BaseModel):
    code: str = Field(min_length=1, max_length=40)


class DeviceCapabilities(BaseModel):
    platform: Literal["windows"]
    agent_version: str = Field(min_length=1, max_length=32)
    blender_version: str | None = Field(default=None, min_length=1, max_length=32)
    actions: list[Literal["blend.lookup", "blend.render.preview"]] = Field(max_length=2)
    directory_ready: bool | None = None
    agent_commit_sha: str | None = Field(default=None, pattern="^[0-9a-f]{40}$")


class DeviceClaim(BaseModel):
    capabilities: DeviceCapabilities | None = None


class PairDevice(PairCode):
    name: str = Field(min_length=1, max_length=100)
    capabilities: DeviceCapabilities | None = None


class CreateTask(BaseModel):
    request_id: UUID
    device_id: UUID
    filename: str = Field(min_length=7, max_length=255)
    size_bytes: int | None = Field(default=None, ge=0, le=2**63 - 1)

    @field_validator("filename")
    @classmethod
    def blend_name(cls, value):
        if not value.casefold().endswith(".blend") or any(char in value for char in "/\\:\0"):
            raise ValueError("需要 .blend 文件名称")
        return value


class Revision(BaseModel):
    expected_revision: int = Field(ge=1)


class ApproveTask(Revision):
    candidate_id: UUID
    frame: int = Field(ge=0, le=MAX_FRAME)


class FileEvidence(BaseModel):
    path: str = Field(min_length=1, max_length=1024)
    sha256: str = Field(pattern="^[0-9a-f]{64}$")
    size_bytes: int = Field(ge=0, le=2**63 - 1)

    @field_validator("path")
    @classmethod
    def relative_path(cls, value):
        filename = PurePosixPath(value)
        if not filename.name or filename.is_absolute() or ".." in filename.parts or any(c in value for c in "\\:\0"):
            raise ValueError("需要授权目录内的相对路径")
        return value


class PreviewEvidence(FileEvidence):
    width: int = Field(gt=0)
    height: int = Field(gt=0)


class RenderReceipt(BaseModel):
    source: FileEvidence
    output: PreviewEvidence
    frame: int = Field(ge=0, le=MAX_FRAME)
    exit_code: Literal[0]


class LeaseRequest(BaseModel):
    lease: UUID


class LookupResult(LeaseRequest):
    candidates: list[FileEvidence]
    error: str | None = Field(default=None, max_length=2000)


class RenderResult(LeaseRequest):
    error: str | None = Field(default=None, max_length=2000)
    receipt: RenderReceipt | None = None
    artifact_base64: str | None = Field(default=None, max_length=4 * ((ARTIFACT_LIMIT + 2) // 3))


class PairingView(BaseModel):
    code: str
    expires_at: datetime


class ExecutionHealth(BaseModel):
    state: Literal["SUPPORTED", "UNAVAILABLE", "DEGRADED", "READY", "BUSY"]
    supported: bool = True
    configured: bool
    authorized: bool
    online: bool
    version: int = 1
    reason: str | None


class DeviceView(BaseModel):
    id: UUID
    name: str
    online: bool
    last_seen_at: datetime | None
    revoked: bool
    capabilities: DeviceCapabilities | None = None
    execution: dict[str, ExecutionHealth]
    active_tasks: int
    last_verified_at: datetime | None
    last_error: str | None


class PairedDevice(BaseModel):
    id: UUID
    name: str
    token: str


class Candidate(FileEvidence):
    id: UUID


Status = Literal["CREATED", "LOCATING", "APPROVAL_REQUIRED", "AUTHORIZED", "DISPATCHED",
                 "ACKNOWLEDGED", "VERIFIED", "FAILED", "UNKNOWN", "CANCELLED"]


class TaskEvent(BaseModel):
    status: Status
    revision: int
    at: datetime


class TaskView(BaseModel):
    id: UUID
    device_id: UUID
    filename: str
    size_bytes: int | None
    status: Status
    revision: int
    candidates: list[Candidate]
    selected: Candidate | None
    frame: int | None
    error: str | None
    can_retry_lookup: bool = False
    receipt: RenderReceipt | None
    events: list[TaskEvent]
    created_at: datetime
    updated_at: datetime


class Job(BaseModel):
    id: UUID
    lease: UUID
    kind: Literal["lookup", "render"]
    filename: str
    size_bytes: int | None
    frame: int | None
    selected: Candidate | None


class JobView(BaseModel):
    job: Job | None


class LeaseView(BaseModel):
    lease_until: datetime


def clock() -> int:
    return int(time())


def iso(timestamp: int) -> str:
    return datetime.fromtimestamp(timestamp, UTC).isoformat()


def code_hash(code: str) -> str:
    return sha256(code.strip().upper().replace("-", "").encode()).hexdigest()


def use_pairing(db: Session, code: str, kind: str, now: int) -> str:
    owner = db.execute(update(Pairing).where(
        Pairing.code_hash == code_hash(code), Pairing.kind == kind,
        Pairing.consumed_at.is_(None), Pairing.expires_at >= now,
    ).values(consumed_at=now).returning(Pairing.user_id)).scalar_one_or_none()
    if owner is None:
        raise HTTPException(404, "配对码无效、已过期或已使用")
    return owner


def device_online(device: Device, now: int) -> bool:
    return device.revoked_at is None and 0 < device.last_seen_at and now - device.last_seen_at <= PRESENCE_SECONDS


def execution_health(device: Device, action: str, online: bool, busy: bool) -> ExecutionHealth:
    configured = can_execute(device, action)
    authorized = device.revoked_at is None
    if not authorized:
        state, reason = "UNAVAILABLE", "设备授权已撤销。"
    elif device.capabilities is None:
        state, reason = "SUPPORTED", "等待 Windows 代理报告能力。"
    elif not configured:
        state = "UNAVAILABLE"
        reason = "请恢复 Windows 授权目录。" if device.capabilities.get("directory_ready") is False else "请配置实际 Blender 并启动 Windows 代理。"
    elif not online:
        state, reason = "DEGRADED", "Windows 代理离线。查找可以排队，渲染批准需要在线。"
    elif busy:
        state, reason = "BUSY", "Windows 代理正在处理另一项任务。"
    else:
        state, reason = "READY", None
    return ExecutionHealth(state=state, configured=configured, authorized=authorized, online=online, reason=reason)


def device_view(db: Session, device: Device, now: int) -> dict:
    online = device_online(device, now)
    tasks = select(Task).where(Task.device_id == device.id)
    active = len(db.scalars(tasks.where(Task.status.in_(ACTIVE), Task.lease_until >= now)).all())
    latest = tasks.order_by(Task.updated_at.desc(), Task.id).limit(1)
    verified = db.scalar(latest.where(Task.status == "VERIFIED"))
    failure = db.scalar(latest.where(Task.status.in_(("FAILED", "UNKNOWN"))))
    return {
        "id": device.id, "name": device.name, "online": online,
        "last_seen_at": iso(device.last_seen_at) if device.last_seen_at else None, "revoked": device.revoked_at is not None,
        "capabilities": device.capabilities,
        "execution": {action: execution_health(device, action, online, bool(active))
                      for action in ("blend.lookup", "blend.render.preview")},
        "active_tasks": active,
        "last_verified_at": iso(verified.updated_at) if verified else None,
        "last_error": failure.error if failure else None,
    }


def can_execute(device, action, *, allow_legacy=False):
    if not device or device.revoked_at is not None:
        return False
    report = device.capabilities
    if report is None:
        return allow_legacy
    return report.get("directory_ready") is not False and action in report["actions"] and (
        action != "blend.render.preview" or bool(report.get("blender_version"))
    )


def require_executor(device, action, *, allow_legacy=False):
    if can_execute(device, action, allow_legacy=allow_legacy):
        return
    message = ("请连接能够访问授权目录的最新版 Windows 代理。"
               if action == "blend.lookup" else "请在 Windows 代理配置实际 Blender 路径并重新连接。")
    raise HTTPException(409, message)


def can_retry_lookup(task: Task) -> bool:
    return task.status == "FAILED" and task.selected is None and task.error == LOOKUP_NOT_FOUND


def task_view(task: Task) -> dict:
    return {
        "id": task.id, "device_id": task.device_id, "filename": task.filename,
        "size_bytes": task.size_bytes, "status": task.status, "revision": task.revision,
        "candidates": task.candidates, "selected": task.selected, "frame": task.frame,
        "error": task.error, "receipt": task.receipt, "events": task.events,
        "can_retry_lookup": can_retry_lookup(task),
        "created_at": iso(task.created_at), "updated_at": iso(task.updated_at),
    }


def advance(db: Session, task: Task, status: str, now: int, *, required=True, **changes):
    event = {"status": status, "at": iso(now), "revision": task.revision + 1}
    result = db.execute(update(Task).where(Task.id == task.id, Task.revision == task.revision)
                        .values(**changes, status=status, revision=event["revision"],
                                updated_at=now, events=[*task.events, event]))
    if result.rowcount != 1 and required:
        raise HTTPException(409, "任务已更新，请刷新状态")
    db.refresh(task)


def expire(db: Session, tasks, now: int):
    for task in tasks:
        if task.status not in ACTIVE or task.lease_until is None or task.lease_until >= now:
            continue
        if task.status == "ACKNOWLEDGED":
            advance(db, task, "UNKNOWN", now, required=False, error="设备执行状态未知，等待设备回执")
        else:
            status = "CREATED" if task.status == "LOCATING" else "AUTHORIZED"
            advance(db, task, status, now, required=False, lease=None, lease_until=None)


def create_task(db: Session, owner: str, values: CreateTask, now: int, *, allow_legacy=False) -> Task:
    device = db.scalar(select(Device).where(
        Device.id == str(values.device_id), Device.user_id == owner, Device.revoked_at.is_(None),
    ).with_for_update())
    if device is None:
        raise HTTPException(404, "请在涟桥生成一次性配对码并连接 Windows 代理。")
    require_executor(device, "blend.lookup", allow_legacy=allow_legacy)
    task = Task(
        id=str(uuid4()), user_id=owner, device_id=device.id, filename=values.filename, size_bytes=values.size_bytes,
        status="CREATED", revision=1, candidates=[], selected=None, frame=None, error=None, receipt=None,
        events=[{"status": "CREATED", "at": iso(now), "revision": 1}], created_at=now, updated_at=now,
    )
    db.add(task)
    return task
