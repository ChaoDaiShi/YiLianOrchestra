"""Windows worker for the account-scoped TaskBridge service."""

import argparse
import base64
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor, TimeoutError as WorkTimeout
from contextlib import contextmanager
from pathlib import Path
from threading import Event
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen
from uuid import UUID

from taskbridge import CommandError, find_candidates, render_preview, timeout_seconds
from taskbridge_credentials import protect_token, unprotect_token


ARTIFACT_LIMIT = 20 * 1024 * 1024
PACKAGE = Path(__file__).resolve().parent
RELEASE_MANIFEST = PACKAGE / "product-release.json"
if not RELEASE_MANIFEST.is_file():
    RELEASE_MANIFEST = PACKAGE.parent / "contracts" / "product-release.json"
RELEASE = json.loads(RELEASE_MANIFEST.read_text(encoding="utf-8"))
AGENT_VERSION = RELEASE["version"]
HEARTBEAT_INTERVAL = 15
CAPABILITY_REFRESH = 30
LEASE_SECONDS = 120
MAX_DELIVERY_DELAY = 60


class ApiError(Exception):
    def __init__(self, status, detail):
        super().__init__(detail)
        self.status = status

    @property
    def temporary(self):
        return self.status is None or self.status in {408, 425, 429} or self.status >= 500


class Client:
    def __init__(self, base_url, token=None):
        address = urlsplit(base_url)
        loopback = address.hostname in {"localhost", "127.0.0.1", "::1"}
        if not address.hostname or (address.scheme != "https" and not (address.scheme == "http" and loopback)):
            raise ValueError("请使用 HTTPS 服务地址。本机环回调试可使用 HTTP。")
        self.api_url = base_url.rstrip("/") + "/v1"
        self.headers = {"Content-Type": "application/json", "Accept": "application/json",
                        "X-Orchestra-Protocol": str(RELEASE["protocol"]["max"])}
        if token:
            self.headers["Authorization"] = "Bearer " + token

    def post(self, path, payload):
        return self.request("/taskbridge" + path, payload)

    def request(self, path, payload=None):
        request = Request(self.api_url + path, json.dumps(payload).encode("utf-8") if payload is not None else None, self.headers)
        try:
            with urlopen(request, timeout=10) as response:
                return json.load(response)
        except HTTPError as error:
            try:
                detail = json.load(error).get("detail", error.reason)
            except ValueError:
                detail = error.reason
            raise ApiError(error.code, str(detail)) from error
        except (OSError, URLError, ValueError) as error:
            raise ApiError(None, str(error)) from error


def log(text):
    print(text, file=sys.stderr, flush=True)


def load_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def build_info():
    packaged = PACKAGE / "build-info.json"
    if packaged.is_file():
        return load_json(packaged)
    sha = os.environ.get("ORCHESTRA_BUILD_SHA", "")
    return {"version": AGENT_VERSION, "commit_sha": sha if re.fullmatch(r"[a-f0-9]{40}", sha) else None,
            "environment": os.environ.get("ORCHESTRA_BUILD_ENV", "development"), "protocol": RELEASE["protocol"]}


def save_json(path, payload):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as temporary:
        pending = Path(temporary.name)
        json.dump(payload, temporary, ensure_ascii=False)
    pending.replace(path)


def load_agent_config(path):
    config = load_json(path)
    if "token" in config:
        config["token_dpapi"] = protect_token(config.pop("token"))
        save_json(path, config)
    return config, unprotect_token(config["token_dpapi"])


