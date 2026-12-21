"""Offline gate for a saved boot observation. No device I/O or recovery actions."""
import argparse
import csv
import json
import re
from pathlib import Path

REQUIRED = {"fpsgo", "wmt_drv", "bt_drv", "fmradio_drv", "gps_drv",
            "wmt_chrdev_wifi", "wlan_drv_gen4m"}
STAGES = {
    1: "identity or kernel version", 2: "stock files or labels", 3: "already loaded",
    4: "mkdir", 5: "mount tmpfs", 7: "namespace or post-bind verification",
    8: "domain or enforcing", 9: "stage ownership or cleanup", 10: "rollback uncertain",
    11: "vendor fdinfo", 12: "tmpfs root label", 13: "create file", 14: "write or close",
    15: "chmod or file label", 16: "stage changed", 17: "remount",
    18: "sealed tree", 19: "content, hash or metadata", 20: "vendor changed", 21: "bind",
}
ERRORS = re.compile(
    r"do WMT-DETECT module cleanup failed|do kernel module init failed|"
    r"disagrees about version of symbol|Unknown symbol|Kernel panic|"
    r"finit_module[^\n]*failed|(?:wlan|wmt)[^\n]*firmware[^\n]*(?:error|failed)|"
    r"avc: denied[^\n]*(?:linda-early|module_load)", re.I)


def expectations(manifest, table):
    names = REQUIRED | {"met"}
    files = {k: v["sha256"] for k, v in manifest["modules"].items()}
    notes = {row["module"]: row["new_note_sha256"] for row in table}
    if set(files) != names or set(notes) != names or not all(
            re.fullmatch("[a-f0-9]{64}", s) for s in [manifest["sha256"], *files.values(), *notes.values()]):
        raise ValueError("invalid local manifest or build ID table")
    return files, notes


def assess(obs, manifest, table, log):
    files, notes = expectations(manifest, table)
    errors = []
    if obs.get("boot_sha256") != manifest["sha256"]:
        errors.append("wrong boot")
    rc = obs.get("early_rc")
    if type(rc) is not int or rc != 0:
        errors.append("linda-early: " + STAGES.get(rc, "missing or unknown status"))
    for name in ("other_partitions_match", "enforcing", "magisk", "stage_absent", "boot_completed",
                 "logs_complete", "wlan0", "wifi_traffic", "bluetooth", "gps", "nfc", "adb", "acc",
                 "jarvis", "linda", "stable_power", "no_restart"):
        if obs.get(name) is not True:
            errors.append(name)
    if obs.get("vendor.connsys.driver.ready") != "yes":
        errors.append("connsys not ready")
    if not log.strip() or ERRORS.search(log):
        errors.append("empty log or critical boot error")
    times = [obs.get(k) for k in ("adb_s", "completed_s", "radio_s")]
    for value, limit in zip(times, (90, 150, 180)):
        if type(value) not in (int, float) or not 0 < value <= limit:
            errors.append(f"missing time or deadline exceeded ({limit}s)")
    views = obs.get("views", {})
    pids = obs.get("vendor_init_pids", [])
    if not isinstance(pids, list) or not pids or any(type(p) is not int or p <= 1 for p in pids):
        errors.append("missing vendor_init")
        pids = []
    first = views.get("1", {})
    for pid in [1, *pids]:
        view = views.get(str(pid), {})
        if (view.get("files") != files or view.get("fs") != "tmpfs"
                or view.get("label") != "u:object_r:vendor_file:s0"
                or not {"ro", "noexec", "nosuid", "nodev"}.issubset(view.get("flags", []))
                or any(type(view.get(key)) is not int or view[key] <= 0 or view[key] != first.get(key)
                       for key in ("dev", "ino"))):
            errors.append(f"invalid module tree for PID {pid}")
    loaded = set(obs.get("loaded", []))
    if not REQUIRED <= loaded or not loaded <= set(files):
        errors.append("unexpected loaded set")
    for mod in sorted(loaded & set(files)):
        if obs.get("notes", {}).get(mod) != notes[mod]:
            errors.append("unconfirmed build ID: " + mod)
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("manifest", "table", "observation", "log"):
        parser.add_argument(key, type=Path)
    args = parser.parse_args()
    with args.table.open(encoding="utf-8-sig") as file:
        failures = assess(json.loads(args.observation.read_text(encoding="utf-8-sig")),
                          json.loads(args.manifest.read_text(encoding="utf-8-sig")),
                          csv.DictReader(file, delimiter="\t"), args.log.read_text(encoding="utf-8-sig"))
    if failures:
        raise SystemExit("STOP\n" + "\n".join(failures))
    print("PASS supplied observation only")


if __name__ == "__main__":
    main()
