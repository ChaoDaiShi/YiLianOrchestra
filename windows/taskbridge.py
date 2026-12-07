"""Find and render a selected Blender scene in a user-authorized directory."""

import argparse
import hashlib
import json
import os
import struct
import subprocess
import tempfile
from pathlib import Path
from time import monotonic
from uuid import uuid4


PNG_HEADER = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"
PNG_END = b"\x00\x00\x00\x00IEND\xaeB`\x82"

# Keep this preview to one camera image. Compositor File Output nodes can have
# their own output paths, independent of Blender's --render-output argument.
PREVIEW_SETTINGS = (
    "import bpy; render = bpy.context.scene.render; "
    "render.use_compositing = False; render.use_sequencer = False; "
    "render.use_multiview = False"
)


class CommandError(ValueError):
    def __init__(self, code, detail):
        super().__init__(detail)
        self.code = code


def file_record(path, root):
    with path.open("rb") as source:
        size = os.fstat(source.fileno()).st_size
        sha256 = hashlib.file_digest(source, "sha256").hexdigest()
    return {"path": path.relative_to(root).as_posix(), "size_bytes": size, "sha256": sha256}


def raise_walk_error(error):
    raise error


def find_candidates(root, name):
    root = root.resolve()
    if Path(name).name != name or Path(name).suffix.lower() != ".blend":
        raise CommandError("INVALID_NAME", "请输入 .blend 文件名，目录由 --directory 指定。")
    candidates = []
    for folder, directories, files in os.walk(root, onerror=raise_walk_error):
        parent = Path(folder)
        directories[:] = [entry for entry in directories if (parent / entry).resolve() == parent / entry]
        for entry in files:
            if entry.casefold() == name.casefold():
                path = parent / entry
                if path.resolve(strict=True) == path and path.is_file():
                    candidates.append(path)

    records = [file_record(path, root) for path in sorted(candidates)]
    if not records:
        return {"status": "not_found", "candidates": []}
    status = "found" if len(records) == 1 else "confirmation_required"
    return {"status": status, "candidates": records}


def selected_file(root, relative):
    if relative.anchor:
        raise CommandError("OUTSIDE_DIRECTORY", "请使用授权目录内的相对路径。")
    path = (root / relative).resolve()
    if not path.is_relative_to(root):
        raise CommandError("OUTSIDE_DIRECTORY", "请选择授权目录内的文件。")
    if relative.suffix.lower() != ".blend" or path.suffix.lower() != ".blend":
        raise CommandError("INVALID_NAME", "请选择 .blend 工程。")
    if not path.is_file():
        raise CommandError("FILE_NOT_FOUND", "所选 Blender 工程不存在。")
    return path


def png_dimensions(path):
    if not path.is_file() or path.stat().st_size < 45:
        return None
    with path.open("rb") as image:
        header = image.read(24)
        image.seek(-len(PNG_END), os.SEEK_END)
        if not header.startswith(PNG_HEADER) or image.read() != PNG_END:
            return None
    width, height = struct.unpack(">II", header[16:])
    return (width, height) if width and height else None


def run_blender(launch, cancelled, timeout=None):
    deadline = monotonic() + timeout if timeout is not None else None
    with subprocess.Popen(launch, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                          encoding="utf-8", errors="replace") as process:
        while True:
            remaining = deadline - monotonic() if deadline is not None else None
            if cancelled is not None and cancelled.is_set():
                failure = CommandError("LEASE_LOST", "任务租约已失效，已停止 Blender。")
            elif remaining is not None and remaining <= 0:
                failure = CommandError("BLENDER_TIMEOUT", f"Blender 预览超出 {timeout:g} 秒，已停止。")
            else:
                failure = None
            if failure:
                process.kill()
                process.communicate()
                raise failure
            wait = remaining
            if cancelled is not None:
                wait = min(0.5, remaining) if remaining is not None else 0.5
            try:
                stdout, stderr = process.communicate(timeout=wait)
                return process.returncode, stdout, stderr
            except subprocess.TimeoutExpired:
                continue