def discover_capabilities(blender, directory=None):
    directory_ready = directory is None
    if directory is not None:
        try:
            with os.scandir(directory):
                directory_ready = True
        except OSError:
            pass
    version = None
    try:
        result = subprocess.run([blender, "--version"], capture_output=True, text=True,
                                check=True, timeout=10, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    except (OSError, subprocess.SubprocessError):
        pass
    else:
        match = re.search(r"^Blender (\d+\.\d+\.\d+)", result.stdout, re.MULTILINE)
        if match:
            version = match.group(1)
    actions = ["blend.lookup"] if directory_ready else []
    if directory_ready and version:
        actions.append("blend.render.preview")
    return {"platform": "windows", "agent_version": AGENT_VERSION,
            "agent_commit_sha": build_info()["commit_sha"], "directory_ready": directory_ready,
            "blender_version": version, "actions": actions}


@contextmanager
def agent_lock(config_path):
    import msvcrt

    path = config_path.with_suffix(".lock")
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a+b") as handle:
        handle.seek(0)
        try:
            msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError as error:
            raise ValueError("此配置已被 Windows 代理使用。") from error
        yield


def task_endpoint(job):
    return f"/worker/tasks/{job['id']}"


class Agent:
    def __init__(self, api, directory, blender, outbox, *, render_timeout=None):
        self.api = api
        self.directory = directory
        self.blender = blender
        self.outbox = outbox
        self.render_timeout = render_timeout
        self.deliveries = {}

    def record_path(self, job):
        return self.outbox / f"{UUID(job['id'])}-{UUID(job['lease'])}.json"

    def save(self, job, phase, body=None):
        save_json(self.record_path(job), {"id": job["id"], "lease": job["lease"], "phase": phase, "body": body})

    def recover(self):
        for path in self.outbox.glob("*.json"):
            record = load_json(path)
            if record["phase"] in {"ack_pending", "rendering"}:
                self.save(record, "interrupted")
                log(f"{record['id']} 上一次执行缺少提交结果，等待服务端结算租约。")

    def deliver_pending(self):
        for path in sorted(self.outbox.glob("*.json")):
            delay, retry_at = self.deliveries.get(path, (0, 0))
            if retry_at > time.monotonic():
                continue
            record = load_json(path)
            phase = record["phase"]
            if phase not in {"candidates", "result"}:
                continue
            try:
                self.api.post(task_endpoint(record) + "/" + phase, record["body"])
            except ApiError as error:
                if error.status == 401:
                    raise
                if error.temporary:
                    next_delay = min(MAX_DELIVERY_DELAY, max(2, delay * 2))
                    self.deliveries[path] = (next_delay, time.monotonic() + next_delay)
                    log(f"{record['id']} 待提交回执，{next_delay} 秒后重试：{error}")
                    continue
                save_json(self.outbox / "rejected" / path.name, {**record, "phase": "rejected"})
                path.unlink()
                self.deliveries.pop(path, None)
                log(f"{record['id']} 回执未被服务端接收 ({error.status})：{error}")
            else:
                path.unlink()
                self.deliveries.pop(path, None)
                label = "候选" if phase == "candidates" else "执行回执"
                log(f"{record['id']} 已提交{label}。")

    def with_heartbeat(self, job, work, lease_started):
        cancel = Event()
        deadline = lease_started + LEASE_SECONDS
        payload = {"lease": job["lease"]}
        with ThreadPoolExecutor(max_workers=1) as executor:
            future = executor.submit(work, cancel)
            try:
                while time.monotonic() < deadline:
                    remaining = deadline - time.monotonic()
                    try:
                        return future.result(timeout=min(HEARTBEAT_INTERVAL, remaining))
                    except WorkTimeout:
                        if time.monotonic() >= deadline:
                            break

                    request_started = time.monotonic()
                    try:
                        self.api.post(task_endpoint(job) + "/heartbeat", payload)
                    except ApiError as error:
                        if error.status == 401:
                            raise
                        if not error.temporary:
                            break
                        log(f"{job['id']} 暂时无法续租：{error}")
                    else:
                        deadline = request_started + LEASE_SECONDS
            finally:
                cancel.set()
        log(f"{job['id']} 已失去任务租约。")
        return None

    def lookup(self, job):
        payload = {"lease": job["lease"], "candidates": [], "error": None}
        try:
            payload["candidates"] = find_candidates(self.directory, job["filename"])["candidates"]
        except (CommandError, OSError) as error:
            log(f"{job['id']} 本机查找失败：{error}")
            payload["error"] = f"{getattr(error, 'code', 'FILESYSTEM_ERROR')}：Windows 无法完成授权目录查找。"
        return payload

    def render(self, job, cancelled):
        payload = {"lease": job["lease"], "error": None, "receipt": None, "artifact_base64": None}
        try:
            selected = job["selected"]
            preview = render_preview(self.directory, Path(selected["path"]), job["frame"], self.blender,
                                     expected=selected, cancelled=cancelled, timeout=self.render_timeout)
            if preview["status"] != "succeeded":
                log(f"{job['id']} {preview['detail']}")
                raise CommandError(preview["code"], f"Blender 退出码 {preview['exit_code']}，没有可核验的预览。")
            artifact = preview["output"]
            if artifact["size_bytes"] > ARTIFACT_LIMIT:
                raise CommandError("ARTIFACT_TOO_LARGE", "PNG 超出 20 MiB 回传上限，已保留本机文件。")
            with (self.directory / artifact["path"]).open("rb") as image:
                contents = image.read(ARTIFACT_LIMIT + 1)
            if (len(contents) != artifact["size_bytes"] or
                    hashlib.sha256(contents).hexdigest() != artifact["sha256"]):
                raise CommandError("ARTIFACT_CHANGED", "准备回传时 PNG 内容已变化。")
            payload["receipt"] = {key: preview[key] for key in ("source", "output", "frame", "exit_code")}
            payload["artifact_base64"] = base64.b64encode(contents).decode("ascii")
        except CommandError as error:
            log(f"{job['id']} {error.code}：{error}")
            details = {
                "SOURCE_CHANGED": "工程内容已变化，请重新查找并确认。",
                "ARTIFACT_TOO_LARGE": str(error),
                "ARTIFACT_CHANGED": str(error),
                "BLENDER_FAILED": str(error),
                "BLENDER_TIMEOUT": str(error),
                "PNG_UNVERIFIED": str(error),
            }
            payload["error"] = f"{error.code}：{details.get(error.code, 'Windows 无法完成预览。')}"
        except OSError as error:
            log(f"{job['id']} 本机文件操作失败：{error}")
            payload["error"] = "FILESYSTEM_ERROR：Windows 无法读取工程或保存预览。"
        return payload

    def acknowledge(self, job):
        self.save(job, "ack_pending")
        for attempt in range(3):
            request_started = time.monotonic()
            try:
                self.api.post(task_endpoint(job) + "/ack", {"lease": job["lease"]})
            except ApiError as error:
                if error.status == 401:
                    raise
                log(f"{job['id']} 无法确认任务：{error}")
                if not error.temporary or attempt == 2:
                    self.save(job, "interrupted")
                    return None
                time.sleep(attempt + 1)
            else:
                self.save(job, "rendering")
                return request_started
        return None

    def handle_job(self, job, lease_started=None):
        record = self.record_path(job)
        if record.exists() and load_json(record)["phase"] in {"candidates", "result"}:
            return False
        if job["kind"] == "lookup":
            started = lease_started if lease_started is not None else time.monotonic()
            body = self.with_heartbeat(job, lambda _: self.lookup(job), started)
            phase = "candidates"
        else:
            acknowledged = self.acknowledge(job)
            if acknowledged is None:
                return False
            body = self.with_heartbeat(job, lambda cancelled: self.render(job, cancelled), acknowledged)
            phase = "result"
        if body is None:
            self.save(job, "interrupted")
            return False
        self.save(job, phase, body)
        return True

    def run(self, poll_interval, once):
        self.recover()
        refresh_at = 0.0
        claim = {}
        while True:
            try:
                self.deliver_pending()
                if time.monotonic() >= refresh_at:
                    claim = {"capabilities": discover_capabilities(self.blender, self.directory)}
                    refresh_at = time.monotonic() + CAPABILITY_REFRESH
                request_started = time.monotonic()
                job = self.api.post("/worker/claim", claim)["job"]
                claim = {}
                if job and self.handle_job(job, request_started):
                    self.deliver_pending()
            except ApiError as error:
                if error.status in {401, 426} or once:
                    raise
                log(f"暂时不能领取任务：{error}")
            if once:
                return
            time.sleep(poll_interval)


def default_config():
    return Path(os.environ.get("LOCALAPPDATA", Path.home())) / "YiLianOrchestra" / "TaskBridge" / "agent.json"


def pair_device(arguments):
    directory = arguments.directory.resolve()
    if not directory.is_dir():
        raise ValueError("授权目录不存在。")
    blender = shutil.which(arguments.blender) or arguments.blender
    device = Client(arguments.api_url).post("/devices/pair", {
        "code": arguments.code, "name": arguments.name, "capabilities": discover_capabilities(blender, directory),
    })
    save_json(arguments.config, {
        "api_url": arguments.api_url,
        "device_id": device["id"],
        "name": device["name"],
        "token_dpapi": protect_token(device["token"]),
        "directory": str(directory),
        "blender": blender,
        "render_timeout": arguments.render_timeout,
    })
    print(json.dumps({"id": device["id"], "name": device["name"], "config": str(arguments.config)}))


def main():
    parser = argparse.ArgumentParser(description="启动涟桥 Windows 执行代理。")
    parser.add_argument("--version", action="version", version=json.dumps(build_info(), ensure_ascii=False))
    commands = parser.add_subparsers(dest="command", required=True)
    pair = commands.add_parser("pair", help="用一次性代码绑定此 Windows 设备。")
    pair.add_argument("--api-url", required=True)
    pair.add_argument("--code", required=True)
    pair.add_argument("--name", required=True)
    pair.add_argument("--directory", type=Path, required=True)
    pair.add_argument("--blender", default="blender")
    pair.add_argument("--render-timeout", type=timeout_seconds, metavar="SECONDS", help="保存预览超时时长。")
    pair.add_argument("--config", type=Path, default=default_config())
    run = commands.add_parser("run", help="保持在线，领取任务并提交回执。")
    run.add_argument("--config", type=Path, default=default_config())
    run.add_argument("--poll-interval", type=int, choices=range(1, 61), default=3, metavar="SECONDS")
    run.add_argument("--once", action="store_true", help="检查并处理一个任务后退出。")
    run.add_argument("--render-timeout", type=timeout_seconds, metavar="SECONDS", help="覆盖此轮预览超时时长。")
    status = commands.add_parser("status", help="核对本机配置、可用软件和云端设备状态。")
    status.add_argument("--config", type=Path, default=default_config())
    configure = commands.add_parser("configure", help="更改授权目录或 Blender 路径，保留设备身份。")
    configure.add_argument("--config", type=Path, default=default_config())
    configure.add_argument("--directory", type=Path)
    configure.add_argument("--blender")
    arguments = parser.parse_args()

    try:
        if arguments.command == "status":
            result = {"build": build_info(), "paired": arguments.config.is_file()}
            if result["paired"]:
                config = load_json(arguments.config)
                result["directory"] = config["directory"]
                result["local_capabilities"] = discover_capabilities(config["blender"], Path(config["directory"]))
                try:
                    token = unprotect_token(config["token_dpapi"]) if "token_dpapi" in config else config["token"]
                    client = Client(config["api_url"], token)
                    result["service"] = client.request("/build-info")
                    result["device"] = client.request("/taskbridge/worker/status")
                except ApiError as error:
                    result["connection_error"] = str(error)
            print(json.dumps(result, ensure_ascii=False, indent=2))
            return 0
        with agent_lock(arguments.config):
            if arguments.command == "pair":
                pair_device(arguments)
            elif arguments.command == "configure":
                config, _ = load_agent_config(arguments.config)
                if arguments.directory is not None:
                    directory = arguments.directory.resolve()
                    if not directory.is_dir():
                        raise ValueError("授权目录不存在。")
                    config["directory"] = str(directory)
                if arguments.blender is not None:
                    config["blender"] = shutil.which(arguments.blender) or arguments.blender
                save_json(arguments.config, config)
            else:
                config, token = load_agent_config(arguments.config)
                outbox = arguments.config.with_suffix(".outbox") / str(UUID(config["device_id"]))
                agent = Agent(Client(config["api_url"], token), Path(config["directory"]),
                              config["blender"], outbox,
                              render_timeout=arguments.render_timeout or config.get("render_timeout"))
                log(f"{config['name']} 已启动，正在查询任务。")
                agent.run(arguments.poll_interval, arguments.once)
    except KeyboardInterrupt:
        log("涟桥 Windows 代理已停止。")
    except (ApiError, OSError, ValueError) as error:
        log(f"涟桥 Windows 代理：{error}")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
