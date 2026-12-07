"""Account-scoped snapshots whose payload is encrypted by the client."""

from base64 import b64decode, b64encode
from binascii import Error as Base64Error
from datetime import UTC, datetime
from time import time
from typing import Literal

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, ConfigDict, Field, ValidationInfo, field_validator
from sqlalchemy import BigInteger, ForeignKey, JSON, update
from sqlalchemy.orm import Mapped, mapped_column

from .accounts import Profile
from .api import Actor, Database
from .storage import Base, insert_if_missing


CIPHERTEXT_LIMIT = 1024 * 1024
COMPONENT_LENGTHS = {"salt": (16, 16), "nonce": (12, 12), "ciphertext": (16, CIPHERTEXT_LIMIT)}
router = APIRouter(prefix="/v1/personal-model", tags=["个人模型"])
summary_router = APIRouter(prefix="/v1/life-twin", tags=["生活孪生"])


class EncryptedSnapshotRow:
    user_id: Mapped[str] = mapped_column(ForeignKey("users.id"), primary_key=True)
    revision: Mapped[int] = mapped_column(BigInteger)
    envelope: Mapped[dict | None] = mapped_column(JSON(none_as_null=True))
    updated_at: Mapped[int] = mapped_column(BigInteger)


class PersonalSync(EncryptedSnapshotRow, Base):
    __tablename__ = "personal_model_sync"


class LifeTwinSummarySync(EncryptedSnapshotRow, Base):
    __tablename__ = "life_twin_summary_sync"


class Envelope(BaseModel):
    model_config = ConfigDict(extra="forbid")

    alg: Literal["A256GCM-PBKDF2-SHA256"]
    salt: str = Field(max_length=24)
    nonce: str = Field(max_length=16)
    ciphertext: str = Field(max_length=4 * ((CIPHERTEXT_LIMIT + 2) // 3))

    @field_validator("salt", "nonce", "ciphertext")
    @classmethod
    def standard_base64(cls, value: str, info: ValidationInfo) -> str:
        try:
            decoded = b64decode(value, validate=True)
        except (Base64Error, ValueError) as error:
            raise ValueError("需要标准 Base64 编码") from error
        if b64encode(decoded).decode("ascii") != value:
            raise ValueError("需要标准 Base64 编码")
        minimum, maximum = COMPONENT_LENGTHS[info.field_name]
        if not minimum <= len(decoded) <= maximum:
            raise ValueError("密文封装字节长度无效")
        return value


class ExpectedRevision(BaseModel):
    model_config = ConfigDict(extra="forbid")

    expected_revision: int = Field(ge=0, strict=True)


class SaveSnapshot(ExpectedRevision):
    envelope: Envelope


class Snapshot(BaseModel):
    revision: int
    envelope: Envelope | None
    updated_at: datetime | None


def require_profile(db: Database, actor: Actor, *, lock: bool = False) -> None:
    if db.get(Profile, actor.id, with_for_update=lock) is None:
        raise HTTPException(403, "个人模型同步需要正式账号")


def snapshot(row: EncryptedSnapshotRow | None) -> dict:
    if row is None:
        return {"revision": 0, "envelope": None, "updated_at": None}
    return {"revision": row.revision, "envelope": row.envelope,
            "updated_at": datetime.fromtimestamp(row.updated_at, UTC)}


def save(db: Database, model: type[EncryptedSnapshotRow], user_id: str, expected_revision: int,
         envelope: dict | None) -> dict:
    now = int(time())
    if expected_revision == 0:
        change = insert_if_missing(db, model, user_id=user_id, revision=1, envelope=envelope, updated_at=now)
    else:
        change = update(model).where(
            model.user_id == user_id, model.revision == expected_revision,
        ).values(revision=model.revision + 1, envelope=envelope, updated_at=now)
    row = db.execute(change.returning(model)).scalar_one_or_none()
    if row is None:
        raise HTTPException(409, "个人模型版本已更新，请先读取最新快照")
    result = snapshot(row)
    db.commit()
    return result


@router.get("/sync", response_model=Snapshot)
def get_sync(db: Database, actor: Actor):
    require_profile(db, actor)
    return snapshot(db.get(PersonalSync, actor.id))


@router.put("/sync", response_model=Snapshot)
def put_sync(body: SaveSnapshot, db: Database, actor: Actor):
    require_profile(db, actor, lock=True)
    return save(db, PersonalSync, actor.id, body.expected_revision, body.envelope.model_dump())


@router.delete("/sync", response_model=Snapshot)
def delete_sync(body: ExpectedRevision, db: Database, actor: Actor):
    require_profile(db, actor, lock=True)
    return save(db, PersonalSync, actor.id, body.expected_revision, None)


@summary_router.get("/summary-sync", response_model=Snapshot)
def get_summary(db: Database, actor: Actor):
    require_profile(db, actor)
    return snapshot(db.get(LifeTwinSummarySync, actor.id))


@summary_router.put("/summary-sync", response_model=Snapshot)
def put_summary(body: SaveSnapshot, db: Database, actor: Actor):
    require_profile(db, actor, lock=True)
    return save(db, LifeTwinSummarySync, actor.id, body.expected_revision, body.envelope.model_dump())


@summary_router.delete("/summary-sync", response_model=Snapshot)
def delete_summary(body: ExpectedRevision, db: Database, actor: Actor):
    require_profile(db, actor, lock=True)
    return save(db, LifeTwinSummarySync, actor.id, body.expected_revision, None)
