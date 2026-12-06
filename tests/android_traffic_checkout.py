"""Android app acceptance for transit and an order that never charges anything."""
import argparse

from android_offline import tap
from android_smoke import Device, PACKAGE


def text_contains(device, snippet):
    return device.locate(lambda node: snippet in node.get("text", ""), snippet)


def verify(device):
    device.start()
    device.text("发送")
    tap(device, "实时路况")
    tap(device, "发送")
    estimate = text_contains(device, "当前驾车预计")
    assert "来源：高德地图" in estimate.get("text", ""), estimate.attrib
    print(estimate.get("text"), flush=True)
    tap(device, "刷新路况")
    device.locate(lambda node: node.get("text") == "刷新路况" and node.get("enabled") == "true",
                  "refresh returned a route")
    text_contains(device, "来源：高德地图")

    tap(device, "订单复核")
    tap(device, "发送")
    text_contains(device, "合计：¥82.00")
    tap(device, "确认订单")
    device.text("¥82.00 · 等待商家结果")
    device.command("shell", "am", "force-stop", PACKAGE)
    device.start()
    device.text("¥82.00 · 等待商家结果")
    tap(device, "标记我已在商家下单")
    device.text("¥82.00 · 用户已登记下单")
    print("PASS direct chat, AMap refresh, ¥82.00 review, app relaunch and sample order report", flush=True)


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("--adb", default="adb")
    args.add_argument("--serial", required=True)
    options = args.parse_args()
    verify(Device(options.adb, options.serial))
