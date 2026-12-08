"""API 36 emulator acceptance for the v0.3 local-to-cloud goal flow."""
import argparse
import time
import uuid

from android_smoke import Device, PACKAGE
from live_collaboration import call


def all_text(device):
    return [node.get("text") for node in device.nodes() if node.get("text")]


def seek(device, label, *, scroll=False, attempts=8, prefix=False):
    for attempt in range(attempts):
        for node in device.nodes():
            text = node.get("text", "")
            if (text.startswith(label) if prefix else text == label):
                return node
        if scroll and attempt % 5 == 4:
            home_top(device)
        elif scroll:
            device.command("shell", "input", "swipe", "520", "1950", "520", "850", "350")
        time.sleep(0.25)
    raise AssertionError(f"Android screen did not show: {label}")


def tap(device, label, *, scroll=False):
    device.tap_node(seek(device, label, scroll=scroll))


def home_top(device):
    for _ in range(2):
        device.command("shell", "input", "swipe", "520", "830", "520", "2070", "320")


def make_draft(device, original):
    home_top(device)
    tap(device, "写下目标")
    device.input(original)
    tap(device, "保存草稿")


def share_draft(device, title):
    tap(device, "分享目标", scroll=True)
    device.input(title)
    tap(device, "发布共享目标")


def invitation(device):
    for _ in range(10):
        text = all_text(device)
        if "目标 ID" in text and "邀请码" in text:
            return text[text.index("目标 ID") + 1], text[text.index("邀请码") + 1]
        time.sleep(0.3)
    raise AssertionError("Expected owner invitation")


class Connection:
    def __init__(self, device):
        self.device = device
        self.wifi = device.command("shell", "settings", "get", "global", "wifi_on") == "1"
        self.mobile = device.command("shell", "settings", "get", "global", "mobile_data") != "0"
        assert device.command("shell", "settings", "get", "global", "airplane_mode_on") == "0"

    def disconnect(self):
        self.device.command("shell", "cmd", "connectivity", "airplane-mode", "enable")
        self.device.command("shell", "svc", "wifi", "disable")
        self.device.command("shell", "svc", "data", "disable")
        assert self.device.command("shell", "settings", "get", "global", "airplane_mode_on") == "1"

    def restore(self):
        self.device.command("shell", "cmd", "connectivity", "airplane-mode", "disable")
        self.device.command("shell", "svc", "wifi", "enable" if self.wifi else "disable")
        self.device.command("shell", "svc", "data", "enable" if self.mobile else "disable")


def verify(device, base, previous_draft):
    network = Connection(device)
    suffix = uuid.uuid4().hex[:6]
    existing_title = "CloudBaseline" + suffix
    offline_title = "OfflinePublished" + suffix
    device.start()
    device.open_page("目标")
    if previous_draft:
        seek(device, previous_draft, scroll=True)
        home_top(device)
        print("PASS Android upgrade preserved a previous private draft", flush=True)
    if "设置协作身份" in all_text(device):
        tap(device, "设置协作身份")
        device.input("AndroidV03" + suffix)
        tap(device, "创建身份")
        seek(device, "暂无共享目标。可以从本机草稿发起协作。")

    make_draft(device, "PrivateBaseline" + suffix)
    share_draft(device, existing_title)
    goal_id, code = invitation(device)
    seek(device, existing_title)
    tap(device, "返回")
    try:
        network.disconnect()
        make_draft(device, "OnlyOnAndroid" + suffix)
        share_draft(device, offline_title)
        seek(device, "待同步 · 联网后提交", scroll=True)
        device.command("shell", "am", "force-stop", PACKAGE)
        device.start()
        device.open_page("目标")
        seek(device, "发布目标 · " + offline_title, scroll=True)
        seek(device, existing_title, scroll=True)
        print("PASS offline command and cached goal survive Android process restart", flush=True)

        network.restore()
        seek(device, offline_title, scroll=True, attempts=22)
        assert ("发布目标 · " + offline_title) not in all_text(device)
        print("PASS WorkManager delivered the queued publish after reconnect without manual refresh", flush=True)

        home_top(device)
        tap(device, existing_title, scroll=True)
        seek(device, "邀请码")
        network.disconnect()
        tap(device, "发布候选时间", scroll=True)
        seek(device, "待同步 · 联网后提交", scroll=True)
        guest = call(base, "POST", "/v1/sessions", {"display_name": "RemoteGuest" + suffix}, expected=201)
        guest_token = guest["token"]
        path = "/v1/goals/" + goal_id
        join = call(
            base, "POST", path + "/join",
            {"invite_code": code, "expected_revision": 0}, token=guest_token,
        )
        assert join["revision"] == 2 and join["status"] == "CREATED"
        network.restore()
        seek(device, "同步未完成", scroll=True, attempts=22)
        seek(device, "目标版本已更新", scroll=True, prefix=True)
        assert call(base, "GET", path, token=guest_token)["status"] == "CREATED"
        tap(device, "移除失败记录")
        tap(device, "发布候选时间", scroll=True)
        seek(device, "候选 1", scroll=True)
        goal = call(base, "GET", path, token=guest_token)
        assert goal["status"] == "PROPOSED" and goal["plan_revision"] == 1
        assert len(goal["candidates"]) == 2 and len(goal["participants"]) == 2
        print("PASS stale queued command refreshed the goal and required explicit resubmission", flush=True)
    finally:
        network.restore()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", default="emulator-5556")
    parser.add_argument("--base", default="http://127.0.0.1:8176")
    parser.add_argument("--previous-draft")
    args = parser.parse_args()
    verify(Device(args.adb, args.serial), args.base, args.previous_draft)
