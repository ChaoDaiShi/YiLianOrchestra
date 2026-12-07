"""Verify persisted analysis on a dedicated Android QA user with Usage Access enabled."""

import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import time

from android_smoke import Device, PACKAGE


def read_state(device, user):
    database = "orchestra-private.db"
    with tempfile.TemporaryDirectory() as path:
        for suffix in ("", "-wal"):
            result = subprocess.run(
                [*device.prefix, "exec-out", "run-as", PACKAGE, "--user", str(user), "cat",
                 f"databases/{database}{suffix}"], capture_output=True, check=True, timeout=15,
            )
            (Path(path) / (database + suffix)).write_bytes(result.stdout)
        with closing(sqlite3.connect(Path(path) / database)) as db:
            version = db.execute("PRAGMA user_version").fetchone()[0]
            assert version == 6, f"Room version should be 6 after upgrade, found {version}"
            grants = db.execute(
                "SELECT profile,payload FROM life_twin_records WHERE type='consent' AND id='app_usage'"
            ).fetchall()
            (profile, payload), = grants
            enabled = json.loads(payload)["enabled"]
            raw = db.execute(
                "SELECT count(*) FROM life_twin_events WHERE profile=? AND source='app_usage' AND payload IS NOT NULL"
                " AND json_extract(payload,'$.evidence_kind')='proxy_observation'", (profile,),
            ).fetchone()[0]
            observed = db.execute(
                "SELECT count(*) FROM life_twin_records WHERE profile=? AND type='coverage'"
                " AND json_extract(payload,'$.status')='observed'", (profile,),
            ).fetchone()[0]
            checkpoint = db.execute(
                "SELECT generation, completedGeneration, modelVersion FROM life_twin_analysis WHERE profile=?",
                (profile,),
            ).fetchone()
            return raw, observed, checkpoint, enabled


def run(device, user, revoke=False):
    assert device.command("shell", "am", "get-current-user") == str(user)
    device.start()
    before, _, _, enabled = read_state(device, user)
    assert enabled, "Grant life-twin screen collection for the dedicated QA user before testing"
    device.command("shell", "am", "force-stop", PACKAGE)
    wifi = device.command("shell", "settings", "get", "global", "wifi_on")
    mobile = device.command("shell", "settings", "get", "global", "mobile_data")
    try:
        device.command("shell", "svc", "wifi", "disable")
        device.command("shell", "svc", "data", "disable")
        for _ in range(2):
            device.command("shell", "input", "keyevent", "223")
            time.sleep(1)
            device.command("shell", "input", "keyevent", "224")
            device.command("shell", "wm", "dismiss-keyguard")
            time.sleep(2)
        device.start()
        assert all(node.get("text") != "记一件事" for node in device.nodes()), "Life Twin pane must stay closed"
        limit = time.monotonic() + 45
        while time.monotonic() < limit:
            after, coverage, checkpoint, enabled = read_state(device, user)
            if enabled and after > before and coverage and checkpoint and checkpoint[0] == checkpoint[1]:
                assert checkpoint[2] == "robust-v1.1"
                print(f"PASS Room v6, offline background collection and evaluation generation {checkpoint[0]}, "
                      f"{after - before} new actual UsageEvents intervals, {coverage} persisted coverage windows")
                break
            time.sleep(2)
        else:
            raise AssertionError("Background worker did not commit new evidence and its analysis")
        device.command("shell", "input", "keyevent", "3")
        device.start()
        time.sleep(4)
        repeated, _, _, _ = read_state(device, user)
        assert repeated == after, f"Repeated source query added {repeated - after} rows"
        print("PASS repeat source query is deduplicated")
        if revoke:
            device.command("shell", "cmd", "appops", "set", "--user", str(user), PACKAGE, "GET_USAGE_STATS", "ignore")
            try:
                device.command("shell", "input", "keyevent", "3")
                device.start()
                deadline = time.monotonic() + 40
                while time.monotonic() < deadline:
                    raw, observed, checkpoint, enabled = read_state(device, user)
                    if not enabled and raw == observed == 0 and checkpoint and checkpoint[0] == checkpoint[1]:
                        print("PASS Android Usage Access revocation cleared input, coverage and refreshed the checkpoint")
                        break
                    time.sleep(2)
                else:
                    raise AssertionError("Revocation did not retire collected source evidence")
            finally:
                device.command("shell", "cmd", "appops", "set", "--user", str(user), PACKAGE, "GET_USAGE_STATS", "allow")
    finally:
        device.command("shell", "svc", "wifi", "enable" if wifi == "1" else "disable")
        device.command("shell", "svc", "data", "enable" if mobile == "1" else "disable")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--user", required=True, type=int, help="Dedicated QA Android user")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--revoke", action="store_true", help="Also revoke and clear the test user's app-level grant")
    args = parser.parse_args()
    run(Device(args.adb, args.serial), args.user, args.revoke)
