"""Exercise the Life Twin Android UI on a test device or isolated emulator user."""

import argparse
import re
from uuid import uuid4

from android_smoke import Device, PACKAGE


def find(device, label, *, prefix=False, scroll=False):
    def matches(node):
        value = node.get("text", "")
        return value.startswith(label) if prefix else value == label

    for _ in range(6 if scroll else 2):
        result = next((node for node in device.nodes() if matches(node)), None)
        if result is not None:
            return result
        if scroll:
            dimensions = device.command("shell", "wm", "size").splitlines()[-1]
            width, height = map(int, re.search(r"(\d+)x(\d+)", dimensions).groups())
            device.command("shell", "input", "swipe", str(width // 2), str(height * 3 // 4),
                           str(width // 2), str(height // 3), "430")
    raise AssertionError(f"Cannot find Android node: {label}")


def tap(device, label, **options):
    device.tap_node(find(device, label, **options))


def verify(device, migration_marker):
    device.start()
    if migration_marker is not None:
        device.open_page("目标")
        find(device, migration_marker, scroll=True)
        print("PASS pre-upgrade Room draft survives installation over version 4", flush=True)

    device.open_page("生活")
    find(device, "生活近况")
    label = "LifeTwinQA_" + uuid4().hex[:8]
    tap(device, "记一件事")
    find(device, "确认生活记录")
    device.input(label, "内容")
    device.command("shell", "input", "keyevent", "4")
    tap(device, "确认保存")
    find(device, "本机 1 条记录", prefix=True)
    device.command("shell", "am", "force-stop", PACKAGE)
    device.start()
    tap(device, "生活")
    find(device, "本机 1 条记录", prefix=True)
    print("PASS Life Twin manual event remains after process restart", flush=True)

    tap(device, "维度")
    find(device, "初步观察", scroll=True)
    tap(device, "查看来源", prefix=True, scroll=True)
    find(device, label, scroll=True)
    tap(device, "删除", scroll=True)
    tap(device, "确认")
    tap(device, "概览")
    find(device, "这台设备还没有生活记录。")
    print("PASS Life Twin exposes provenance and removes the selected event", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--migration-marker")
    args = parser.parse_args()
    verify(Device(args.adb, args.serial), args.migration_marker)


if __name__ == "__main__":
    main()
