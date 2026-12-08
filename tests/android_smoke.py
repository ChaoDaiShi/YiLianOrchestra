"""Exercise the actual Android app via ADB UI automation."""
import argparse
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.yilian.orchestra"
DUMP = "/sdcard/orchestra-qa.xml"


class Device:
    def __init__(self, adb, serial):
        self.prefix = [adb, "-s", serial]

    def command(self, *args):
        result = subprocess.run(
            [*self.prefix, *args], capture_output=True, check=True, timeout=35
        )
        return result.stdout.decode("utf-8", errors="replace").strip()

    def nodes(self):
        self.command("shell", "uiautomator", "dump", DUMP)
        xml = self.command("shell", "cat", DUMP)
        return list(ET.fromstring(xml).iter("node"))

    def locate(self, predicate, name):
        for _ in range(4):
            matches = [node for node in self.nodes() if predicate(node)]
            if matches:
                return matches[0]
            time.sleep(0.3)
        raise AssertionError(f"Cannot find Android node: {name}")

    def text(self, label):
        return self.locate(lambda node: node.get("text") == label, label)

    def tap_node(self, node):
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds", "")))
        self.command("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))

    def tap(self, label):
        self.tap_node(self.text(label))

    def open_page(self, label):
        direct = next((node for node in self.nodes() if node.get("text") == label), None)
        if direct is not None:
            self.tap_node(direct)
            return
        if not any(node.get("text") == "更多" for node in self.nodes()):
            self.tap("返回")
            direct = next((node for node in self.nodes() if node.get("text") == label), None)
            if direct is not None:
                self.tap_node(direct)
                return
        self.tap("更多")
        self.tap(label)

    def input(self, value, label=None):
        field = self.locate(lambda node: node.get("class") == "android.widget.EditText", "text field")
        self.tap_node(self.text(label) if label else field)
        self.command("shell", "input", "text", value)

    def start(self):
        status = self.command("shell", "am", "start", "-W", PACKAGE + "/.MainActivity")
        assert "Status: ok" in status, status


def verify(device, *, local_only, cloud_only):
    draft = "PrivateDraftOrchestraQA"
    title = "OrchestraSharedQA"
    if not cloud_only:
        device.start()
        device.open_page("目标")
        device.text("目标工作台")
        device.tap("写下目标")
        device.input(draft)
        device.tap("保存草稿")
        device.text(draft)
        device.command("shell", "am", "force-stop", PACKAGE)
        device.start()
        device.open_page("目标")
        device.text(draft)
        print("PASS Android draft survives a process restart", flush=True)
        device.open_page("本机")
        device.input("2027-01-09%s09:00", "忙碌开始")
        device.input("2027-01-09%s10:00", "忙碌结束")
        device.tap("保存忙碌时段")
        device.text("清除时段")
        device.command("shell", "am", "force-stop", PACKAGE)
        device.start()
        device.open_page("本机")
        device.text("清除时段")
        device.open_page("目标")
        print("PASS Android private busy window survives a process restart", flush=True)
    if local_only:
        return
    device.tap("设置协作身份")
    device.input("AndroidOwnerQA")
    device.tap("创建身份")
    device.text("分享目标")
    device.tap("分享目标")
    device.input(title)
    device.tap("发布共享目标")
    device.text(title)
    device.tap(title)
    device.text("目标 ID")
    device.text("邀请码")
    device.text(title)
    assert all(node.get("text") != draft for node in device.nodes())
    print("PASS Android created and reopened a shared goal without exposing its private draft")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", default="emulator-5556")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--local-only", action="store_true")
    mode.add_argument("--cloud-only", action="store_true")
    options = parser.parse_args()
    verify(Device(options.adb, options.serial), local_only=options.local_only, cloud_only=options.cloud_only)
