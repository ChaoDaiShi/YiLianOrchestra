from datetime import UTC, datetime
from hmac import compare_digest
from secrets import token_urlsafe
from uuid import UUID, uuid4

from fastapi import HTTPException
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.orm import Session, joinedload

from . import schemas
from .storage import Goal, Participant, User


class Candidate(schemas.Slot):
    id: UUID
    invalidated: bool = False
    evaluations: dict[str, bool] = Field(default_factory=dict)


class RecordedReceipt(schemas.ReceiptView):
    evidence_type: str = "user_report"


class GoalState(BaseModel):
    status: schemas.Status = "CREATED"
    plan_revision: int = 0
    participants_frozen: bool = False
    candidates: list[Candidate] = Field(default_factory=list)
    approvals: dict[str, UUID] = Field(default_factory=dict)
    active_candidate_id: UUID | None = None
    events: list[schemas.EventView] = Field(default_factory=list)
    receipt: RecordedReceipt | None = None

    def add_event(self, kind: str, description: str):
        self.events.append(
            schemas.EventView(kind=kind, created_at=datetime.now(UTC), description=description)
        )

    def available_candidate(self, candidate_id: UUID) -> Candidate:
        for candidate in self.candidates:
            if candidate.id == candidate_id and not candidate.invalidated:
                return candidate
        raise HTTPException(409, "候选时间已失效或不存在")

    def require_status(self, *allowed: schemas.Status):
        if self.status not in allowed:
            raise HTTPException(409, "当前目标状态不支持此操作")


def role_for(goal: Goal, actor: User) -> str | None:
    return next(
        (participant.role for participant in goal.participants if participant.user_id == actor.id), None
    )


def snapshot(goal: Goal, state: GoalState, actor: User) -> dict:
    candidates = []
    for candidate in state.candidates:
        accepted = sum(candidate.evaluations.values())
        candidates.append(
            schemas.CandidateView(
                id=candidate.id,
                start_at=candidate.start_at,
                end_at=candidate.end_at,
                invalidated=candidate.invalidated,
                accepted_count=accepted,
                rejected_count=len(candidate.evaluations) - accepted,
                my_evaluation=candidate.evaluations.get(actor.id),
                approval_count=sum(approved == candidate.id for approved in state.approvals.values()),
                my_approved=state.approvals.get(actor.id) == candidate.id,
            )
        )
    return schemas.GoalView(
        id=goal.id,
        title=goal.title,
        status=state.status,
        revision=goal.revision,
        plan_revision=state.plan_revision,
        invite_code=goal.invite_code if role_for(goal, actor) == "owner" else None,
        participants=[
            schemas.ParticipantView(
                id=participant.user_id,
                display_name=participant.user.display_name,
                role=participant.role,
            )
            for participant in goal.participants
        ],
        candidates=candidates,
        active_candidate_id=state.active_candidate_id,
        events=state.events,
        receipt=state.receipt,
    ).model_dump(mode="json")


def participant_goals(actor: User):
    return (
        select(Goal)
        .join(Participant)
        .where(Participant.user_id == actor.id)
        .options(joinedload(Goal.participants))
    )


def list_goals(db: Session, actor: User) -> list[dict]:
    goals = db.scalars(participant_goals(actor).order_by(Goal.id)).unique()
    return [snapshot(goal, GoalState.model_validate(goal.state), actor) for goal in goals]


def get_goal(db: Session, goal_id: UUID, actor: User) -> dict:
    goal = db.scalars(participant_goals(actor).where(Goal.id == str(goal_id))).unique().one_or_none()
    if goal is None:
        raise HTTPException(404, "找不到目标")
    return snapshot(goal, GoalState.model_validate(goal.state), actor)


def create_goal(db: Session, actor: User, title: str) -> dict:
    state = GoalState()
    state.add_event("goal_created", "创建共享目标")
    goal = Goal(
        id=str(uuid4()),
        title=title,
        revision=1,
        invite_code=token_urlsafe(24),
        state=state.model_dump(mode="json"),
    )
    goal.participants.append(Participant(user=actor, user_id=actor.id, role="owner", joined_revision=1))
    db.add(goal)
    return snapshot(goal, state, actor)


OWNER_COMMANDS = (schemas.Plan, schemas.Invalidate, schemas.RegisterReceipt)


