from contextlib import asynccontextmanager
from dataclasses import dataclass
from hashlib import sha256
from hmac import digest
from os import environ
from typing import Annotated
from uuid import UUID, uuid4

from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from sqlalchemy import create_engine, text
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session, sessionmaker

from . import accounts, goals, schemas
from .migrations import require_current_revision, upgrade_database
from .release import PROTOCOL, PROTOCOL_HEADER, SUPPORTED_PROTOCOLS, VERSION
from .storage import User, execute_once, session_secret


def get_db(request: Request):
    with request.app.state.session_factory() as session:
        yield session


Database = Annotated[Session, Depends(get_db)]
IdempotencyKey = Annotated[str, Header(min_length=1, max_length=255)]
Bearer = Annotated[HTTPAuthorizationCredentials | None, Depends(HTTPBearer(auto_error=False))]


def find_actor(db: Session, auth: HTTPAuthorizationCredentials | None, production: bool) -> User | None:
    if auth is None or len(auth.credentials) > 256:
        return None
    grant = accounts.resolve_grant(db, auth.credentials)
    if grant is not None:
        return db.get(User, grant.user_id)
    return None if production else accounts.trial_user(db, auth.credentials)


def current_user(db: Database, auth: Bearer, request: Request) -> User:
    user = find_actor(db, auth, request.app.state.production)
    if user is None:
        raise accounts.denied()
    if request.app.state.production:
        accounts.use_quota(db, user.id, "api", 180, 60)
    return user


def optional_feature_user(db: Database, auth: Bearer, request: Request) -> User | None:
    if auth is None and not request.app.state.production:
        return None
    return current_user(db, auth, request)


def meter_model(db: Session, actor: User | None, action: str) -> None:
    if actor is None:
        return
    try:
        accounts.use_quota(db, actor.id, "model", accounts.model_limit(), 86400)
    except HTTPException as error:
        accounts.audit(db, action, "rate_limited", actor.id)
        db.commit()
        raise error
    accounts.audit(db, action, "accepted", actor.id)
    db.commit()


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
FeatureActor = Annotated[User | None, Depends(optional_feature_user)]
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
    mode = environ.get("ORCHESTRA_MODE", "development").strip().lower()
    if mode not in {"development", "production"}:
        raise ValueError("ORCHESTRA_MODE 需设为 development 或 production")
    build_environment = environ.get("ORCHESTRA_BUILD_ENV", mode).strip().lower()
    if build_environment not in {"development", "test", "production"}:
        raise ValueError("ORCHESTRA_BUILD_ENV 需设为 development、test 或 production")

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        engine = create_engine(database_url or environ["DATABASE_URL"], pool_pre_ping=True)
        app.state.session_factory = sessionmaker(engine, expire_on_commit=False)
        try:
            if mode == "production" and database_url is None:
                require_current_revision(engine)
            else:
                upgrade_database(engine)
            with app.state.session_factory.begin() as db:
                app.state.session_secret = session_secret(db)
            yield
        finally:
            engine.dispose()

    app = FastAPI(title="YiLian ORCHESTRA", version=VERSION, lifespan=lifespan)
    app.state.production = mode == "production"

    @app.middleware("http")
    async def check_protocol(request: Request, call_next):
        path = request.url.path
        requested = request.headers.get(PROTOCOL_HEADER)
        if path.startswith("/v1/") and path != "/v1/build-info" and requested is not None:
            if requested not in SUPPORTED_PROTOCOLS:
                return JSONResponse(status_code=426, content={
                    "code": "INCOMPATIBLE_PROTOCOL", "detail": "客户端协议与当前服务不兼容，请更新客户端或服务。",
                    "protocol": PROTOCOL,
                })
        return await call_next(request)

    @app.exception_handler(RequestValidationError)
    async def invalid_request(_request: Request, error: RequestValidationError):
        detail = [{key: item[key] for key in ("loc", "type", "msg")} for item in error.errors()]
        return JSONResponse(status_code=422, content={"detail": detail})

    @app.get("/health")
    def health():
        return {"status": "ok"}

    @app.get("/ready")
    def ready(db: Database):
        try:
            db.execute(text("SELECT 1"))
        except SQLAlchemyError:
            return JSONResponse(status_code=503, content={"status": "unavailable", "database": "unavailable"})
        return {"status": "ready", "database": "available"}

    build_sha = environ.get("ORCHESTRA_BUILD_SHA", "").lower()
    if len(build_sha) != 40 or any(character not in "0123456789abcdef" for character in build_sha):
        build_sha = None

    @app.get("/v1/build-info", response_model=schemas.BuildInfo)
    def build_info():
        return schemas.BuildInfo(
            commit_sha=build_sha,
            environment=build_environment,
            version=app.version,
            protocol=PROTOCOL,
        )

    @app.post("/v1/sessions", status_code=201, response_model=schemas.SessionView)
    def create_session(body: schemas.CreateSession, db: Database, request: Request, command: Command):
        if request.app.state.production:
            raise HTTPException(403, "正式环境请注册或登录账号")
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

    from .assistant import TurnRequest, calendar_answer, turn
    from .assistant_orchestration import chat_plan

    @app.post("/v1/assistant/turn")
    def assistant_turn(body: TurnRequest, db: Database, actor: FeatureActor, request: Request):
        answer = calendar_answer(body.text, body.now)
        if answer is not None:
            return answer
        planned = chat_plan(body, db, actor, request.app.state.production)
        if planned is not None:
            return planned
        used_model = False

        def before_model():
            nonlocal used_model
            meter_model(db, actor, "assistant.model")
            used_model = True

        response = turn(body.text, body.draft, body.now, body.buffer, body.use_model, before_model=before_model)
        if actor is not None and used_model:
            accounts.audit(db, "assistant.model", "available" if response.get("source") == "deepseek" else "no_model_result", actor.id)
            db.commit()
        return response

    from .fabric.engine import FabricError
    from .fabric.routes import error_handler, router
    from .lifeatlas import router as lifeatlas_router
    from .cinema_live import router as cinema_live_router

    app.add_exception_handler(FabricError, error_handler)
    from .order_routes import router as orders_router
    from .taskbridge_routes import router as taskbridge_router
    from .socialmirror import router as socialmirror_router
    from .account_routes import router as account_router
    from .capability_hub import router as capability_hub_router
    from .assistant_plans import router as assistant_plans_router
    from .personal_sync import router as personal_sync_router, summary_router
    from .daily_routes import router as daily_routes_router

    app.include_router(router)
    app.include_router(orders_router)
    app.include_router(lifeatlas_router)
    app.include_router(cinema_live_router)
    app.include_router(taskbridge_router)
    app.include_router(socialmirror_router)
    app.include_router(account_router)
    app.include_router(capability_hub_router)
    app.include_router(assistant_plans_router)
    app.include_router(personal_sync_router)
    app.include_router(summary_router)
    app.include_router(daily_routes_router)
    return app
