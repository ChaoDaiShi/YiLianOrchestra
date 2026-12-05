"""Android app acceptance for transit and an order that never charges anything."""
import argparse

from android_offline import seek, tap
from android_smoke import Device


def verify(device):
    device.start()
    seek(device, "今天想安排什么？")
    tap(device, "实时路况")
    tap(device, "发送")
    device.locate(lambda n: "当前驾车预计" in n.get("text", ""), "live driving estimate")
    device.locate(lambda n: "来源：高德地图" in n.get("text", ""), "live traffic provider")
    tap(device, "订单复核")
    tap(device, "发送")
    device.locate(lambda n: "¥82.00" in n.get("text", ""), "order total before confirmation")
    tap(device, "确认订单")
    device.locate(lambda n: "等待商家结果" in n.get("text", ""), "user confirmed order review")
    print("PASS direct conversation, live traffic from AMap and a recorded Android order review")


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("--adb", default="adb")
    args.add_argument("--serial", required=True)
    options = args.parse_args()
    verify(Device(options.adb, options.serial))
