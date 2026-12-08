"""Prepare and verify production release files without handling signing secrets."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from urllib.error import URLError
from urllib.request import urlopen
from zipfile import ZIP_DEFLATED, ZipFile


ANDROID = "YiLian-Orchestra-Android.apk"
WINDOWS = "YiLian-Orchestra-Windows-TaskBridge.zip"
WEB = "YiLian-Orchestra-Web.tar.gz"
SERVER = "YiLian-Orchestra-Server-Knowledge.tar.gz"
RELEASE_FILES = (ANDROID, WINDOWS, WEB, SERVER, "Android-signing.txt", "Windows-audit.txt")
WINDOWS_FILES = ("Install-TaskBridge.ps1", "Manage-TaskBridge.ps1", "Run-TaskBridge.ps1",
                 "taskbridge.py", "taskbridge_agent.py", "taskbridge_credentials.py")
DEPLOY_FILES = (
    ".dockerignore", "contracts", "infra", "server/orchestra", "server/pyproject.toml", "server/uv.lock",
    "server/Dockerfile", "server/Dockerfile.dockerignore", "web", "docs/database-deployment.md",
)
DNS_LABEL = r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
RESERVED_SUFFIXES = {"example", "invalid", "local", "localhost", "test"}


def canonical_sha(value):
    if not re.fullmatch(r"[0-9a-fA-F]{40}", value):
        raise ValueError("candidate_sha must be a full 40-character Git commit SHA.")
    return value.lower()


def production_url(host):
    host = host.strip().lower()
    if not host:
        raise ValueError("Missing repository variable ORCHESTRA_PUBLIC_HOST.")
    suffix = host.rsplit(".", 1)[-1]
    if (len(host) > 253 or not re.fullmatch(rf"(?:{DNS_LABEL}\.)+{DNS_LABEL}", host)
            or suffix.isdigit() or suffix in RESERVED_SUFFIXES):
        raise ValueError("ORCHESTRA_PUBLIC_HOST must be the assigned public DNS name, without scheme or path.")
    return f"https://{host}"


def probe_production(url):
    probes = {"/health": ("status", "ok"), "/v1/accounts/config": ("mode", "production")}
    for path, (key, expected) in probes.items():
        endpoint = url + path
        try:
            with urlopen(endpoint, timeout=15) as response:
                payload = json.load(response)
                if response.geturl() != endpoint or not isinstance(payload, dict) or payload.get(key) != expected:
                    raise ValueError(f"The configured production API did not pass {path}.")
        except (URLError, OSError, ValueError) as error:
            raise ValueError(f"Could not verify the configured HTTPS production endpoint {endpoint}: {error}") from error
    try:
        with urlopen(url + "/v1/build-info", timeout=15) as response:
            payload = json.load(response)
        canonical_sha(payload["commit_sha"])
        if payload["environment"] != "production" or not payload["protocol"]["min"] <= 1 <= payload["protocol"]["max"]:
            raise ValueError("The target API does not advertise production protocol v1.")
    except (OSError, ValueError, TypeError, KeyError) as error:
        raise ValueError(f"Could not verify the target API build and protocol: {error}") from error


def check_candidate(repo, sha):
    expected = canonical_sha(sha)
    actual = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD"], text=True).strip()
    if actual != expected:
        raise ValueError(f"Candidate checkout does not match the requested commit {expected}.")


def deploy_archive(repo, sha, output):
    check_candidate(repo, sha)
    output.mkdir(parents=True, exist_ok=True)
    subprocess.run(["git", "-C", str(repo), "archive", "--format=tar.gz",
                    f"--output={(output / SERVER).resolve()}", sha, *DEPLOY_FILES], check=True)


def windows_archive(repo, sha, url, output, environment="production"):
    check_candidate(repo, sha)
    output.mkdir(parents=True, exist_ok=True)
    manifest = subprocess.check_output(["git", "-C", str(repo), "show", f"{sha}:contracts/product-release.json"])
    release = json.loads(manifest)
    build = {"version": release["version"], "environment": environment, "commit_sha": sha, "protocol": release["protocol"]}
    readme = f"""# 涟桥 Windows 代理 {release['version']}

候选提交 `{sha}`

需要 Python 3.11 或更新版本，以及本机 Blender。解压后在 PowerShell 中运行。

```powershell
$agentHome = Join-Path $env:LOCALAPPDATA 'YiLianOrchestra/TaskBridge'
./Install-TaskBridge.ps1 -InstallDirectory $agentHome -DryRun
./Install-TaskBridge.ps1 -InstallDirectory $agentHome
```

在已登录的涟桥界面生成设备配对码。在 Windows 替换配对码、授权目录及 Blender 路径。

```powershell
& "$agentHome/Manage-TaskBridge.ps1" -Action Pair -ApiUrl '{url}' -Directory 'D:/已授权项目' -Blender 'D:/Blender/blender.exe'
& "$agentHome/Manage-TaskBridge.ps1" -Action Start
& "$agentHome/Manage-TaskBridge.ps1" -Action Status
```