def render_preview(root, relative, frame, blender, *, expected=None, cancelled=None, timeout=None):
    root = root.resolve()
    scene = selected_file(root, relative)
    if frame < 0:
        raise CommandError("INVALID_FRAME", "请输入非负整数帧号。")

    source = file_record(scene, root)
    if expected is not None and any(source[key] != expected[key] for key in ("sha256", "size_bytes")):
        raise CommandError("SOURCE_CHANGED", "工程大小或 SHA-256 已变化，请重新查找并确认。")
    if cancelled is not None and cancelled.is_set():
        raise CommandError("LEASE_LOST", "任务租约已失效，未启动 Blender。")

    receipt = {"source": source, "frame": frame}
    with tempfile.TemporaryDirectory(prefix="taskbridge-preview-", dir=scene.parent) as temporary:
        output_dir = Path(temporary)
        launch = [
            blender, "--background", "--factory-startup", "--disable-autoexec", str(scene),
            "--python-exit-code", "1", "--python-expr", PREVIEW_SETTINGS,
            "--render-output", f"//{output_dir.name}/frame-####", "--render-format", "PNG",
            "--use-extension", "1", "--render-frame", str(frame),
        ]
        try:
            exit_code, stdout, stderr = run_blender(launch, cancelled, timeout)
        except OSError as error:
            raise CommandError("BLENDER_START_FAILED", str(error)) from error

        receipt["exit_code"] = exit_code
        if exit_code != 0:
            log = (stderr.strip() or stdout.strip()).splitlines()
            return {**receipt, "status": "failed", "code": "BLENDER_FAILED", "detail": "\n".join(log[-5:])}

        image = output_dir / f"frame-{frame:04d}.png"
        dimensions = png_dimensions(image)
        if dimensions is None:
            return {**receipt, "status": "failed", "code": "PNG_UNVERIFIED", "detail": "Blender 未生成可核验的 PNG。"}

        if expected is not None and file_record(scene, root) != source:
            raise CommandError("SOURCE_CHANGED", "渲染期间工程发生变化，请重新查找并确认。")

        width, height = dimensions
        output = scene.with_name(f"{scene.stem}.preview-{frame:04d}-{uuid4().hex[:12]}.png")
        image.rename(output)
        artifact = {**file_record(output, root), "width": width, "height": height}
        return {**receipt, "status": "succeeded", "output": artifact}


def timeout_seconds(value):
    seconds = int(value)
    if seconds < 1:
        raise argparse.ArgumentTypeError("超时必须为正整数秒数。")
    return seconds


def main():
    parser = argparse.ArgumentParser(description="在授权目录中查找 Blender 工程并原位渲染预览。")
    commands = parser.add_subparsers(dest="command", required=True)
    lookup = commands.add_parser("find", help="列出同名 .blend 文件。")
    lookup.add_argument("--directory", type=Path, required=True)
    lookup.add_argument("--name", required=True)
    render = commands.add_parser("render", help="渲染明确选定的 .blend 文件。")
    render.add_argument("--directory", type=Path, required=True)
    render.add_argument("--file", type=Path, required=True)
    render.add_argument("--frame", type=int, required=True)
    render.add_argument("--blender", default="blender", help="Blender 可执行文件路径，默认从 PATH 查找。")
    render.add_argument("--timeout", type=timeout_seconds, metavar="SECONDS", help="设置本次预览超时。")
    arguments = parser.parse_args()

    try:
        root = arguments.directory.resolve()
        if not root.is_dir():
            raise CommandError("DIRECTORY_NOT_FOUND", "授权目录不存在或不可读取。")
        if arguments.command == "find":
            result = find_candidates(root, arguments.name)
        else:
            result = render_preview(root, arguments.file, arguments.frame, arguments.blender, timeout=arguments.timeout)
    except CommandError as error:
        result = {"status": "failed", "code": error.code, "detail": str(error)}
    except OSError as error:
        result = {"status": "failed", "code": "FILESYSTEM_ERROR", "detail": str(error)}

    print(json.dumps(result))
    return int(result["status"] in {"failed", "not_found"})


if __name__ == "__main__":
    raise SystemExit(main())