def change_goal(db: Session, goal_id: UUID, actor: User, command: schemas.RevisionCommand) -> dict:
    goal = db.get(Goal, str(goal_id), with_for_update=True)
    if goal is None:
        raise HTTPException(404, "找不到目标")
    role = role_for(goal, actor)
    if isinstance(command, schemas.Join):
        if not compare_digest(goal.invite_code.encode(), command.invite_code.encode()):
            raise HTTPException(404, "找不到目标")
    elif role is None:
        raise HTTPException(404, "找不到目标")
    if isinstance(command, OWNER_COMMANDS) and role != "owner":
        raise HTTPException(403, "只有目标所有者可以执行此操作")
    joining = isinstance(command, schemas.Join) and role is None
    expected = 0 if joining else goal.revision
    if command.expected_revision != expected:
        raise HTTPException(409, "目标版本已更新，请刷新后重试")

    state = GoalState.model_validate(goal.state)
    changed = True
    if isinstance(command, schemas.Join):
        changed = joining
        if joining:
            state.require_status("CREATED", "PROPOSED")
            if state.participants_frozen:
                raise HTTPException(409, "已开始投票，参与者名单已冻结")
            goal.participants.append(
                Participant(user=actor, user_id=actor.id, role="member", joined_revision=goal.revision + 1)
            )
            state.add_event("participant_joined", f"{actor.display_name} 加入活动")
    elif isinstance(command, schemas.Plan):
        propose(state, command.slots)
    elif isinstance(command, schemas.Evaluate):
        changed = evaluate(state, actor, command)
    elif isinstance(command, schemas.RegisterReceipt):
        register_receipt(state, actor, command)
    elif isinstance(command, schemas.Invalidate):
        invalidate(state, command)
    else:
        changed = approve(state, goal, actor, command.candidate_id)

    if changed:
        goal.revision += 1
        goal.state = state.model_dump(mode="json")
    return snapshot(goal, state, actor)


def propose(state: GoalState, slots: list[schemas.InputSlot]):
    state.require_status("CREATED", "REPLANNING")
    schedule = {(slot.start_at, slot.end_at) for slot in slots}
    if len(schedule) != len(slots):
        raise HTTPException(422, "候选时间段必须互不相同")
    existing = {(candidate.start_at, candidate.end_at) for candidate in state.candidates}
    additions = [slot for slot in slots if (slot.start_at, slot.end_at) not in existing]
    retained = sum(not candidate.invalidated for candidate in state.candidates)
    if not additions or retained + len(additions) < 2:
        raise HTTPException(422, "请新增时间段，使至少两个候选时间段有效且互不相同")
    state.candidates.extend(Candidate(id=uuid4(), **slot.model_dump()) for slot in additions)
    if state.status == "CREATED":
        state.add_event("plan_proposed", "发布候选时间")
    else:
        state.add_event("plan_replanned", "保留仍有效的候选时间并发布新候选")
    state.status = "PROPOSED"
    state.plan_revision += 1
    state.active_candidate_id = None
    state.approvals.clear()


def evaluate(state: GoalState, actor: User, command: schemas.Evaluate) -> bool:
    state.require_status("PROPOSED")
    candidate = state.available_candidate(command.candidate_id)
    if candidate.evaluations.get(actor.id) == command.acceptable:
        return False
    candidate.evaluations[actor.id] = command.acceptable
    state.participants_frozen = True
    if not command.acceptable and state.approvals.get(actor.id) == candidate.id:
        del state.approvals[actor.id]
    return True


def approve(state: GoalState, goal: Goal, actor: User, candidate_id: UUID) -> bool:
    state.require_status("PROPOSED")
    candidate = state.available_candidate(candidate_id)
    if not all(candidate.evaluations.get(participant.user_id) for participant in goal.participants):
        raise HTTPException(409, "全体参与者标记可行后才能确认")
    if state.approvals.get(actor.id) == candidate_id:
        return False
    state.approvals[actor.id] = candidate_id
    if all(state.approvals.get(participant.user_id) == candidate_id for participant in goal.participants):
        state.status = "APPROVED"
        state.active_candidate_id = candidate_id
        state.add_event("plan_approved", "全体参与者已确认活动时间")
    return True


def invalidate(state: GoalState, command: schemas.Invalidate):
    state.require_status("PROPOSED", "APPROVED")
    state.available_candidate(command.candidate_id).invalidated = True
    state.add_event("candidate_invalidated", command.reason)
    if state.status == "PROPOSED" or state.active_candidate_id == command.candidate_id:
        state.status = "REPLANNING"
        state.active_candidate_id = None
        state.approvals.clear()


def register_receipt(state: GoalState, actor: User, command: schemas.RegisterReceipt):
    state.require_status("APPROVED")
    if command.candidate_id != state.active_candidate_id:
        raise HTTPException(409, "只有当前已确认的候选可以登记回执")
    state.available_candidate(command.candidate_id)
    state.receipt = RecordedReceipt(
        candidate_id=command.candidate_id,
        note=command.note,
        recorded_at=datetime.now(UTC),
        actor_id=actor.id,
    )
    state.add_event("receipt_recorded", command.note)
    state.status = "COMPLETED"
