from contextlib import asynccontextmanager
from dataclasses import dataclass
from hashlib import sha256
from hmac import digest
from os import environ
from typing import Annotated
from uuid import UUID, uuid4

from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from sqlalchemy import create_engine, select
from sqlalchemy.orm import Session, sessionmaker

from . import goals, schemas
from .storage import Base, User, execute_once, session_secret


def get_db(request: Request):
    with request.app.state.session_factory() as session:
        yield session


Database = Annotated[Session, Depends(get_db)]
IdempotencyKey = Annotated[str, Header(min_length=1, max_length=255)]
Bearer = Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))]


def current_user(db: Database, auth: Bearer) -> User:
    user = None
    if auth is not None:
        token_hash = sha256(auth.credentials.encode()).hexdigest()
        user = db.scalar(select(User).where(User.token_hash == token_hash))
    if user is None:
        raise HTTPException(401, "请提供有效的访问令牌", headers={"WWW-Authenticate": "Bearer"})
    return user


@dataclass(frozen=True)
class CommandRequest:
    path: str
    key: str
    payload: dict


async def get_command_request(request: Request, idempotency_key: IdempotencyKey) -> CommandRequest:
    # Fingerprint submitted values before Pydantic normalizes them. With
    # a malformed body FastAPI supplies the route's usual validation response.
    try:
        payload = await request.json()
    except ValueError:
        payload = {}
    return CommandRequest(request.url.path, idempotency_key, payload)


Actor = Annotated[User, Depends(current_user)]
Command = Annotated[CommandRequest, Depends(get_command_request)]


def session_token(secret: bytes, actor_id: str) -> str:
    # The random user ID and durable signing key reproduce the opaque token
    # during a session retry without storing the issued token.
    return digest(secret, actor_id.encode(), "sha256").hex()


def change(
    goal_id: UUID, body: schemas.RevisionCommand, db: Session, actor: User, command: CommandRequest
):
    return execute_once(
        db, actor.id, command.key, command.path, command.payload,
        lambda: goals.change_goal(db, goal_id, actor, body),
    )


def create_app(database_url: str | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        engine = create_engine(database_url or environ["DATABASE_URL"], pool_pre_ping=True)
        app.state.session_factory = sessionmaker(engine, expire_on_commit=False)
        try:
            Base.metadata.create_all(engine)
            with app.state.session_factory.begin() as db:
                app.state.session_secret = session_secret(db)
            yield
        finally:
            engine.dispose()

    app = FastAPI(title="YiLian ORCHESTRA", version="0.7.1", lifespan=lifespan)

    @app.get("/health")
    def health():
        return {"status": "ok"}

    @app.post("/v1/sessions", status_code=201, response_model=schemas.SessionView)
    def create_session(body: schemas.CreateSession, db: Database, request: Request, command: Command):
        secret = request.app.state.session_secret

        def create():
            actor_id = str(uuid4())
            token_hash = sha256(session_token(secret, actor_id).encode()).hexdigest()
            db.add(User(id=actor_id, display_name=body.display_name, token_hash=token_hash))
            return {"user_id": actor_id, "display_name": body.display_name}

        result = execute_once(db, "sessions", command.key, command.path, command.payload, create)
        return {**result, "token": session_token(secret, result["user_id"])}

    @app.get("/v1/goals", response_model=list[schemas.GoalView])
    def list_goals(db: Database, actor: Actor):
        return goals.list_goals(db, actor)

    @app.get("/v1/goals/{goal_id}", response_model=schemas.GoalView)
    def get_goal(goal_id: UUID, db: Database, actor: Actor):
        return goals.get_goal(db, goal_id, actor)

    @app.post("/v1/goals", status_code=201, response_model=schemas.GoalView)
    def create_goal(body: schemas.CreateGoal, db: Database, actor: Actor, command: Command):
        return execute_once(
            db, actor.id, command.key, command.path, command.payload,
            lambda: goals.create_goal(db, actor, body.title),
        )

    @app.post("/v1/goals/{goal_id}/join", response_model=schemas.GoalView)
    def join(goal_id: UUID, body: schemas.Join, db: Database, actor: Actor, command: Command):
        return change(goal_id, body, db, actor, command)

    @app.post("/v1/goals/{goal_id}/plan", response_model=schemas.GoalView)
    def plan(goal_id: UUID, body: schemas.Plan, db: Database, actor: Actor, command: Command):
        return change(goal_id, body, db, actor, command)

    @app.post("/v1/goals/{goal_id}/evaluate", response_model=schemas.GoalView)
    def evaluate(goal_id: UUID, body: schemas.Evaluate, db: Database, actor: Actor, command: Command):
        return change(goal_id, body, db, actor, command)

    @app.post("/v1/goals/{goal_id}/approve", response_model=schemas.GoalView)
    def approve(goal_id: UUID, body: schemas.ChooseCandidate, db: Database, actor: Actor, command: Command):
        return change(goal_id, body, db, actor, command)

    @app.post("/v1/goals/{goal_id}/events", response_model=schemas.GoalView)
    def events(goal_id: UUID, body: schemas.Invalidate, db: Database, actor: Actor, command: Command):
        return change(goal_id, body, db, actor, command)

    @app.post("/v1/goals/{goal_id}/receipt", response_model=schemas.GoalView)
    def receipt(goal_id: UUID, body: schemas.RegisterReceipt, db: Database, actor: Actor, command: Command):
        return change(goal_id, body, db, actor, command)

    from .assistant import TurnRequest, turn

    @app.post("/v1/assistant/turn")
    def assistant_turn(body: TurnRequest):
        return turn(body.text, body.draft, body.now, body.buffer, body.use_model)

    from .fabric.engine import FabricError
    from .fabric.routes import error_handler, router
    from .lifeatlas import router as lifeatlas_router
    from .cinema_live import router as cinema_live_router

    app.add_exception_handler(FabricError, error_handler)
    from .order_routes import router as orders_router
    from .taskbridge_routes import router as taskbridge_router
    from .socialmirror import router as socialmirror_router

    app.include_router(router)
    app.include_router(orders_router)
    app.include_router(lifeatlas_router)
    app.include_router(cinema_live_router)
    app.include_router(taskbridge_router)
    app.include_router(socialmirror_router)
    return app
