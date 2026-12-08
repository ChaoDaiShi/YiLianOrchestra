from datetime import datetime
import re
from typing import Annotated, Literal
from uuid import UUID

from pydantic import (
    AwareDatetime, BaseModel, BeforeValidator, ConfigDict, Field, StringConstraints, model_validator,
)


Text = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1)]
Status = Literal["CREATED", "PROPOSED", "APPROVED", "REPLANNING", "COMPLETED"]
Role = Literal["owner", "member"]


class ProtocolRange(BaseModel):
    min: int
    max: int


class BuildInfo(BaseModel):
    commit_sha: str | None
    environment: Literal["development", "test", "production"]
    version: str
    protocol: ProtocolRange


class RequestBody(BaseModel):
    model_config = ConfigDict(extra="forbid")


class CreateSession(RequestBody):
    display_name: Text


class CreateGoal(RequestBody):
    title: Text


class RevisionCommand(RequestBody):
    expected_revision: int = Field(ge=0, strict=True)


class Join(RevisionCommand):
    invite_code: Text


class Slot(BaseModel):
    start_at: AwareDatetime
    end_at: AwareDatetime

    @model_validator(mode="after")
    def check_duration(self):
        if self.start_at >= self.end_at:
            raise ValueError("开始时间必须早于结束时间")
        return self


RFC3339 = re.compile(r"\d{4}-\d{2}-\d{2}[Tt]\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:[Zz]|[+-]\d{2}:\d{2})")


def require_rfc3339(value: object) -> str:
    if not isinstance(value, str) or RFC3339.fullmatch(value) is None:
        raise ValueError("时间必须使用带偏移的 RFC 3339 格式")
    return value


RequestTime = Annotated[AwareDatetime, BeforeValidator(require_rfc3339)]


class InputSlot(Slot, RequestBody):
    start_at: RequestTime
    end_at: RequestTime


class Plan(RevisionCommand):
    slots: list[InputSlot] = Field(min_length=1)


class ChooseCandidate(RevisionCommand):
    candidate_id: UUID


class Evaluate(ChooseCandidate):
    acceptable: bool = Field(strict=True)


class Invalidate(ChooseCandidate):
    reason: Text


class RegisterReceipt(ChooseCandidate):
    note: Text


class SessionView(BaseModel):
    user_id: UUID
    display_name: str
    token: str


class ParticipantView(BaseModel):
    id: UUID
    display_name: str
    role: Role


class CandidateView(Slot):
    id: UUID
    invalidated: bool
    accepted_count: int
    rejected_count: int
    my_evaluation: bool | None
    approval_count: int
    my_approved: bool


class EventView(BaseModel):
    kind: str
    created_at: datetime
    description: str


class ReceiptView(BaseModel):
    kind: Literal["USER_REPORTED"] = "USER_REPORTED"
    candidate_id: UUID
    note: str
    recorded_at: datetime
    actor_id: UUID


class GoalView(BaseModel):
    id: UUID
    title: str
    status: Status
    revision: int
    plan_revision: int
    invite_code: str | None
    participants: list[ParticipantView]
    candidates: list[CandidateView]
    active_candidate_id: UUID | None
    events: list[EventView]
    receipt: ReceiptView | None
