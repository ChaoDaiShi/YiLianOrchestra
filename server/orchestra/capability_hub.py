"""User-initiated, read-only MCP calls over the 2025-11-25 Streamable HTTP binding."""

from datetime import UTC, datetime
from http.client import HTTPException as HTTPTransportError
from json import dumps, loads
from os import environ
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
from uuid import uuid4

from fastapi import APIRouter, HTTPException
from jsonschema.exceptions import SchemaError
from jsonschema.validators import validator_for
from pydantic import BaseModel, ConfigDict, Field, TypeAdapter
from referencing import Registry
from referencing.exceptions import Unresolvable

from .api import Actor


PROTOCOL_VERSION = "2025-11-25"
router = APIRouter(prefix="/v1/capability-hub", tags=["能力枢纽"])


class Source(BaseModel):
    model_config = ConfigDict(extra="forbid")

    id: str = Field(pattern=r"^[a-z][a-z0-9_-]{0,47}$")
    label: str = Field(min_length=1)
    endpoint: str
    tools: set[str] = Field(min_length=1)
    auth_file: Path | None = None
    actor_ids: set[str] | None = None

    def public(self):
        return {"id": self.id, "label": self.label}


class Call(BaseModel):
    model_config = ConfigDict(extra="forbid")

    tool: str = Field(min_length=1)
    arguments: dict = Field(default_factory=dict)


class HubUnavailable(ValueError):
    pass


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


OPEN = build_opener(NoRedirect()).open
SOURCES = TypeAdapter(list[Source])


def sources_for(actor):
    config = environ.get("ORCHESTRA_MCP_SOURCES_FILE")
    if not config:
        return "unconfigured", []
    path = Path(config)
    try:
        sources = SOURCES.validate_json(path.read_text(encoding="utf-8"))
        if not sources:
            return "unconfigured", []
        if len({source.id for source in sources}) != len(sources):
            raise ValueError("duplicate source")
        for source in sources:
            url = urlsplit(source.endpoint)
            loopback = url.hostname in {"localhost", "127.0.0.1", "::1"}
            if not url.hostname or url.username is not None or url.password is not None or url.query or url.fragment or (
                url.scheme != "https" and not (loopback and url.scheme == "http")
            ):
                raise ValueError("invalid endpoint")
            if source.auth_file is not None:
                source.auth_file = path.parent / source.auth_file
    except (OSError, ValueError):
        return "unavailable", []
    return "available", [source for source in sources if source.actor_ids is None or actor.id in source.actor_ids]


def source_for(actor, source_id):
    status, sources = sources_for(actor)
    if status != "available":
        return status, None
    for source in sources:
        if source.id == source_id:
            return status, source
    raise HTTPException(404, "找不到可用的能力来源")


def result_messages(response):
    if response.headers.get_content_type() == "application/json":
        yield loads(response.read())
    elif response.headers.get_content_type() == "text/event-stream":
        lines = []
        for raw in response:
            line = raw.decode("utf-8").rstrip("\r\n")
            if line.startswith("data:"):
                lines.append(line[5:].removeprefix(" "))
            elif not line and lines:
                data = "\n".join(lines)
                lines.clear()
                if data:
                    yield loads(data)
    else:
        raise HubUnavailable("MCP 返回了无法读取的响应格式。")


