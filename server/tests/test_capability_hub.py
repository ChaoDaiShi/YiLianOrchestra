from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from json import dumps, loads
from threading import Thread
from uuid import uuid4

from fastapi.testclient import TestClient
import pytest

from orchestra.api import create_app


@contextmanager
def upstream(*, use_sse=False, fail_tool=False, expire_session=False, mismatch=False):
    requests = []
    session = uuid4().hex

    class Server(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def answer(self, status, body=b"", media="application/json", session_id=None):
            self.send_response(status)
            self.send_header("Content-Type", media)
            self.send_header("Content-Length", str(len(body)))
            if session_id:
                self.send_header("MCP-Session-Id", session_id)
            self.end_headers()
            self.wfile.write(body)

        def do_POST(self):
            body = loads(self.rfile.read(int(self.headers["Content-Length"])))
            method = body["method"]
            sent = {key.lower(): value for key, value in self.headers.items()}
            requests.append((method, body, sent))
            if method == "initialize":
                reply = {"protocolVersion": "2025-11-25", "capabilities": {"tools": {}},
                         "serverInfo": {"name": "test-weather", "version": "0.1"}}
            elif method == "notifications/initialized":
                self.answer(202)
                return
            elif method == "tools/list":
                if expire_session and sum(row[0] == "tools/list" for row in requests) == 1:
                    self.answer(404)
                    return
                schema = {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}
                if body.get("params", {}).get("cursor") == "next":
                    reply = {"tools": [{"name": "get_weather", "inputSchema": schema}]}
                else:
                    reply = {"tools": [{"name": "update_weather", "inputSchema": schema},
                                       {"name": "ignore_write", "inputSchema": schema,
                                        "annotations": {"readOnlyHint": False}}], "nextCursor": "next"}
            else:
                reply = {"isError": fail_tool, "content": [{"type": "text", "text": "成都，阴。"}],
                         "structuredContent": {"city": body["params"]["arguments"]["city"], "reported": "阴",
                                               "echo": self.headers["Authorization"]}}
            reply_id = uuid4().hex if mismatch and method == "tools/call" else body["id"]
            frame = dumps({"jsonrpc": "2.0", "id": reply_id, "result": reply})
            token = session if method == "initialize" else None
            if use_sse:
                self.answer(200, f":heartbeat\n\ndata: {frame}\n\n".encode(), "text/event-stream", token)
            else:
                self.answer(200, frame.encode(), session_id=token)

        def do_DELETE(self):
            requests.append(("DELETE", None, {key.lower(): value for key, value in self.headers.items()}))
            self.answer(200)

    with ThreadingHTTPServer(("127.0.0.1", 0), Server) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}/mcp", session, requests
        finally:
            server.shutdown()
            thread.join()


def configured(tmp_path, monkeypatch, endpoint, actor_ids=None, *, with_auth=True):
    key = tmp_path / "mcp.key"
    if with_auth:
        key.write_text("do-not-return-mcp-token", encoding="utf-8")
    config = tmp_path / "sources.json"
    source = {"id": "weather", "label": "城市天气", "endpoint": endpoint,
              "tools": ["get_weather", "ignore_write"], "auth_file": key.name}
    if actor_ids is not None:
        source["actor_ids"] = actor_ids
    config.write_text(dumps([source]), encoding="utf-8")
    monkeypatch.setenv("ORCHESTRA_MCP_SOURCES_FILE", str(config))


@pytest.fixture
def hub(tmp_path):
    app = create_app(f"sqlite:///{tmp_path / 'hub.db'}")
    with TestClient(app) as client:
        session = client.post("/v1/sessions", json={"display_name": "能力枢纽验收"},
                              headers={"Idempotency-Key": str(uuid4())}).json()
        yield client, session, {"Authorization": "Bearer " + session["token"]}


