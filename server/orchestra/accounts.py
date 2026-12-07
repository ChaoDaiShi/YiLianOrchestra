"""Account credentials, separately revocable sessions and durable usage meters."""

from datetime import UTC, datetime
from hashlib import scrypt, sha256
from hmac import compare_digest
from os import environ
from secrets import token_bytes, token_urlsafe
from time import time
from uuid import uuid4

from fastapi import HTTPException
from sqlalchemy import BigInteger, ForeignKey, String, Text, delete, select, update
from sqlalchemy.orm import Mapped, Session, mapped_column

from .storage import Base, User, insert_if_missing

ACCESS_SECONDS = 15 * 60
REFRESH_SECONDS = 30 * 24 * 60 * 60


class Profile(Base):
    __tablename__ = "account_profiles"

    user_id: Mapped[str] = mapped_column(ForeignKey(User.id), primary_key=True)
    handle: Mapped[str] = mapped_column(String(64), unique=True)
    password_hash: Mapped[str] = mapped_column(Text)
    recovery_hash: Mapped[str] = mapped_column(String(64), unique=True)
    created_at: Mapped[int] = mapped_column(BigInteger)


class AccountSession(Base):
    __tablename__ = "account_sessions"

    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    user_id: Mapped[str] = mapped_column(ForeignKey(User.id), index=True)
    name: Mapped[str] = mapped_column(String(96))
    access_hash: Mapped[str] = mapped_column(String(64), unique=True)
    refresh_hash: Mapped[str] = mapped_column(String(64), unique=True)
    created_at: Mapped[int] = mapped_column(BigInteger)
    expires_at: Mapped[int] = mapped_column(BigInteger)
    refresh_expires_at: Mapped[int] = mapped_column(BigInteger)
    revoked_at: Mapped[int | None] = mapped_column(BigInteger)


class Usage(Base):
    __tablename__ = "account_usage"

    subject: Mapped[str] = mapped_column(String(80), primary_key=True)
    category: Mapped[str] = mapped_column(String(32), primary_key=True)
    window_start: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    count: Mapped[int]


class Audit(Base):
    __tablename__ = "account_audit"

    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    user_id: Mapped[str | None] = mapped_column(String(36), index=True)
    kind: Mapped[str] = mapped_column(String(40))
    outcome: Mapped[str] = mapped_column(String(24))
    created_at: Mapped[int] = mapped_column(BigInteger)


def clock() -> int:
    return int(time())


def stamp(epoch: int) -> str:
    return datetime.fromtimestamp(epoch, UTC).isoformat()


def token_hash(secret: str) -> str:
    return sha256(secret.encode("utf-8")).hexdigest()


def password_hash(password: str, salt: bytes | None = None) -> str:
    salt = salt if salt is not None else token_bytes(16)
    value = scrypt(password.encode("utf-8"), salt=salt, n=2**15, r=8, p=3, dklen=32, maxmem=64 * 1024 * 1024)
    return f"scrypt-32768-8-3${salt.hex()}${value.hex()}"


def password_matches(password: str, encoded: str | None) -> bool:
    salt = bytes.fromhex(encoded.split("$")[1]) if encoded else bytes(16)
    computed = password_hash(password, salt)
    return encoded is not None and compare_digest(computed, encoded)


def denied() -> HTTPException:
    return HTTPException(401, "凭据无效或已失效，请重新登录", headers={"WWW-Authenticate": "Bearer"})


def audit(db: Session, kind: str, outcome: str, user_id: str | None = None):
    db.add(Audit(id=str(uuid4()), kind=kind, outcome=outcome, user_id=user_id, created_at=clock()))


def use_quota(db: Session, subject: str, category: str, limit: int, window: int) -> None:
    now = clock()
    start = now - now % window
    fresh = db.execute(insert_if_missing(
        db, Usage, subject=subject, category=category, window_start=start, count=0,
    ).returning(Usage.window_start)).scalar_one_or_none()
    if fresh is not None:
        db.execute(delete(Usage).where(
            Usage.subject == subject, Usage.category == category, Usage.window_start < start - window,
        ))
    used = db.execute(update(Usage).where(
        Usage.subject == subject, Usage.category == category, Usage.window_start == start, Usage.count < limit,
    ).values(count=Usage.count + 1).returning(Usage.count)).scalar_one_or_none()
    db.commit()
    if used is None:
        raise HTTPException(429, "请求已达到当前使用限额，请稍后再试",
                            headers={"Retry-After": str(start + window - now)})


def model_limit() -> int:
    return int(environ.get("ORCHESTRA_MODEL_DAILY_LIMIT", "30"))


def open_session(db: Session, user: User, name: str) -> dict:
    now = clock()
    grant = AccountSession(id=str(uuid4()), user_id=user.id, name=name, created_at=now)
    db.add(grant)
    return rotate_tokens(user, grant, now)


def rotate_tokens(user: User, grant: AccountSession, now: int) -> dict:
    token = token_urlsafe(32)
    refresh = token_urlsafe(32)
    grant.access_hash = token_hash(token)
    grant.refresh_hash = token_hash(refresh)
    grant.expires_at = now + ACCESS_SECONDS
    grant.refresh_expires_at = now + REFRESH_SECONDS
    return {"user_id": user.id, "display_name": user.display_name, "token": token,
            "refresh_token": refresh, "session_id": grant.id, "expires_at": stamp(grant.expires_at),
            "refresh_expires_at": stamp(grant.refresh_expires_at)}


def resolve_grant(db: Session, secret: str) -> AccountSession | None:
    return db.scalar(select(AccountSession).where(
        AccountSession.access_hash == token_hash(secret), AccountSession.revoked_at.is_(None),
        AccountSession.expires_at > clock(),
    ))


def trial_user(db: Session, secret: str) -> User | None:
    return db.scalar(select(User).outerjoin(Profile, Profile.user_id == User.id)
                     .where(User.token_hash == token_hash(secret), Profile.user_id.is_(None)))


def rotate_session(db: Session, secret: str) -> dict:
    now = clock()
    digest = token_hash(secret)
    grant = db.scalar(select(AccountSession).where(
        AccountSession.refresh_hash == digest, AccountSession.refresh_expires_at > now,
        AccountSession.revoked_at.is_(None),
    ).with_for_update())
    if grant is None:
        raise denied()
    user = db.get(User, grant.user_id)
    tokens = rotate_tokens(user, grant, now)
    # Match the previous refresh hash as part of the write for engines without row locks.
    changed = db.execute(update(AccountSession).where(
        AccountSession.id == grant.id, AccountSession.refresh_hash == digest, AccountSession.revoked_at.is_(None),
    ).values(access_hash=grant.access_hash, refresh_hash=grant.refresh_hash, expires_at=grant.expires_at,
             refresh_expires_at=grant.refresh_expires_at).execution_options(autoflush=False))
    if changed.rowcount != 1:
        raise denied()
    audit(db, "session.refresh", "accepted", user.id)
    db.commit()
    return tokens