class Connection:
    def __init__(self, source, token):
        self.endpoint = source.endpoint
        self.token = token
        self.session_id = None
        self.version = None
        self.server_name = None

    def send(self, message=None, http_method="POST"):
        headers = {"Accept": "application/json, text/event-stream"}
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        if self.session_id:
            headers["MCP-Session-Id"] = self.session_id
        if self.version:
            headers["MCP-Protocol-Version"] = self.version
        data = None
        if message is not None:
            data = dumps(message, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        return OPEN(Request(self.endpoint, data=data, headers=headers, method=http_method), timeout=8)

    def request(self, method, params):
        request_id = str(uuid4())
        message = {"jsonrpc": "2.0", "id": request_id, "method": method, "params": params}
        with self.send(message) as response:
            if method == "initialize":
                self.session_id = response.headers.get("MCP-Session-Id")
            for envelope in result_messages(response):
                if not isinstance(envelope, dict) or envelope.get("jsonrpc") != "2.0":
                    raise HubUnavailable("MCP 返回了无效的 JSON-RPC 消息。")
                if envelope.get("id") != request_id or "method" in envelope:
                    continue
                if "error" in envelope:
                    raise HubUnavailable("MCP 来源拒绝了本次请求。")
                if isinstance(envelope.get("result"), dict):
                    return envelope["result"], request_id
                raise HubUnavailable("MCP 返回了无效的工具结果。")
        raise HubUnavailable("MCP 未返回与本次请求匹配的响应。")

    def initialize(self):
        reply, _ = self.request("initialize", {
            "protocolVersion": PROTOCOL_VERSION, "capabilities": {},
            "clientInfo": {"name": "yilian-orchestra-capability-hub", "version": "1.0"},
        })
        if reply.get("protocolVersion") != PROTOCOL_VERSION:
            raise HubUnavailable("MCP 来源协商的协议版本当前不可用。")
        self.server_name = reply.get("serverInfo", {}).get("name")
        self.version = PROTOCOL_VERSION
        with self.send({"jsonrpc": "2.0", "method": "notifications/initialized"}) as response:
            if response.status != 202:
                raise HubUnavailable("MCP 来源未接受初始化确认。")
        if not isinstance(reply.get("capabilities"), dict) or "tools" not in reply["capabilities"]:
            raise HubUnavailable("MCP 来源未声明工具能力。")

    def close(self):
        if self.session_id:
            try:
                with self.send(http_method="DELETE"):
                    pass
            except (OSError, HTTPTransportError):
                pass

    def tools(self, allowed, selected=None):
        cursor = None
        cursors = set()
        tools = []
        while True:
            result, _ = self.request("tools/list", {"cursor": cursor} if cursor is not None else {})
            if not isinstance(result.get("tools"), list):
                raise HubUnavailable("MCP 来源未返回工具列表。")
            for tool in result["tools"]:
                if (tool["name"] in allowed and isinstance(tool.get("inputSchema"), dict)
                        and tool.get("annotations", {}).get("readOnlyHint") is not False):
                    if selected == tool["name"]:
                        return [tool]
                    tools.append(tool)
            cursor = result.get("nextCursor")
            if cursor is None:
                return tools if selected is None else []
            if not isinstance(cursor, str) or cursor in cursors:
                raise HubUnavailable("MCP 来源返回了无效的工具分页游标。")
            cursors.add(cursor)


def token_for(source):
    if source.auth_file is None:
        return None
    try:
        token = source.auth_file.read_text(encoding="utf-8").strip()
    except (OSError, ValueError):
        return None
    return token or None


def with_source(source, action):
    token = token_for(source)
    base = {"source": source.public()}
    if source.auth_file is not None and not token:
        return {**base, "status": "unconfigured", "message": "当前来源缺少可用的 MCP 授权配置。"}
    for attempt in range(2):
        connection = Connection(source, token)
        try:
            connection.initialize()
            return {**base, **redact(action(connection, source), token, connection.session_id)}
        except HTTPError as error:
            error.close()
            if error.code == 404 and connection.session_id and attempt == 0:
                connection.session_id = None
                continue
            break
        except HubUnavailable as error:
            return {**base, "status": "unavailable", "message": str(error)}
        except (OSError, ValueError, KeyError, TypeError, AttributeError, HTTPTransportError):
            break
        finally:
            connection.close()
    return {**base, "status": "unavailable", "message": "MCP 来源暂未返回可用响应。"}


def redact(value, *credentials):
    if isinstance(value, str):
        for credential in credentials:
            if credential:
                value = value.replace(credential, "[已隐藏]")
        return value
    if isinstance(value, dict):
        return {redact(key, *credentials): redact(item, *credentials) for key, item in value.items()}
    if isinstance(value, list):
        return [redact(item, *credentials) for item in value]
    return value


@router.get("/sources")
def catalog(actor: Actor):
    status, sources = sources_for(actor)
    return {"status": status, "sources": [source.public() for source in sources]}


@router.get("/sources/{source_id}/tools")
def list_tools(source_id: str, actor: Actor):
    def list_for(connection, source):
        tools = connection.tools(source.tools)
        return {"status": "available", "tools": [
            {"name": tool["name"], "title": tool.get("title"), "description": tool.get("description"),
             "input_schema": tool["inputSchema"]}
            for tool in tools
        ]}

    status, source = source_for(actor, source_id)
    return with_source(source, list_for) if source is not None else {"status": status}


@router.post("/sources/{source_id}/calls")
def call_tool(source_id: str, body: Call, actor: Actor):
    def call_for(connection, source):
        tools = connection.tools(source.tools, body.tool)
        if not tools:
            raise HTTPException(422, "所选工具当前不可用")
        schema = tools[0]["inputSchema"]
        validator = validator_for(schema)
        try:
            validator.check_schema(schema)
            valid = validator(schema, registry=Registry()).is_valid(body.arguments)
        except (SchemaError, Unresolvable) as error:
            raise HubUnavailable("MCP 工具参数定义无效。") from error
        if not valid:
            raise HTTPException(422, "调用参数与工具定义不匹配")
        result, request_id = connection.request("tools/call", {"name": body.tool, "arguments": body.arguments})
        if not isinstance(result.get("content"), list):
            raise HubUnavailable("MCP 来源未返回可读取的工具结果。")
        return {
            "status": "tool_error" if result.get("isError") else "available",
            "result": {"content": result["content"], "structured_content": result.get("structuredContent")},
            "receipt": {"tool": body.tool, "mcp_request_id": request_id,
                        "server_name": connection.server_name, "protocol_version": connection.version,
                        "observed_at": datetime.now(UTC).isoformat()},
        }

    status, source = source_for(actor, source_id)
    if source is None:
        return {"status": status}
    if body.tool not in source.tools:
        raise HTTPException(422, "所选工具不在此来源的只读清单中")
    return with_source(source, call_for)
