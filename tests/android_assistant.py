"""On-device assistant first launch and offline continuity smoke."""
import argparse

from android_offline import Connection, seek, tap
from android_smoke import Device, PACKAGE


def verify(device):
    device.start()
    seek(device, "今天想安排什么？")
    assert "设置协作身份" not in [node.get("text") for node in device.nodes()]
    network = Connection(device)
    try:
        network.disconnect()
        tap(device, "安排日程")
        tap(device, "发送")
        tap(device, "确认保存日程", scroll=True)
        seek(device, "已保存「项目会」。", scroll=True)
        device.command("shell", "am", "force-stop", PACKAGE)
        device.start()
        seek(device, "已保存「项目会」。", scroll=True)
        print("PASS Android opened assistant directly, saved a local agenda offline, and recovered its conversation")
    finally:
        network.restore()


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("--adb", default="adb")
    args.add_argument("--serial", default="emulator-5556")
    options = args.parse_args()
    verify(Device(options.adb, options.serial))
