"""Production account enrollment, session management and user-directed recovery."""

from secrets import token_urlsafe
from uuid import UUID, uuid4

from fastapi import APIRouter, HTTPException, Request, Response
from pydantic import BaseModel, Field
from sqlalchemy import delete, select, update

from . import accounts, goals, taskbridge
from .api import Actor, Bearer, Database
from .assistant_plans import Plan, plan_view
from .orders import PurchaseReview, view as order_view
from .personal_sync import LifeTwinSummarySync, PersonalSync
from .storage import IdempotencyRecord, User, insert_if_missing

router = APIRouter(prefix="/v1/accounts", tags=["正式账号"])


class Identity(BaseModel):
    handle: str = Field(min_length=3, max_length=40, pattern=r"^[A-Za-z0-9][A-Za-z0-9_.-]+$")
    device_name: str = Field(default="万象序", min_length=1, max_length=96)


class Register(Identity):
    password: str = Field(min_length=12, max_length=256)
    display_name: str = Field(min_length=1, max_length=80)
    adopt_trial: bool = False


class Login(Identity):
    password: str = Field(min_length=1, max_length=256)


class Refresh(BaseModel):
    refresh_token: str = Field(min_length=16, max_length=256)


class Recover(Identity):
    recovery_code: str = Field(min_length=16, max_length=256)
    password: str = Field(min_length=12, max_length=256)


class AccountRemoval(BaseModel):
    password: str = Field(min_length=1, max_length=256)
    confirm: bool = False


def entry_quota(db: Database, request: Request, kind: str, handle: str = ""):
    source = request.client.host if request.client else "unknown"
    accounts.use_quota(db, accounts.token_hash(source), kind, 30, 900)
    if handle:
        accounts.use_quota(db, accounts.token_hash(handle.casefold()), kind + ".subject", 8, 900)


def account_profile(db: Database, actor: User) -> accounts.Profile:
    profile = db.get(accounts.Profile, actor.id)
    if profile is None:
        raise HTTPException(403, "该操作需要正式账号")
    return profile


@router.get("/config")
def config(request: Request):
    production = request.app.state.production
    return {"mode": "production" if production else "development", "legacy_sessions_enabled": not production}


@router.post("/register", status_code=201)
def register(body: Register, db: Database, request: Request, auth: Bearer):
    entry_quota(db, request, "registration")
    handle, name = body.handle.casefold(), body.display_name.strip()
    if not name:
        raise HTTPException(422, "请输入显示名称")
    if body.adopt_trial:
        user = accounts.trial_user(db, auth.credentials) if auth and len(auth.credentials) <= 256 else None
        if user is None:
            raise accounts.denied()
        user.display_name = name
    else:
        user = User(id=str(uuid4()), display_name=name, token_hash=accounts.token_hash(token_urlsafe(32)))
        db.add(user)
    db.flush()
    code = token_urlsafe(24)
    inserted = db.execute(insert_if_missing(
        db, accounts.Profile, user_id=user.id, handle=handle, password_hash=accounts.password_hash(body.password),
        recovery_hash=accounts.token_hash(code), created_at=accounts.clock(),
    ).returning(accounts.Profile.user_id)).scalar_one_or_none()
    if inserted is None:
        raise HTTPException(409, "账号名不可用，或此身份已升级")
    result = accounts.open_session(db, user, body.device_name)
    accounts.audit(db, "account.register", "accepted", user.id)
    db.commit()
    return {**result, "handle": handle, "recovery_code": code}


@router.post("/login")
def login(body: Login, db: Database, request: Request):
    entry_quota(db, request, "login", body.handle)
    profile = db.scalar(select(accounts.Profile).where(accounts.Profile.handle == body.handle.casefold()))
    if not accounts.password_matches(body.password, profile.password_hash if profile else None):
        accounts.audit(db, "account.login", "denied", profile.user_id if profile is not None else None)
        db.commit()
        raise accounts.denied()
    user = db.get(User, profile.user_id)
    result = accounts.open_session(db, user, body.device_name)
    accounts.audit(db, "account.login", "accepted", user.id)
    db.commit()
    return {**result, "handle": profile.handle}


@router.post("/refresh")
def refresh(body: Refresh, db: Database, request: Request):
    source = request.client.host if request.client else "unknown"
    accounts.use_quota(db, accounts.token_hash(source), "refresh", 180, 60)
    return accounts.rotate_session(db, body.refresh_token)


@router.post("/recover")
def recover(body: Recover, db: Database, request: Request):
    entry_quota(db, request, "recovery", body.handle)
    code = token_urlsafe(24)
    changed = db.execute(update(accounts.Profile).where(
        accounts.Profile.handle == body.handle.casefold(),
        accounts.Profile.recovery_hash == accounts.token_hash(body.recovery_code.strip()),
    ).values(password_hash=accounts.password_hash(body.password), recovery_hash=accounts.token_hash(code))
       .returning(accounts.Profile.user_id)).scalar_one_or_none()
    if changed is None:
        accounts.audit(db, "account.recover", "denied")
        db.commit()
        raise accounts.denied()
    now = accounts.clock()
    db.execute(update(accounts.AccountSession).where(
        accounts.AccountSession.user_id == changed, accounts.AccountSession.revoked_at.is_(None),
    ).values(revoked_at=now))
    user = db.get(User, changed)
    result = accounts.open_session(db, user, body.device_name)
    accounts.audit(db, "account.recover", "accepted", user.id)
    db.commit()
    return {**result, "handle": body.handle.casefold(), "recovery_code": code}


