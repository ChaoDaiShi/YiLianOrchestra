"""Verify a populated 0.7.1 installation upgrades to the current candidate."""

import argparse
import hashlib
import json
from pathlib import Path
import sqlite3
import subprocess
import time

from android_smoke import Device, PACKAGE

manifest = json.loads((Path(__file__).resolve().parents[1] / "contracts/product-release.json").read_text(encoding="utf-8"))
candidate_version = manifest.get("android_version_name", manifest["version"])

def snapshot(device, output, stage, version):
    device.command("shell", "am", "force-stop", PACKAGE)
    assert f"versionName={version}" in device.command("shell", "dumpsys", "package", PACKAGE)
    folder = output / stage
    folder.mkdir(exist_ok=True)
    db = folder / "orchestra-private.db"
    for suffix in ("", "-wal"):
        result = subprocess.run([*device.prefix, "exec-out", "run-as", PACKAGE, "cat",
                                 "databases/orchestra-private.db" + suffix], capture_output=True, timeout=15)
        if result.returncode == 0:
            db.with_name(db.name + suffix).write_bytes(result.stdout)
        elif suffix == "":
            result.check_returncode()
    transcript = device.command("shell", "run-as", PACKAGE, "cat", "shared_prefs/assistant-transcript.xml")
    (folder / "assistant-transcript.xml").write_text(transcript, encoding="utf8")
    return inspect_snapshot(folder, version)


def inspect_snapshot(folder, version):
    db = folder / "orchestra-private.db"
    transcript = (folder / "assistant-transcript.xml").read_text(encoding="utf8")
    with sqlite3.connect(db) as connection:
        return {
            "schema": connection.execute("PRAGMA user_version").fetchone()[0],
            "obligation_tables": {row[0] for row in connection.execute(
                "SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'obligation_%'"
            )},
            "entries": connection.execute("SELECT id,type,title,startAt,endAt,details,status FROM assistant_entries ORDER BY id").fetchall(),
            "events": connection.execute("SELECT profile,id,payload FROM life_twin_events ORDER BY profile,id").fetchall(),
            "transcript_sha256": hashlib.sha256(transcript.encode()).hexdigest(),
            "scopes": connection.execute("SELECT profile,provenance FROM assistant_entries ORDER BY id").fetchall() if version != "0.7.1" else [],
        }


def verify(options):
    device = Device(options.adb, options.serial)
    assert device.command("emu", "avd", "name").splitlines()[0] == options.avd, "Use the dedicated acceptance AVD"
    output = options.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    if options.old_apk:
        assert not device.command("shell", "pm", "list", "packages", PACKAGE), "The QA AVD must begin without the app"
        device.command("install", str(options.old_apk.resolve()))
        device.command("install", str(options.old_test.resolve()))
        result = device.command("shell", "am", "instrument", "-w", "-e", "class", f"{PACKAGE}.ProductionCleanInstallTest",
                                f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner")
        (output / "prior-installed-write.log").write_text(result, encoding="utf-8")
        assert "OK (1 test)" in result, result
    before = inspect_snapshot(output / "before", "0.7.1") if options.compare_only else snapshot(device, output, "before", "0.7.1")
    assert before["schema"] == 6 and len(before["entries"]) >= 2 and len(before["events"]) >= 2
    new_apk = options.new_apk.resolve()
    if not options.compare_only:
        assert "Success" in device.command("install", "-r", str(new_apk))
    device.start()
    device.text("助手")
    time.sleep(2)
    after = snapshot(device, output, "after", candidate_version)
    assert after["schema"] == 9
    assert after["obligation_tables"] == {"obligation_revisions", "obligation_workspaces", "obligation_proofs"}
    for key in ("entries", "events", "transcript_sha256"):
        assert before[key] == after[key], key
    assert all(profile == "device-local" and source == "UNKNOWN_PROVENANCE" for profile, source in after["scopes"])
    with new_apk.open("rb") as artifact:
        sha256 = hashlib.file_digest(artifact, "sha256").hexdigest()
    report = {"apk_sha256": sha256,
              "from_version": "0.7.1", "to_version": candidate_version, "from_room": before["schema"], "to_room": after["schema"],
              "preserved_entries": len(after["entries"]), "preserved_events": len(after["events"]),
              "transcript_sha256": after["transcript_sha256"], "result": "pass"}
    (output / "upgrade.json").write_text(json.dumps(report, indent=2), encoding="utf8")
    print(json.dumps(report))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--avd", required=True)
    parser.add_argument("--old-apk", type=Path)
    parser.add_argument("--old-test", type=Path)
    parser.add_argument("--new-apk", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--compare-only", action="store_true", help="Read an already-upgraded AVD and compare to its saved before snapshot.")
    args = parser.parse_args()
    if bool(args.old_apk) != bool(args.old_test):
        parser.error("Supply both the previous APK and its instrumentation APK, or neither if the populated version is already installed.")
    verify(args)
