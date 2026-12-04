from collections.abc import Callable
from hashlib import sha256
import json
from secrets import token_hex

from fastapi import HTTPException
from sqlalchemy import ForeignKey, Integer, JSON, String, Text
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.dialects.sqlite import insert as sqlite_insert
from sqlalchemy.orm import DeclarativeBase, Mapped, Session, mapped_column, relationship


class Base(DeclarativeBase):
    pass


class User(Base):
    __tablename__ = "users"

    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    display_name: Mapped[str] = mapped_column(Text)
    token_hash: Mapped[str] = mapped_column(String(64), unique=True)


class Goal(Base):
    __tablename__ = "shared_goals"

    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    title: Mapped[str] = mapped_column(Text)
    revision: Mapped[int] = mapped_column(Integer)
    invite_code: Mapped[str] = mapped_column(String(64), unique=True)
    state: Mapped[dict] = mapped_column(JSON)
    participants: Mapped[list["Participant"]] = relationship(order_by="Participant.joined_revision")


class Participant(Base):
    __tablename__ = "goal_participants"

    goal_id: Mapped[str] = mapped_column(ForeignKey(Goal.id), primary_key=True)
    user_id: Mapped[str] = mapped_column(ForeignKey(User.id), primary_key=True, index=True)
    role: Mapped[str] = mapped_column(String(6))
    joined_revision: Mapped[int] = mapped_column(Integer)
    user: Mapped[User] = relationship(lazy="joined")


class ServiceSetting(Base):
    __tablename__ = "service_settings"

    name: Mapped[str] = mapped_column(String(32), primary_key=True)
    value: Mapped[str] = mapped_column(String(64))


class IdempotencyRecord(Base):
    __tablename__ = "idempotency_records"

    scope: Mapped[str] = mapped_column(String(36), primary_key=True)
    key: Mapped[str] = mapped_column(Text, primary_key=True)
    request_hash: Mapped[str] = mapped_column(String(64))
    response: Mapped[dict | None] = mapped_column(JSON)


def insert_if_missing(db: Session, model: type[Base], **values):
    insert = sqlite_insert if db.get_bind().dialect.name == "sqlite" else pg_insert
    return insert(model).values(**values).on_conflict_do_nothing()


def session_secret(db: Session) -> bytes:
    name = "session_signing_key"
    db.execute(insert_if_missing(db, ServiceSetting, name=name, value=token_hex(32)))
    return bytes.fromhex(db.get(ServiceSetting, name).value)


def execute_once(
    db: Session,
    scope: str,
    key: str,
    path: str,
    payload: dict,
    mutate: Callable[[], dict],
) -> dict:
    request = json.dumps([path, payload], sort_keys=True, separators=(",", ":"))
    request_hash = sha256(request.encode()).hexdigest()
    # A competing insert waits for the first transaction. The goal write and
    # its saved response commit together, including the caller-specific view.
    reserved = db.execute(
        insert_if_missing(
            db, IdempotencyRecord, scope=scope, key=key, request_hash=request_hash, response=None
        ).returning(IdempotencyRecord.key)
    ).scalar_one_or_none()
    record = db.get(IdempotencyRecord, (scope, key))
    if record.request_hash != request_hash:
        raise HTTPException(409, "此幂等键已用于不同的请求")
    if reserved is not None:
        record.response = mutate()
        db.commit()
    return record.response