def session_records(db: Database, actor: User) -> list[dict]:
    now = accounts.clock()
    grants = db.scalars(select(accounts.AccountSession).where(accounts.AccountSession.user_id == actor.id)
                       .order_by(accounts.AccountSession.created_at.desc())).all()
    return [{"id": grant.id, "name": grant.name, "created_at": accounts.stamp(grant.created_at),
             "expires_at": accounts.stamp(grant.refresh_expires_at),
             "active": grant.revoked_at is None and grant.refresh_expires_at > now} for grant in grants]


@router.get("/sessions")
def sessions(db: Database, actor: Actor, auth: Bearer):
    profile = account_profile(db, actor)
    grant = accounts.resolve_grant(db, auth.credentials)
    return {"handle": profile.handle, "current_session_id": grant.id if grant else None,
            "sessions": session_records(db, actor)}


@router.delete("/sessions/{session_id}", status_code=204, response_class=Response)
def revoke(session_id: UUID, db: Database, actor: Actor):
    account_profile(db, actor)
    grant = db.scalar(select(accounts.AccountSession).where(
        accounts.AccountSession.id == str(session_id), accounts.AccountSession.user_id == actor.id,
    ).with_for_update())
    if grant is None:
        raise HTTPException(404, "会话不存在")
    if grant.revoked_at is None:
        grant.revoked_at = accounts.clock()
        accounts.audit(db, "session.revoke", "accepted", actor.id)
    db.commit()
    return Response(status_code=204)


@router.get("/export")
def export(db: Database, actor: Actor):
    profile = account_profile(db, actor)
    devices = db.scalars(select(taskbridge.Device).where(taskbridge.Device.user_id == actor.id)).all()
    tasks = db.scalars(select(taskbridge.Task).where(taskbridge.Task.user_id == actor.id)).all()
    orders = db.scalars(select(PurchaseReview).where(PurchaseReview.user_id == actor.id)).all()
    plans = db.scalars(select(Plan).where(Plan.user_id == actor.id)).all()
    personal = db.get(PersonalSync, actor.id)
    life_summary = db.get(LifeTwinSummarySync, actor.id)
    accounts.audit(db, "account.export", "accepted", actor.id)
    db.commit()
    return {"account": {"id": actor.id, "handle": profile.handle, "display_name": actor.display_name},
            "sessions": session_records(db, actor), "goals": goals.list_goals(db, actor),
            "devices": [taskbridge.device_view(db, item, accounts.clock()) for item in devices],
            "tasks": [taskbridge.task_view(item) for item in tasks], "orders": [order_view(item) for item in orders],
            "assistant_plans": [plan_view(db, item) for item in plans],
            "personal_model": ({"revision": personal.revision, "envelope": personal.envelope} if personal else None),
            "life_twin_summary": ({"revision": life_summary.revision, "envelope": life_summary.envelope} if life_summary else None)}


@router.delete("/me", status_code=204, response_class=Response)
def remove(body: AccountRemoval, db: Database, actor: Actor):
    profile = account_profile(db, actor)
    if not body.confirm:
        raise HTTPException(422, "请确认删除账号")
    profile = db.scalar(select(accounts.Profile).where(accounts.Profile.user_id == actor.id).with_for_update())
    if profile is None or not accounts.password_matches(body.password, profile.password_hash):
        raise accounts.denied()
    own_tasks = select(taskbridge.Task.id).where(taskbridge.Task.user_id == actor.id)
    db.execute(delete(taskbridge.Artifact).where(taskbridge.Artifact.task_id.in_(own_tasks)))
    for model in (taskbridge.Task, taskbridge.Pairing, taskbridge.Device, PurchaseReview, PersonalSync, LifeTwinSummarySync, Plan,
                  accounts.AccountSession, accounts.Audit):
        db.execute(delete(model).where(model.user_id == actor.id))
    db.execute(delete(accounts.Usage).where(accounts.Usage.subject == actor.id))
    db.execute(delete(IdempotencyRecord).where(IdempotencyRecord.scope == actor.id))
    db.execute(delete(IdempotencyRecord).where(IdempotencyRecord.scope == "sessions",
                                              IdempotencyRecord.response["user_id"].as_string() == actor.id))
    db.delete(profile)
    # Shared collaboration history retains participant references without the account name.
    actor.display_name = "已删除账号"
    actor.token_hash = accounts.token_hash(token_urlsafe(32))
    db.commit()
    return Response(status_code=204)