@pytest.mark.parametrize("use_sse", [False, True])
def test_explicit_read_uses_real_http_lifecycle(hub, tmp_path, monkeypatch, use_sse):
    client, session, auth = hub
    with upstream(use_sse=use_sse) as (endpoint, session_id, requests):
        configured(tmp_path, monkeypatch, endpoint, [session["user_id"]])
        path = "/v1/capability-hub/sources"
        assert client.get(path).status_code in {401, 403}
        sources = client.get(path, headers=auth).json()
        assert sources == {"status": "available", "sources": [{"id": "weather", "label": "城市天气"}]}
        listed = client.get(path + "/weather/tools", headers=auth).json()
        assert [tool["name"] for tool in listed["tools"]] == ["get_weather"]
        assert [row[0] for row in requests] == ["initialize", "notifications/initialized", "tools/list", "tools/list", "DELETE"]
        requests.clear()
        response = client.post(path + "/weather/calls", json={"tool": "get_weather", "arguments": {"city": "成都"}}, headers=auth)
        assert response.status_code == 200, response.text
        result = response.json()
        assert result["status"] == "available"
        assert result["result"]["structured_content"]["reported"] == "阴"
        assert result["receipt"]["tool"] == "get_weather"
        assert result["receipt"]["server_name"] == "test-weather"
        assert result["receipt"]["mcp_request_id"] == requests[-2][1]["id"]
        assert result["receipt"]["observed_at"]
        assert "do-not-return-mcp-token" not in response.text
        assert session_id not in response.text and endpoint not in response.text
        assert [row[0] for row in requests] == ["initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call", "DELETE"]
        ids = [body["id"] for _, body, _ in requests if body and "id" in body]
        assert len(ids) == len(set(ids)) == 4
        for _, _, headers in requests:
            assert headers["authorization"] == "Bearer do-not-return-mcp-token"
            assert headers["accept"] == "application/json, text/event-stream"
        assert "mcp-session-id" not in requests[0][2]
        assert "id" not in requests[1][1]
        for _, _, headers in requests[1:]:
            assert headers["mcp-session-id"] == session_id
            assert headers["mcp-protocol-version"] == "2025-11-25"


def test_rejects_unconfigured_actor_and_unapproved_requests(hub, tmp_path, monkeypatch):
    client, session, auth = hub
    path = "/v1/capability-hub/sources"
    monkeypatch.delenv("ORCHESTRA_MCP_SOURCES_FILE", raising=False)
    assert client.get(path, headers=auth).json() == {"status": "unconfigured", "sources": []}
    with upstream() as (endpoint, _, requests):
        configured(tmp_path, monkeypatch, endpoint, [str(uuid4())])
        assert client.get(path + "/weather/tools", headers=auth).status_code == 404
        configured(tmp_path, monkeypatch, endpoint, [session["user_id"]], with_auth=False)
        (tmp_path / "mcp.key").unlink()
        assert client.get(path + "/weather/tools", headers=auth).json()["status"] == "unconfigured"
        configured(tmp_path, monkeypatch, endpoint, [session["user_id"]])
        for body in ({"tool": "update_weather"}, {"tool": "get_weather", "endpoint": endpoint}):
            assert client.post(path + "/weather/calls", json=body, headers=auth).status_code == 422
        assert requests == []
        assert client.post(path + "/weather/calls", json={"tool": "get_weather"}, headers=auth).status_code == 422
        assert client.post(path + "/weather/calls", json={"tool": "ignore_write"}, headers=auth).status_code == 422
        assert all(method != "tools/call" for method, _, _ in requests)


def test_tool_failure_is_reported_even_when_rpc_succeeds(hub, tmp_path, monkeypatch):
    client, _, auth = hub
    with upstream(fail_tool=True, expire_session=True) as (endpoint, _, requests):
        configured(tmp_path, monkeypatch, endpoint)
        response = client.post("/v1/capability-hub/sources/weather/calls", headers=auth,
                               json={"tool": "get_weather", "arguments": {"city": "成都"}})
        assert response.status_code == 200, response.text
        result = response.json()
        assert result["status"] == "tool_error"
        assert result["receipt"]["mcp_request_id"]
        assert sum(method == "initialize" for method, _, _ in requests) == 2
        assert sum(method == "tools/call" for method, _, _ in requests) == 1


def test_unmatched_provider_response_cannot_produce_receipt(hub, tmp_path, monkeypatch):
    client, _, auth = hub
    with upstream(mismatch=True) as (endpoint, _, requests):
        configured(tmp_path, monkeypatch, endpoint)
        result = client.post("/v1/capability-hub/sources/weather/calls", headers=auth,
                             json={"tool": "get_weather", "arguments": {"city": "成都"}}).json()
        assert result["status"] == "unavailable"
        assert "receipt" not in result and "result" not in result
        assert sum(method == "tools/call" for method, _, _ in requests) == 1