管理脚本支持 `Stop`、`Configure`、`EnableAtLogon`、`DisableAtLogon` 和 `Uninstall`。在 Android 或 Web 撤销设备授权会使本机凭据失效。
"""
    zip_path = output / WINDOWS
    with ZipFile(zip_path, "w", ZIP_DEFLATED) as archive:
        for name in WINDOWS_FILES:
            content = subprocess.check_output(["git", "-C", str(repo), "show", f"{sha}:windows/{name}"])
            archive.writestr(name, content)
        archive.writestr("product-release.json", manifest)
        archive.writestr("build-info.json", json.dumps(build))
        archive.writestr("README.md", readme)
    with ZipFile(zip_path) as archive:
        if archive.testzip() or set(archive.namelist()) != {"README.md", "build-info.json", "product-release.json", *WINDOWS_FILES}:
            raise ValueError("The Windows install ZIP failed its content audit.")


def check_apk_origin(apk, url, sha):
    expected = {value.encode("ascii") + b"\0": value for value in (url, canonical_sha(sha))}
    with ZipFile(apk) as archive:
        for name in archive.namelist():
            if re.fullmatch(r"classes[0-9]*\.dex", name):
                dex = archive.read(name)
                expected = {encoded: value for encoded, value in expected.items() if encoded not in dex}
    if expected:
            raise ValueError(f"Missing build identity in APK bytecode: {', '.join(expected.values())}.")


def write_manifest(directory, sha, api):
    canonical_sha(sha)
    for name in RELEASE_FILES:
        if not (directory / name).is_file() or (directory / name).stat().st_size == 0:
            raise ValueError(f"Required release file is missing or empty: {name}")
    readme = f"""# 忆涟·万象序正式工件

候选源码提交 `{sha}`

Android 和 Windows 使用的 API 地址为 `{api}`。

部署时在生产环境文件中设置 `ORCHESTRA_BUILD_SHA={sha}`。使用部署后的 `/v1/build-info` 和 Web 构建信息核对版本。

| 文件 | 内容 |
| --- | --- |
| `{ANDROID}` | 正式签名的 Android APK |
| `{WINDOWS}` | Windows 涟桥代理、安装脚本及说明 |
| `{WEB}` | Web 生产构建，可由同源静态入口提供 |
| `{SERVER}` | 服务端、Web 构建源码、公开知涟种子、契约与 Compose 部署配置，解包后查阅 `docs/database-deployment.md` |
| `Android-signing.txt` | APK 签名验证与公开证书指纹 |
| `Windows-audit.txt` | 从 ZIP 解包执行安装预览与临时目录安装的验收记录 |

`SHA256SUMS.txt` 可用 `sha256sum --check SHA256SUMS.txt` 核对。以上工件通过 GitHub Actions 提供下载，部署、用户安装与真机验收分别执行。
"""
    (directory / "README.md").write_text(readme, encoding="utf-8", newline="\n")
    checksums = []
    for name in sorted((*RELEASE_FILES, "README.md")):
        with (directory / name).open("rb") as file:
            digest = hashlib.file_digest(file, "sha256").hexdigest()
        checksums.append(f"{digest}  {name}\n")
    (directory / "SHA256SUMS.txt").write_text("".join(checksums), encoding="ascii", newline="\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    preflight = commands.add_parser("preflight")
    preflight.add_argument("--config-only", action="store_true", help="Validate configuration without contacting the API.")
    for command in ("check-checkout", "server", "windows"):
        command_parser = commands.add_parser(command)
        command_parser.add_argument("repo", type=Path)
        command_parser.add_argument("sha")
        if command != "check-checkout":
            command_parser.add_argument("output", type=Path)
        if command == "windows":
            command_parser.add_argument("api")
            command_parser.add_argument("--environment", choices=("test", "production"), default="production")
    apk = commands.add_parser("check-apk")
    apk.add_argument("apk", type=Path)
    apk.add_argument("api")
    apk.add_argument("sha")
    final = commands.add_parser("finalize")
    final.add_argument("directory", type=Path)
    final.add_argument("sha")
    final.add_argument("api")
    args = parser.parse_args()
    try:
        if args.command == "preflight":
            sha = canonical_sha(os.environ.get("CANDIDATE_SHA", ""))
            api = production_url(os.environ.get("ORCHESTRA_PUBLIC_HOST", ""))
            if not args.config_only:
                probe_production(api)
            report = f"candidate_sha={sha}\napi_url={api}\n"
            if output := os.environ.get("GITHUB_OUTPUT"):
                with Path(output).open("a", encoding="utf-8") as file:
                    file.write(report)
            print(report, end="")
        elif args.command == "check-checkout":
            check_candidate(args.repo, args.sha)
        elif args.command == "server":
            deploy_archive(args.repo, args.sha, args.output)
        elif args.command == "windows":
            windows_archive(args.repo, args.sha, args.api, args.output, args.environment)
        elif args.command == "check-apk":
            check_apk_origin(args.apk, args.api, args.sha)
        else:
            write_manifest(args.directory, args.sha, args.api)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
